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
package com.oracle.svm.core.graal.meta;

import static com.oracle.svm.espresso.classfile.Constants.JVM_ArrayType_Boolean;
import static com.oracle.svm.espresso.classfile.Constants.JVM_ArrayType_Byte;
import static com.oracle.svm.espresso.classfile.Constants.JVM_ArrayType_Char;
import static com.oracle.svm.espresso.classfile.Constants.JVM_ArrayType_Double;
import static com.oracle.svm.espresso.classfile.Constants.JVM_ArrayType_Float;
import static com.oracle.svm.espresso.classfile.Constants.JVM_ArrayType_Int;
import static com.oracle.svm.espresso.classfile.Constants.JVM_ArrayType_Long;
import static com.oracle.svm.espresso.classfile.Constants.JVM_ArrayType_Object;
import static com.oracle.svm.espresso.classfile.Constants.JVM_ArrayType_Short;
import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;

import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.util.VMError;

/** Defines argument placement for the target Java and native calling conventions. */
public abstract class ArgumentLayout {

    /** Indicates that no argument register was assigned. */
    public static final int NO_REGISTER = -1;

    private final int javaGpArgumentRegisterCount;
    private final int fpArgumentRegisterCount;

    protected ArgumentLayout(int javaGpArgumentRegisterCount, int fpArgumentRegisterCount) {
        this.javaGpArgumentRegisterCount = javaGpArgumentRegisterCount;
        this.fpArgumentRegisterCount = fpArgumentRegisterCount;
    }

    /** Returns the size in bytes of an argument with the given basic type. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public static int getArgumentSize(int basicType) {
        return switch (basicType) {
            case JVM_ArrayType_Boolean, JVM_ArrayType_Byte -> Byte.BYTES;
            case JVM_ArrayType_Short, JVM_ArrayType_Char -> Short.BYTES;
            case JVM_ArrayType_Int, JVM_ArrayType_Float -> Integer.BYTES;
            case JVM_ArrayType_Long, JVM_ArrayType_Double -> Long.BYTES;
            case JVM_ArrayType_Object -> SubstrateTarget.getWordSize();
            default -> throw VMError.shouldNotReachHereAtRuntime();
        };
    }

    /** Returns the starting offset for stack-passed arguments. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public int getInitialArgumentStackOffset(boolean nativeABI) {
        // The Java calling convention reserves the first stack word for the deoptimization slot.
        return nativeABI ? 0 : SubstrateTarget.getWordSize();
    }

    /** Aligns the stack offset for the next argument. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public int alignArgumentStackOffset(@SuppressWarnings("unused") boolean nativeABI, @SuppressWarnings("unused") int argumentSize, int currentOffset) {
        return currentOffset;
    }

    /** Returns the number of bytes occupied by an argument stack slot. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public int getArgumentStackSlotSize(@SuppressWarnings("unused") boolean nativeABI, int argumentSize) {
        int wordSize = SubstrateTarget.getWordSize();
        return argumentSize < wordSize ? wordSize : argumentSize;
    }

    /** Returns the ABI argument register index or {@link #NO_REGISTER}. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    public int getArgumentRegisterIndex(boolean nativeABI, boolean floatingPoint, @SuppressWarnings("unused") int argumentIndex, int gpIndex, int fpIndex) {
        int registerIndex = floatingPoint ? fpIndex : gpIndex;
        int registerCount = floatingPoint ? fpArgumentRegisterCount : (nativeABI ? getNativeGpArgumentRegisterCount() : javaGpArgumentRegisterCount);
        return registerIndex < registerCount ? registerIndex : NO_REGISTER;
    }

    /** Returns the number of general-purpose registers used for native arguments. */
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    protected int getNativeGpArgumentRegisterCount() {
        return javaGpArgumentRegisterCount;
    }
}
