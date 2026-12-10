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
package com.oracle.svm.core.graal.replacements;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import com.oracle.svm.core.jni.headers.JNIEnvironment;
import com.oracle.svm.core.jni.headers.JNIObjectHandle;
import com.oracle.svm.core.thread.VMThreads.StatusSupport;

import jdk.graal.compiler.debug.GraalError;
import jdk.graal.compiler.java.FrameStateBuilder;
import jdk.graal.compiler.nodes.CallTargetNode.InvokeKind;
import jdk.graal.compiler.nodes.StructuredGraph;
import jdk.graal.compiler.nodes.UnwindNode;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.graal.compiler.nodes.java.MonitorEnterNode;
import jdk.graal.compiler.nodes.java.MonitorExitNode;
import jdk.graal.compiler.nodes.java.MonitorIdNode;
import jdk.vm.ci.meta.JavaKind;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.meta.ResolvedJavaType;
import jdk.vm.ci.meta.Signature;

/** Builds the JNI call sequence shared by hosted and runtime compilation. */
public final class JNIDowncallGraph {
    private final SubstrateGraphKit kit;
    private final Function<String, ResolvedJavaMethod> resolveHelper;

    public JNIDowncallGraph(SubstrateGraphKit kit, Function<String, ResolvedJavaMethod> resolveHelper) {
        this.kit = kit;
        this.resolveHelper = resolveHelper;
    }

    public ValueNode resolveCallAddress(ValueNode linkage) {
        return requireWord(invoke("nativeCallAddress", null, linkage));
    }

    /**
     * The caller supplies constants and helper methods from its own metadata universe. A null
     * monitor means that the method is not synchronized.
     */
    public StructuredGraph build(ResolvedJavaMethod method, ValueNode callAddress, ValueNode receiverOrClass, ValueNode monitor,
                    BiFunction<List<ResolvedJavaType>, ResolvedJavaType, Signature> nativeSignature, UnaryOperator<ValueNode> checkObjectReturn) {
        FrameStateBuilder state = kit.getFrameState();
        if (monitor != null) {
            MonitorIdNode monitorId = kit.getGraph().add(new MonitorIdNode(state.lockDepth(false)));
            MonitorEnterNode enter = kit.append(new MonitorEnterNode(monitor, monitorId));
            state.pushLock(enter.object(), monitorId);
            enter.setStateAfter(state.create(kit.bci(), enter));
        }

        // Monitor acquisition can migrate a virtual thread to a different carrier.
        ValueNode environment = requireWord(invoke("environment", null));
        ValueNode handleFrame = invoke("nativeCallPrologue", null);

        var meta = kit.getMetaAccess();
        ResolvedJavaType handleType = meta.lookupJavaType(JNIObjectHandle.class);
        Signature signature = method.getSignature();
        List<ValueNode> javaArguments = kit.getInitialArguments();
        int parameterOffset = method.isStatic() ? 0 : 1;
        List<ValueNode> arguments = new ArrayList<>(signature.getParameterCount(false) + 2);
        List<ResolvedJavaType> argumentTypes = new ArrayList<>(signature.getParameterCount(false) + 2);
        arguments.add(environment);
        argumentTypes.add(meta.lookupJavaType(JNIEnvironment.class));
        arguments.add(requireWord(invoke("boxObjectInLocalHandle", handleFrame, receiverOrClass)));
        argumentTypes.add(handleType);
        for (int i = 0; i < signature.getParameterCount(false); i++) {
            JavaKind kind = signature.getParameterKind(i);
            ValueNode argument = javaArguments.get(i + parameterOffset);
            arguments.add(kind.isObject() ? requireWord(invoke("boxObjectInLocalHandle", handleFrame, argument)) : argument);
            argumentTypes.add(kind.isObject() ? handleType : meta.lookupJavaType(kind.toJavaClass()));
        }

        state.clearLocals();
        JavaKind returnKind = signature.getReturnKind();
        ResolvedJavaType nativeReturnType = returnKind.isObject() ? handleType : meta.lookupJavaType(returnKind.toJavaClass());
        ValueNode result = kit.createCFunctionCall(callAddress, arguments, nativeSignature.apply(argumentTypes, nativeReturnType), StatusSupport.STATUS_IN_NATIVE, false);
        if (returnKind.isObject()) {
            // Unbox before the handle frame is popped.
            result = invoke("unboxHandle", handleFrame, result);
        }
        closeHandleFrame(state, handleFrame);
        exitMonitor(state);
        invoke("rethrowPendingException", null);
        if (returnKind.isObject()) {
            result = checkObjectReturn.apply(result);
        }
        kit.createReturn(result, returnKind);
        return kit.finalizeGraph();
    }

    private ValueNode requireWord(ValueNode value) {
        GraalError.guarantee(value.getStackKind() == kit.getWordTypes().getWordKind(), "JNI address or handle must have a machine-word stamp: %s", value);
        return value;
    }

    private ValueNode invoke(String name, ValueNode handleFrame, ValueNode... args) {
        ResolvedJavaMethod helper = resolveHelper.apply(name);
        FrameStateBuilder state = kit.getFrameState();
        if (handleFrame == null && state.lockDepth(false) == 0) {
            return kit.createJavaCallWithExceptionAndUnwind(InvokeKind.Static, helper, args);
        }
        ValueNode result = kit.createJavaCallWithException(InvokeKind.Static, helper, args);
        kit.exceptionPart();
        var exception = kit.exceptionObject();
        FrameStateBuilder exceptionState = state.copy();
        exceptionState.clearStack();
        exceptionState.push(JavaKind.Object, exception);
        exceptionState.setRethrowException(true);
        if (handleFrame != null) {
            closeHandleFrame(exceptionState, handleFrame);
        }
        exitMonitor(exceptionState);
        kit.append(new UnwindNode(exception));
        kit.endInvokeWithException();
        return result;
    }

    private void closeHandleFrame(FrameStateBuilder state, ValueNode handleFrame) {
        // The epilogue cannot throw, including when unwinding a helper invocation.
        kit.createInvoke(resolveHelper.apply("nativeCallEpilogue"), InvokeKind.Static, state, kit.bci(), handleFrame);
    }

    private void exitMonitor(FrameStateBuilder state) {
        if (state.lockDepth(false) != 0) {
            MonitorIdNode monitorId = state.peekMonitorId();
            MonitorExitNode exit = kit.append(new MonitorExitNode(state.popLock(), monitorId, null));
            exit.setStateAfter(state.create(kit.bci(), exit));
        }
    }
}
