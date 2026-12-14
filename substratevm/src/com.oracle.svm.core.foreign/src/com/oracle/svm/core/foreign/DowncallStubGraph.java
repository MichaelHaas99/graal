/*
 * Copyright (c) 2023, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.foreign;

import java.lang.invoke.MethodType;
import java.util.List;

import org.graalvm.nativeimage.c.function.CFunction;

import com.oracle.svm.core.graal.replacements.SubstrateGraphKit;
import com.oracle.svm.core.thread.VMThreads;
import com.oracle.svm.jvmci.shared.code.AssignedLocation;
import com.oracle.svm.jvmci.shared.code.SubstrateCallingConventionType;

import jdk.graal.compiler.core.common.spi.ForeignCallDescriptor;
import jdk.graal.compiler.java.FrameStateBuilder;
import jdk.graal.compiler.nodes.ValueNode;
import jdk.vm.ci.meta.JavaType;
import jdk.vm.ci.meta.MetaAccessProvider;
import jdk.vm.ci.meta.ResolvedJavaType;

/** Builds the typed native call, including ABI adaptation, thread transition and call-state capture. */
public final class DowncallStubGraph {
    private DowncallStubGraph() {
    }

    /** Fills the Java ABI parameter types, including the trailing native entry point. */
    public static void initializeParameterTypes(MetaAccessProvider metaAccess, MethodType methodType, ResolvedJavaType[] parameterTypes) {
        for (int i = 0; i < methodType.parameterCount(); i++) {
            parameterTypes[i] = metaAccess.lookupJavaType(methodType.parameterType(i));
        }
        parameterTypes[parameterTypes.length - 1] = metaAccess.lookupJavaType(Target_jdk_internal_foreign_abi_NativeEntryPoint.class);
    }

    public static ValueNode emitCall(SubstrateGraphKit kit, NativeEntryPointInfo nepi, List<ValueNode> arguments, ValueNode captureMask, boolean deoptimizationTarget) {
        AbiUtils abiUtils = AbiUtils.singleton();

        FrameStateBuilder state = kit.getFrameState();

        AbiUtils.Adapter.Result.FullNativeAdaptation adapted = abiUtils.adapt(arguments, nepi);
        for (var node : adapted.nodesToAppendToGraph()) {
            kit.append(node);
        }

        ValueNode callAddress = adapted.getArgument(AbiUtils.Adapter.Extracted.CallTarget);

        ForeignCallDescriptor captureFunction = null;
        ValueNode captureAddress = null;
        if (nepi.capturesCallState()) {
            captureFunction = ForeignFunctionsRuntime.CAPTURE_CALL_STATE;
            captureAddress = adapted.getArgument(AbiUtils.Adapter.Extracted.CaptureBufferAddress);
        }

        state.clearLocals();
        SubstrateCallingConventionType cc = SubstrateCallingConventionType.makeCustom(true, adapted.parametersAssignment().toArray(AssignedLocation.EMPTY_ARRAY),
                        adapted.returnsAssignment().toArray(AssignedLocation.EMPTY_ARRAY));

        CFunction.Transition transition = nepi.skipsTransition() ? CFunction.Transition.NO_TRANSITION : CFunction.Transition.TO_NATIVE;

        MethodType callType = adapted.callType();
        JavaType[] parameterTypes = new JavaType[callType.parameterCount()];
        for (int i = 0; i < parameterTypes.length; i++) {
            parameterTypes[i] = kit.getMetaAccess().lookupJavaType(callType.parameterType(i));
        }

        return kit.createCFunctionCallWithCapture(
                        callAddress,
                        adapted.arguments(),
                        parameterTypes,
                        kit.getMetaAccess().lookupJavaType(callType.returnType()),
                        VMThreads.StatusSupport.getNewThreadStatus(transition),
                        deoptimizationTarget,
                        cc,
                        captureFunction,
                        nepi.capturesCallState() ? captureMask : null,
                        captureAddress);

    }
}
