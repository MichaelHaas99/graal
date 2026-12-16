/*
 * Copyright (c) 2024, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.svm.core.graal.code;

import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.word.Pointer;

import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.NumUtil;

import jdk.graal.compiler.api.replacements.Fold;

/* Helper class to set ABI specific data */
public interface InterpreterAccessStubData {
    String REASON_RAW_POINTER = "raw pointer to object";

    /*
     * Maximum number of parameters that can be passed according to 4.3.3 in the JVM spec. Could be
     * optimized, see GR-71907.
     */
    int MAX_ARGUMENT_HANDLES = 255;
    int JNI_LEAVE_STUB_PREFIX_ARGUMENTS = 2;
    int JAVA_LEAVE_STUB_DEOPT_SLOT = 1;
    int NO_STACK_OFFSET = -1;

    @Fold
    static int getStackBufferSize() {
        int stackBufferSlots = ImageSingletons.lookup(InterpreterAccessStubData.class).getMaxStackBufferSlots();
        int stackBufferSize = stackBufferSlots * SubstrateTarget.getWordSize();
        return NumUtil.roundUp(stackBufferSize, SubstrateTarget.singleton().stackAlignment);
    }

    default int getMaxStackBufferSlots() {
        return MAX_ARGUMENT_HANDLES + JNI_LEAVE_STUB_PREFIX_ARGUMENTS + JAVA_LEAVE_STUB_DEOPT_SLOT;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    void setSp(Pointer data, Pointer stackBuffer);

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    void setStackSize(Pointer data, int stackSize, boolean saveStackSizeInDeoptSlot);

    @Uninterruptible(reason = REASON_RAW_POINTER, callerMustBe = true)
    long getGpArgumentAt(int register, int stackOffset, Pointer data);

    @Uninterruptible(reason = REASON_RAW_POINTER, callerMustBe = true)
    void setGpArgumentAtOutgoing(int register, int stackOffset, Pointer data, long val);

    @Uninterruptible(reason = REASON_RAW_POINTER, callerMustBe = true)
    void setGpArgumentAtOutgoingNative(int register, int stackOffset, Pointer data, long val);

    @Uninterruptible(reason = REASON_RAW_POINTER, callerMustBe = true)
    void setGpArgumentAtIncoming(int register, int stackOffset, Pointer data, long val);

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    long getFpArgumentAt(int register, int stackOffset, Pointer data);

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    void setFpArgumentAt(int register, int stackOffset, Pointer data, long val);

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    Pointer getFFMUpcallData();

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    Pointer getFFMUpcallReturnBuffer(Pointer upcallData);

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    long getFpReturn(Pointer data);

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    void setFpReturn(Pointer data, long fpReturn);

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    long getGpResultAt(Pointer data, int index);

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    long getFpResultLaneAt(Pointer data, int registerIndex, int laneIndex);

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    void setFpResultLaneAt(Pointer data, int registerIndex, int laneIndex, long value);

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    int allocateStubDataSize();
}
