/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */
package com.oracle.svm.hosted.foreign;

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.c.function.CFunctionPointer;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.foreign.DowncallStubGraph;
import com.oracle.svm.core.foreign.DowncallStubsHolder;
import com.oracle.svm.core.foreign.ForeignFunctionsRuntime;
import com.oracle.svm.core.foreign.NativeEntryPointInfo;
import com.oracle.svm.core.foreign.RuntimeDowncallSupport;
import com.oracle.svm.core.graal.code.PreparedSignature;
import com.oracle.svm.core.graal.code.SubstrateCompilationIdentifier;
import com.oracle.svm.core.graal.lir.VerifyCFunctionReferenceMapsLIRPhase;
import com.oracle.svm.core.graal.replacements.SubstrateGraphKit;
import com.oracle.svm.core.interpreter.InterpreterForeignFunctionsSupport.ForeignDowncallPlan;
import com.oracle.svm.core.interpreter.InterpreterSupport;
import com.oracle.svm.graal.RuntimeCompilationSupport;
import com.oracle.svm.graal.SubstrateGraalUtils;
import com.oracle.svm.graal.meta.RuntimeCodeInstaller;
import com.oracle.svm.graal.meta.SubstrateField;
import com.oracle.svm.graal.meta.SubstrateInstalledCodeImpl;
import com.oracle.svm.graal.meta.SubstrateMetaAccess;
import com.oracle.svm.graal.meta.SubstrateMethod;
import com.oracle.svm.graal.meta.SubstrateSignature;
import com.oracle.svm.graal.meta.SubstrateType;
import com.oracle.svm.guest.staging.log.Log;
import com.oracle.svm.guest.staging.option.RuntimeOptionValues;
import com.oracle.svm.interpreter.InterpreterStubSection;
import com.oracle.svm.interpreter.ristretto.RistrettoOptions;
import com.oracle.svm.interpreter.ristretto.profile.RistrettoCompilationManager;
import com.oracle.svm.interpreter.ristretto.profile.RistrettoCompilationRequest;
import com.oracle.svm.interpreter.ristretto.profile.RistrettoProfileSupport;
import com.oracle.svm.jvmci.shared.code.SubstrateCallingConventionKind;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.AllAccess;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.DisallowLayered;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;

import jdk.graal.compiler.code.CompilationResult;
import jdk.graal.compiler.core.common.calc.Condition;
import jdk.graal.compiler.core.common.type.StampFactory;
import jdk.graal.compiler.core.common.type.StampPair;
import jdk.graal.compiler.debug.DebugContext;
import jdk.graal.compiler.nodes.CallTargetNode.InvokeKind;
import jdk.graal.compiler.nodes.ConstantNode;
import jdk.graal.compiler.nodes.IndirectCallTargetNode;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.extended.ForeignCallNode;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderConfiguration;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderContext;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugin;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugins;
import jdk.graal.compiler.nodes.java.ReachabilityFenceNode;
import jdk.graal.compiler.replacements.InvocationPluginHelper;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.JavaType;
import jdk.vm.ci.meta.ResolvedJavaMethod;

@SingletonTraits(access = AllAccess.class, layeredCallbacks = NoLayeredCallbacks.class, other = DisallowLayered.class)
final class RistrettoDowncallSupport implements RuntimeDowncallSupport {
    /*
     * Entry points hold their stub strongly. The weak cache shares counters and installed code
     * among live entry points without keeping unused signatures or compiled code alive.
     */
    private final WeakHashMap<NativeEntryPointInfo, WeakReference<RuntimeStub>> stubs = new WeakHashMap<>();

    @Override
    public synchronized Stub getStub(NativeEntryPointInfo info) {
        int threshold = RistrettoOptions.JITDowncallInvocationThreshold.getValue();
        if (threshold == 0) {
            return null;
        }
        WeakReference<RuntimeStub> ref = stubs.get(info);
        RuntimeStub stub = ref == null ? null : ref.get();
        if (stub == null) {
            /*
             * WeakHashMap.put keeps an existing equal key. Remove it first so the weak key is
             * the descriptor owned by the new stub.
             */
            stubs.remove(info);
            stub = new RuntimeStub(info, threshold);
            stubs.put(info, new WeakReference<>(stub));
        }
        return stub;
    }

    /* Crema does not require the entire NativeEntryPoint field layout for runtime compilation. */
    SubstrateField captureMaskField;

    @Override
    public InvocationPlugin getLinkToNativePlugin() {
        return RistrettoOptions.JITDowncallInvocationThreshold.getValue() == 0 ? null : LINK_TO_NATIVE;
    }

    private static final InvocationPlugin LINK_TO_NATIVE = new InvocationPlugin("linkToNative") {
        @Override
        public boolean execute(GraphBuilderContext b, ResolvedJavaMethod method, Receiver receiver, ValueNode[] args) {
            var signature = method.getSignature();
            JavaKind returnKind = signature.getReturnKind();
            ValueNode entryPoint = args[args.length - 1];
            // A critical stub and the entry lookup may both return without polling.
            ValueNode address = b.add(new ForeignCallNode(ForeignFunctionsRuntime.LOOKUP_RUNTIME_DOWNCALL, entryPoint));

            try (InvocationPluginHelper helper = new InvocationPluginHelper(b, method)) {
                helper.doFallbackIf(address, Condition.EQ, ConstantNode.forLong(0L, b.getGraph()), 0.01);
                JavaType[] parameterTypes = signature.toParameterTypes(null);
                JavaType returnType = signature.getReturnType(method.getDeclaringClass());
                StampPair returnStamp = StampFactory.forDeclaredType(b.getAssumptions(), returnType, false);
                var target = new IndirectCallTargetNode(address, args, returnStamp, parameterTypes, null,
                                SubstrateCallingConventionKind.Java.toType(true), InvokeKind.Static);
                b.handleReplacedInvoke(target, returnKind);
                ValueNode value = returnKind == JavaKind.Void ? null : b.pop(returnKind);
                b.add(ReachabilityFenceNode.create(entryPoint));
                helper.emitFinalReturn(returnKind, value);
                RistrettoProfileSupport.trace(RistrettoOptions.JITTraceCompilation, "[Ristretto Compiler]Lowered typed FFM downcall in %s%n", b.getMethod());
            }
            return true;
        }

        @Override
        public boolean inlineOnly() {
            return true;
        }
    };

    private static final class RuntimeStub implements Stub {
        private final NativeEntryPointInfo info;
        private final AtomicInteger remainingInvocations;
        // Publish the prepared Java ABI together with the installed code via the volatile write.
        private PreparedSignature preparedSignature;
        private volatile SubstrateInstalledCodeImpl installed;

        private RuntimeStub(NativeEntryPointInfo info, int threshold) {
            this.info = info;
            this.remainingInvocations = new AtomicInteger(threshold);
        }

        @Override
        public Object invoke(ForeignDowncallPlan fallback, Object[] arguments, int captureMask) {
            SubstrateInstalledCodeImpl code = installed;
            if (code != null) {
                try {
                    return invokeCompiled(code, fallback, arguments, captureMask);
                } finally {
                    Reference.reachabilityFence(code);
                }
            }

            // Only the thread that consumes the last count can submit a request.
            if (RistrettoOptions.isCompilationEnabled() && remainingInvocations.get() > 0 && remainingInvocations.getAndDecrement() == 1) {
                RistrettoCompilationManager manager = RistrettoCompilationManager.get();
                if (manager != null) {
                    manager.submitCompilationRequest(new DowncallCompilationRequest(this));
                }
            }
            return InterpreterStubSection.leaveInterpreterForForeignDowncall(fallback, arguments, captureMask);
        }

        @Uninterruptible(reason = "Keep the installed entry point valid until control transfers to the stub.", calleeMustBe = false)
        private Object invokeCompiled(SubstrateInstalledCodeImpl code, ForeignDowncallPlan fallback, Object[] arguments, int captureMask) {
            CFunctionPointer entry = Word.pointer(code.getEntryPoint());
            if (entry.isNull()) {
                return InterpreterStubSection.leaveInterpreterForForeignDowncall(fallback, arguments, captureMask);
            }
            return InterpreterStubSection.leaveInterpreter(entry, arguments, preparedSignature);
        }

        @Override
        @Uninterruptible(reason = "The loaded address is used before the next safepoint.", callerMustBe = true)
        public long getEntryPoint() {
            SubstrateInstalledCodeImpl code = installed;
            return code == null ? 0 : code.getEntryPoint();
        }
    }

    private static final class DowncallCompilationRequest extends RistrettoCompilationRequest {
        private final RuntimeStub stub;

        private DowncallCompilationRequest(RuntimeStub stub) {
            super(null, DEFAULT_TOP_TIER_COMPILATION_PRIORITY);
            this.stub = stub;
        }

        @Override
        public SubstrateInstalledCodeImpl call() {
            NativeEntryPointInfo info = stub.info;
            DowncallMethod method = new DowncallMethod(info);
            var configuration = RuntimeCompilationSupport.getRuntimeConfig();
            var compilationId = new SubstrateCompilationIdentifier();
            var lirSuites = RuntimeCompilationSupport.getLIRSuites().copy();
            lirSuites.getFinalCodeAnalysisStage().appendPhase(new VerifyCFunctionReferenceMapsLIRPhase());

            CompilationResult result;
            try (DebugContext debug = RuntimeCompilationSupport.get().openDebugContext(RuntimeOptionValues.singleton().get(), compilationId, method, DebugContext.getDefaultLogStream())) {
                var plugins = new GraphBuilderConfiguration.Plugins(new InvocationPlugins());
                SubstrateGraphKit kit = new SubstrateGraphKit(debug, method, configuration.getProviders(), plugins, compilationId, false);
                kit.getGraph().getGraphState().configureExplicitExceptionsNoDeopt();
                StructuredGraph graph = buildStubGraph(kit, info);
                result = SubstrateGraalUtils.compileGraphInDebugContext(configuration, RuntimeCompilationSupport.getMatchingSuitesForGraph(graph), lirSuites, method, graph);
            }

            SubstrateInstalledCodeImpl code = new SubstrateInstalledCodeImpl(result.getName(), null);
            RuntimeCodeInstaller.install(method, result, code);
            stub.preparedSignature = InterpreterSupport.singleton().prepareSignature(method);
            stub.installed = code;
            // Numeric Formatter conversions can load locale classes on the compiler thread.
            if (RistrettoOptions.JITTraceCompilation.getValue()) {
                Log.log().string("[Ristretto Compiler]Installed typed FFM downcall stub ").string(method.toString())
                                .string(" at ").hex(code.getEntryPoint()).string(", size ").signed(result.getTargetCodeSize()).newline();
            }
            return code;
        }

        @Override
        public String toString() {
            return "FFM downcall " + stub.info.methodType();
        }
    }

    private static StructuredGraph buildStubGraph(SubstrateGraphKit kit, NativeEntryPointInfo info) {
        List<ValueNode> arguments = kit.getInitialArguments();
        ValueNode captureMask = null;
        if (info.capturesCallState()) {
            RistrettoDowncallSupport support = (RistrettoDowncallSupport) ImageSingletons.lookup(RuntimeDowncallSupport.class);
            captureMask = kit.createLoadField(arguments.getLast(), support.captureMaskField);
        }

        ValueNode result = DowncallStubGraph.emitCall(kit, info, arguments.subList(0, arguments.size() - 1), captureMask, false);
        kit.createReturn(result, JavaKind.fromJavaClass(info.methodType().returnType()));
        return kit.finalizeGraph();
    }

    private static final class DowncallMethod extends SubstrateMethod {
        DowncallMethod(NativeEntryPointInfo info) {
            super("jit_downcall_" + Integer.toHexString(info.hashCode()), SubstrateMetaAccess.singleton().lookupJavaType(DowncallStubsHolder.class),
                            stubSignature(info), info.allowHeapAccess());
        }

        private static SubstrateSignature stubSignature(NativeEntryPointInfo info) {
            SubstrateMetaAccess metaAccess = SubstrateMetaAccess.singleton();
            var methodType = info.methodType();
            SubstrateType[] parameterTypes = new SubstrateType[methodType.parameterCount() + 1];
            DowncallStubGraph.initializeParameterTypes(metaAccess, methodType, parameterTypes);
            return new SubstrateSignature(parameterTypes, metaAccess.lookupJavaType(methodType.returnType()));
        }

        @Override
        public boolean canDeoptimize() {
            return false;
        }
    }
}
