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

import java.lang.invoke.MethodType;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.graalvm.nativeimage.c.function.CFunctionPointer;
import org.graalvm.word.impl.Word;

import com.oracle.svm.core.foreign.DowncallStubGraph;
import com.oracle.svm.core.foreign.DowncallStubsHolder;
import com.oracle.svm.core.foreign.NativeEntryPointInfo;
import com.oracle.svm.core.foreign.RuntimeDowncallSupport;
import com.oracle.svm.core.graal.code.SubstrateCompilationIdentifier;
import com.oracle.svm.core.graal.lir.VerifyCFunctionReferenceMapsLIRPhase;
import com.oracle.svm.core.graal.replacements.SubstrateGraphKit;
import com.oracle.svm.core.interpreter.InterpreterForeignFunctionsSupport.ForeignDowncallPlan;
import com.oracle.svm.graal.RuntimeCompilationSupport;
import com.oracle.svm.graal.SubstrateGraalUtils;
import com.oracle.svm.graal.meta.RuntimeCodeInstaller;
import com.oracle.svm.graal.meta.SubstrateInstalledCodeImpl;
import com.oracle.svm.graal.meta.SubstrateMetaAccess;
import com.oracle.svm.graal.meta.SubstrateMethod;
import com.oracle.svm.graal.meta.SubstrateSignature;
import com.oracle.svm.graal.meta.SubstrateType;
import com.oracle.svm.guest.staging.c.function.InvokeJavaFunctionPointer;
import com.oracle.svm.guest.staging.option.RuntimeOptionValues;
import com.oracle.svm.interpreter.InterpreterStubSection;
import com.oracle.svm.interpreter.ristretto.RistrettoOptions;
import com.oracle.svm.interpreter.ristretto.profile.RistrettoCompilationManager;
import com.oracle.svm.interpreter.ristretto.profile.RistrettoCompilationRequest;
import com.oracle.svm.interpreter.ristretto.profile.RistrettoProfileSupport;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.AllAccess;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.DisallowLayered;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;

import jdk.graal.compiler.code.CompilationResult;
import jdk.graal.compiler.core.common.type.StampFactory;
import jdk.graal.compiler.core.common.type.TypeReference;
import jdk.graal.compiler.debug.DebugContext;
import jdk.graal.compiler.nodes.ConstantNode;
import jdk.graal.compiler.nodes.NodeView;
import jdk.graal.compiler.nodes.PiArrayNode;
import jdk.graal.compiler.nodes.PiNode;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.calc.ReinterpretNode;
import jdk.graal.compiler.nodes.calc.SignExtendNode;
import jdk.graal.compiler.nodes.graphbuilderconf.GraphBuilderConfiguration;
import jdk.graal.compiler.nodes.graphbuilderconf.InvocationPlugins;
import jdk.vm.ci.meta.JavaKind;

@SingletonTraits(access = AllAccess.class, layeredCallbacks = NoLayeredCallbacks.class, other = DisallowLayered.class)
final class RistrettoDowncallSupport implements RuntimeDowncallSupport {
    /*
     * Entry points hold their stub strongly. The weak cache shares counters and installed code
     * among live entry points without keeping unused signatures or compiled code alive.
     */
    private final WeakHashMap<NativeEntryPointInfo, WeakReference<DowncallStub>> stubs = new WeakHashMap<>();

    @Override
    public synchronized Stub getStub(NativeEntryPointInfo info) {
        int threshold = RistrettoOptions.JITDowncallInvocationThreshold.getValue();
        if (threshold == 0) {
            return null;
        }
        WeakReference<DowncallStub> ref = stubs.get(info);
        DowncallStub stub = ref == null ? null : ref.get();
        if (stub == null) {
            /*
             * WeakHashMap.put keeps an existing equal key. Remove it first so the weak key is
             * the descriptor owned by the new stub.
             */
            stubs.remove(info);
            stub = new DowncallStub(info, threshold);
            stubs.put(info, new WeakReference<>(stub));
        }
        return stub;
    }

    private static final class DowncallStub implements Stub {
        private final NativeEntryPointInfo info;
        private final AtomicInteger remainingInvocations;
        private final JavaKind returnKind;
        private volatile SubstrateInstalledCodeImpl installed;

        private DowncallStub(NativeEntryPointInfo info, int threshold) {
            this.info = info;
            this.remainingInvocations = new AtomicInteger(threshold);
            this.returnKind = JavaKind.fromJavaClass(info.methodType().returnType());
        }

        @Override
        public Object invoke(ForeignDowncallPlan fallback, Object[] arguments, int captureMask) {
            SubstrateInstalledCodeImpl compiled = installed;
            if (compiled != null) {
                try {
                    return invokeCompiled(compiled, fallback, arguments, captureMask);
                } finally {
                    Reference.reachabilityFence(compiled);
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
            DowncallStubPointer entry = Word.pointer(code.getEntryPoint());
            if (entry.isNull()) {
                return InterpreterStubSection.leaveInterpreterForForeignDowncall(fallback, arguments, captureMask);
            }
            long returnBits = entry.invoke(arguments, captureMask);
            return InterpreterStubSection.decodeForeignDowncallReturn(returnKind, returnBits);
        }
    }

    private interface DowncallStubPointer extends CFunctionPointer {
        @InvokeJavaFunctionPointer
        long invoke(Object[] arguments, int captureMask);
    }

    private static final class DowncallCompilationRequest extends RistrettoCompilationRequest {
        private final DowncallStub stub;

        private DowncallCompilationRequest(DowncallStub stub) {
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
                StructuredGraph graph = buildStubGraph(kit, info, stub.returnKind);
                result = SubstrateGraalUtils.compileGraphInDebugContext(configuration, RuntimeCompilationSupport.getMatchingSuitesForGraph(graph), lirSuites, method, graph);
            }

            SubstrateInstalledCodeImpl code = new SubstrateInstalledCodeImpl(result.getName(), null);
            RuntimeCodeInstaller.install(method, result, code);
            stub.installed = code;
            RistrettoProfileSupport.trace(RistrettoOptions.JITTraceCompilation, "[Ristretto Compiler]Installed FFM downcall stub %s%n", method);
            return code;
        }

        @Override
        public String toString() {
            return "FFM downcall " + stub.info.methodType();
        }
    }

    /**
     * Runtime dispatch has checked the array length, and the method-handle bridge boxes each
     * argument according to the entry point type. Stamping these inputs lets the stub load and
     * unbox the operands directly at their constant indexes.
     */
    private static StructuredGraph buildStubGraph(SubstrateGraphKit kit, NativeEntryPointInfo info, JavaKind returnKind) {
        StructuredGraph graph = kit.getGraph();
        MethodType type = info.methodType();
        ValueNode array = kit.unique(new PiArrayNode(kit.getInitialArguments().getFirst(),
                        ConstantNode.forInt(type.parameterCount() + 1, graph), StampFactory.objectNonNull()));
        List<ValueNode> arguments = new ArrayList<>(type.parameterCount());
        for (int i = 0; i < type.parameterCount(); i++) {
            ValueNode argument = kit.createLoadIndexed(array, i, JavaKind.Object, null);
            JavaKind kind = JavaKind.fromJavaClass(type.parameterType(i));
            if (kind.isPrimitive()) {
                var boxedType = TypeReference.createExactTrusted(kit.getMetaAccess().lookupJavaType(kind.toBoxedJavaClass()));
                ValueNode boxed = kit.unique(new PiNode(argument, StampFactory.objectNonNull(boxedType)));
                argument = kit.createUnboxing(boxed, kind);
            }
            arguments.add(argument);
        }

        ValueNode result = DowncallStubGraph.emitCall(kit, info, arguments, kit.getInitialArguments().getLast(), false);
        // Keep boxing in the caller so the critical stub cannot allocate.
        ValueNode returnBits = switch (returnKind) {
            case Void -> ConstantNode.forLong(0, graph);
            case Double -> kit.append(ReinterpretNode.create(JavaKind.Long, result, NodeView.DEFAULT));
            case Float -> {
                ValueNode bits = kit.append(ReinterpretNode.create(JavaKind.Int, result, NodeView.DEFAULT));
                yield kit.append(SignExtendNode.create(bits, Long.SIZE, NodeView.DEFAULT));
            }
            case Long -> result;
            default -> kit.append(SignExtendNode.create(result, Long.SIZE, NodeView.DEFAULT));
        };
        kit.createReturn(returnBits, JavaKind.Long);
        return kit.finalizeGraph();
    }

    private static final class DowncallMethod extends SubstrateMethod {
        DowncallMethod(NativeEntryPointInfo info) {
            super("jit_downcall_" + Integer.toHexString(info.hashCode()), SubstrateMetaAccess.singleton().lookupJavaType(DowncallStubsHolder.class),
                            stubSignature(), info.allowHeapAccess());
        }

        private static SubstrateSignature stubSignature() {
            SubstrateMetaAccess metaAccess = SubstrateMetaAccess.singleton();
            return new SubstrateSignature(new SubstrateType[]{metaAccess.lookupJavaType(Object[].class), metaAccess.lookupJavaType(int.class)},
                            metaAccess.lookupJavaType(long.class));
        }

        @Override
        public boolean canDeoptimize() {
            return false;
        }
    }
}
