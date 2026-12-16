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

package com.oracle.svm.interpreter;

import static com.oracle.svm.core.graal.code.InterpreterAccessStubData.NO_STACK_OFFSET;
import static com.oracle.svm.core.graal.meta.ArgumentLayout.NO_REGISTER;
import static com.oracle.svm.core.graal.meta.ArgumentLayout.getArgumentSize;
import static com.oracle.svm.espresso.classfile.Constants.JVM_ArrayType_Boolean;
import static com.oracle.svm.espresso.classfile.Constants.JVM_ArrayType_Byte;
import static com.oracle.svm.espresso.classfile.Constants.JVM_ArrayType_Char;
import static com.oracle.svm.espresso.classfile.Constants.JVM_ArrayType_Double;
import static com.oracle.svm.espresso.classfile.Constants.JVM_ArrayType_Float;
import static com.oracle.svm.espresso.classfile.Constants.JVM_ArrayType_Int;
import static com.oracle.svm.espresso.classfile.Constants.JVM_ArrayType_Long;
import static com.oracle.svm.espresso.classfile.Constants.JVM_ArrayType_Object;
import static com.oracle.svm.espresso.classfile.Constants.JVM_ArrayType_Short;
import static com.oracle.svm.espresso.classfile.Constants.JVM_ArrayType_Void;
import static com.oracle.svm.shared.Uninterruptible.CALLED_FROM_UNINTERRUPTIBLE_CODE;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

import org.graalvm.nativeimage.ImageSingletons;
import org.graalvm.nativeimage.Isolate;
import org.graalvm.nativeimage.ObjectHandle;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.StackValue;
import org.graalvm.nativeimage.c.function.CEntryPoint;
import org.graalvm.nativeimage.c.function.CFunctionPointer;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.word.Pointer;
import org.graalvm.word.PointerBase;
import org.graalvm.word.impl.Word;

import com.oracle.objectfile.BasicProgbitsSectionImpl;
import com.oracle.objectfile.ObjectFile;
import com.oracle.objectfile.SectionName;
import com.oracle.svm.core.ForeignSupport;
import com.oracle.svm.core.SubstrateOptions;
import com.oracle.svm.core.SubstrateTarget;
import com.oracle.svm.guest.staging.core.hub.DynamicHub;
import com.oracle.svm.jvmci.shared.meta.DeoptStub;
import com.oracle.svm.core.graal.code.InterpreterAccessStubData;
import com.oracle.svm.core.graal.code.PreparedSignature;
import com.oracle.svm.core.graal.code.PreparedSignature.ArgumentAdaptation;
import com.oracle.svm.core.graal.code.SubstrateBackendWithAssembler;
import com.oracle.svm.core.graal.meta.ArgumentLayout;
import com.oracle.svm.core.graal.nodes.VaListInitializationNode;
import com.oracle.svm.core.graal.nodes.VaListNextArgNode;
import com.oracle.svm.guest.staging.core.heap.GCCause;
import com.oracle.svm.guest.staging.core.heap.Heap;
import com.oracle.svm.core.hub.DynamicHubUtils;
import com.oracle.svm.core.interpreter.InterpreterJNIMethodIds;
import com.oracle.svm.core.hub.crema.CremaResolvedJavaMethod;
import com.oracle.svm.core.hub.crema.CremaSupport;
import com.oracle.svm.core.interpreter.InterpreterEnterStub;
import com.oracle.svm.core.interpreter.InterpreterForeignFunctionsSupport;
import com.oracle.svm.core.interpreter.InterpreterForeignFunctionsSupport.ForeignDowncallPlan;
import com.oracle.svm.core.interpreter.InterpreterForeignFunctionsSupport.ForeignUpcallData;
import com.oracle.svm.core.interpreter.InterpreterForeignFunctionsSupport.ForeignUpcallPlan;
import com.oracle.svm.core.interpreter.InterpreterSupport;
import com.oracle.svm.core.jni.JNIMethodSupport;
import com.oracle.svm.core.jni.JNIObjectHandles;
import com.oracle.svm.core.jni.access.JNINativeLinkage;
import com.oracle.svm.core.jni.headers.JNIEnvironment;
import com.oracle.svm.core.jni.headers.JNIMethodId;
import com.oracle.svm.core.jni.headers.JNIObjectHandle;
import com.oracle.svm.core.monitor.MonitorInflationCause;
import com.oracle.svm.core.monitor.MonitorSupport;
import com.oracle.svm.core.nodes.CFunctionEpilogueNode;
import com.oracle.svm.core.nodes.CFunctionPrologueNode;
import com.oracle.svm.core.thread.VMThreads.StatusSupport;
import com.oracle.svm.espresso.shared.resolver.CallKind;
import com.oracle.svm.graal.meta.SubstrateInstalledCodeImpl;
import com.oracle.svm.guest.staging.c.CGlobalData;
import com.oracle.svm.guest.staging.c.CGlobalDataFactory;
import com.oracle.svm.guest.staging.c.function.CEntryPointActions;
import com.oracle.svm.guest.staging.c.function.CEntryPointErrors;
import com.oracle.svm.guest.staging.c.function.CEntryPointOptions;
import com.oracle.svm.guest.staging.core.graal.KnownIntrinsics;
import com.oracle.svm.guest.staging.core.handles.ThreadLocalHandles;
import com.oracle.svm.guest.staging.core.heap.UnknownPrimitiveField;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalBytes;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalFactory;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalObject;
import com.oracle.svm.guest.staging.jdk.InternalVMMethod;
import com.oracle.svm.hosted.image.AbstractImage;
import com.oracle.svm.hosted.image.NativeImage;
import com.oracle.svm.hosted.image.RelocatableBuffer;
import com.oracle.svm.hosted.meta.HostedMethod;
import com.oracle.svm.interpreter.metadata.InterpreterResolvedJavaMethod;
import com.oracle.svm.interpreter.metadata.InterpreterResolvedObjectType;
import com.oracle.svm.interpreter.metadata.InterpreterUniverse;
import com.oracle.svm.shared.AlwaysInline;
import com.oracle.svm.shared.NeverInline;
import com.oracle.svm.shared.Uninterruptible;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.AllAccess;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.DisallowLayered;
import com.oracle.svm.shared.singletons.traits.BuiltinTraits.NoLayeredCallbacks;
import com.oracle.svm.shared.singletons.traits.SingletonTraits;
import com.oracle.svm.shared.util.NumUtil;
import com.oracle.svm.shared.util.VMError;

import jdk.graal.compiler.core.common.LIRKind;
import jdk.vm.ci.code.InstalledCode;
import jdk.vm.ci.code.RegisterConfig;
import jdk.vm.ci.code.ValueKindFactory;
import jdk.vm.ci.meta.JavaKind;

/**
 * Generates and owns the machine-code stubs used to enter Crema interpreter methods from compiled
 * code and from vtable dispatch.
 *
 * <p>
 * The runtime entry helpers form an ABI boundary: while they are deciding whether a valid compiled
 * entry point can be used, references may be held in locations that the GC does not describe and
 * installed code must not be deoptimized between the entry-point lookup and the branch to that
 * code. Those helpers therefore remain {@link Uninterruptible} until the slow path is known to be
 * required.
 *
 * <p>
 * When no compiled body is available, execution deliberately switches back to interruptible Java
 * code before calling {@link Interpreter#execute(InterpreterResolvedJavaMethod, Object[])}. Guest
 * Java exceptions are then propagated according to the normal interpreter entry-point contract, so
 * callers observe the same exception they would have seen from a compiled call.
 */
@InternalVMMethod
public abstract class InterpreterStubSection {
    @Platforms(Platform.HOSTED_ONLY.class) //
    public static final SectionName SVM_INTERP = new SectionName.ProgbitsSectionName("svm_interp");

    private static final CGlobalData<Pointer> BASE = CGlobalDataFactory.forSymbol(nameForVTableIndex(0));

    private static final CGlobalData<CCharPointer> FFM_UPCALL_ENTER_ERROR = CGlobalDataFactory.createCString("Could not enter isolate for FFM upcall.");

    private static final String REASON_REFERENCES_ON_STACK = "stack frame might contain object references that are not known to the GC";

    private static final String REASON_DEOPT_INSTALLED_CODE = "InstalledCode can be deoptimized or freed at a safepoint.";

    private static final String SWITCH_TO_UNINTERRUPTIBLE = "switch to uninterruptible";

    /*
     * On AMD64, the 16-byte trampoline, 4,094 16-byte stubs, and the 13-byte .fini section
     * fit in one 64-KiB interval. One more stub would move .fini into the next interval.
     */
    static final int MAX_VTABLE_STUBS = 4 * 1024 - 2;

    protected final SubstrateTarget target;
    protected final RegisterConfig registerConfig;
    protected final ValueKindFactory<LIRKind> valueKindFactory;

    @Platforms(Platform.HOSTED_ONLY.class) //
    private ObjectFile.ProgbitsSectionImpl stubsBufferImpl;

    @Platforms(Platform.HOSTED_ONLY.class) //
    private final Map<InterpreterResolvedJavaMethod, Integer> enterTrampolineOffsets = new HashMap<>();
    @Platforms(Platform.HOSTED_ONLY.class) //
    private int vTableStubBaseOffset = -1;

    private final ArgumentLayout argumentLayout;

    protected InterpreterStubSection(RegisterConfig registerConfig, ArgumentLayout argumentLayout) {
        this.target = SubstrateTarget.singleton();
        this.registerConfig = registerConfig;
        this.valueKindFactory = javaKind -> LIRKind.fromJavaKind(this.target.arch, javaKind);
        this.argumentLayout = argumentLayout;
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public void createInterpreterEnterStubSection(AbstractImage image, Collection<InterpreterResolvedJavaMethod> methods, SubstrateBackendWithAssembler<?> backend) {
        ObjectFile objectFile = image.getObjectFile();
        byte[] stubsBlob = generateEnterStubs(backend, methods);

        RelocatableBuffer stubsBuffer = new RelocatableBuffer(stubsBlob.length, objectFile.getByteOrder());
        stubsBufferImpl = new BasicProgbitsSectionImpl(stubsBuffer.getBackingArray());
        ObjectFile.Section stubsSection = objectFile.newProgbitsSection(SVM_INTERP.getFormatDependentName(objectFile.getFormat()), objectFile.getPageSize(), false, true, stubsBufferImpl);

        stubsBuffer.getByteBuffer().put(stubsBlob, 0, stubsBlob.length);

        boolean internalSymbolsAreGlobal = SubstrateOptions.InternalSymbolsAreGlobal.getValue();
        objectFile.createDefinedSymbol("interp_enter_trampoline", stubsSection, 0, 0, true, internalSymbolsAreGlobal, internalSymbolsAreGlobal);

        for (InterpreterResolvedJavaMethod method : enterTrampolineOffsets.keySet()) {
            int offset = enterTrampolineOffsets.get(method);
            objectFile.createDefinedSymbol(nameForInterpMethod(method), stubsSection, offset, target.wordSize, true, internalSymbolsAreGlobal, internalSymbolsAreGlobal);
        }
    }

    public static String nameForInterpMethod(InterpreterResolvedJavaMethod method) {
        return "interp_enter_" + NativeImage.localSymbolNameForMethod(method);
    }

    public static String nameForVTableIndex(int vTableIndex) {
        return "crema_enter_" + String.format("%04d", vTableIndex);
    }

    public static Pointer getCremaStubForVTableIndex(int vTableIndex) {
        VMError.guarantee(vTableIndex >= 0 && vTableIndex < MAX_VTABLE_STUBS);
        return BASE.get().add(vTableIndex * ImageSingletons.lookup(InterpreterStubSection.class).getVTableStubSize());
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    public void createInterpreterVTableEnterStubSection(AbstractImage image, SubstrateBackendWithAssembler<?> backend) {
        ObjectFile objectFile = image.getObjectFile();
        byte[] stubsBlob = generateVTableEnterStubs(backend, MAX_VTABLE_STUBS);

        RelocatableBuffer stubsBuffer = new RelocatableBuffer(stubsBlob.length, objectFile.getByteOrder());
        stubsBufferImpl = new BasicProgbitsSectionImpl(stubsBuffer.getBackingArray());

        // TODO: if the section should be re-used, we need to respect the offsets into this section.
        // or just a new dedicated section?
        ObjectFile.Section stubsSection = objectFile.newProgbitsSection(SVM_INTERP.getFormatDependentName(objectFile.getFormat()), objectFile.getPageSize(), false, true, stubsBufferImpl);

        stubsBuffer.getByteBuffer().put(stubsBlob, 0, stubsBlob.length);

        boolean internalSymbolsAreGlobal = SubstrateOptions.InternalSymbolsAreGlobal.getValue();
        objectFile.createDefinedSymbol("crema_enter_trampoline", stubsSection, 0, 0, true, internalSymbolsAreGlobal, internalSymbolsAreGlobal);

        assert vTableStubBaseOffset != -1;
        for (int vTableIndex = 0; vTableIndex < MAX_VTABLE_STUBS; vTableIndex++) {
            int codeOffset = vTableStubBaseOffset + vTableIndex * getVTableStubSize();
            String symbolName = nameForVTableIndex(vTableIndex);
            objectFile.createDefinedSymbol(symbolName, stubsSection, codeOffset, target.wordSize, true, internalSymbolsAreGlobal, internalSymbolsAreGlobal);
        }
    }

    protected void recordVTableStubBaseOffset(int codeOffset) {
        assert vTableStubBaseOffset == -1;
        vTableStubBaseOffset = codeOffset;
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    protected void recordEnterTrampoline(InterpreterResolvedJavaMethod m, int position) {
        enterTrampolineOffsets.put(m, position);
    }

    protected abstract byte[] generateEnterStubs(SubstrateBackendWithAssembler<?> backend, Collection<InterpreterResolvedJavaMethod> methods);

    protected abstract byte[] generateVTableEnterStubs(SubstrateBackendWithAssembler<?> backend, int maxVTableIndex);

    public abstract int getVTableStubSize();

    @Platforms(Platform.HOSTED_ONLY.class)
    public void markEnterStubPatch(HostedMethod enterStub) {
        markEnterStubPatch(stubsBufferImpl, enterStub);
    }

    @Platforms(Platform.HOSTED_ONLY.class)
    protected abstract void markEnterStubPatch(ObjectFile.ProgbitsSectionImpl pltBuffer, HostedMethod enterStub);

    interface ThreadLocalInterpreterHandle extends ObjectHandle, PointerBase {
    }

    @SuppressWarnings("rawtypes") //
    public static final FastThreadLocalObject<ThreadLocalHandles> TL_HANDLES = FastThreadLocalFactory.createObject(ThreadLocalHandles.class, "Interpreter handles for enter stub");

    private static final FastThreadLocalBytes<Pointer> TL_LEAVE_STACK_BUFFER = FastThreadLocalFactory.createBytes(InterpreterAccessStubData::getStackBufferSize,
                    "Interpreter leave stub stack buffer");

    @SuppressWarnings("unchecked")
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static ThreadLocalHandles<ThreadLocalInterpreterHandle> tlsHandles() {
        return TL_HANDLES.get();
    }

    @DeoptStub(stubType = DeoptStub.StubType.InterpreterEnterStub)
    @NeverInline("needs ABI boundary")
    @Uninterruptible(reason = REASON_REFERENCES_ON_STACK)
    @InterpreterEnterStub(InterpreterEnterStub.Kind.EST_OFFSET)
    public static long enterMethodInterpreterStub(int interpreterMethodESTOffset, Pointer enterData) {
        DebuggerSupport debuggerSupport = ImageSingletons.lookup(DebuggerSupport.class);

        InterpreterUniverse interpreterUniverse = debuggerSupport.getUniverseOrNull();
        VMError.guarantee(interpreterUniverse != null);

        InterpreterResolvedJavaMethod interpreterMethod = (InterpreterResolvedJavaMethod) interpreterUniverse.getMethodForESTOffset(interpreterMethodESTOffset);
        VMError.guarantee(interpreterMethod != null);

        return enterHelper(interpreterMethod, enterData);
    }

    @DeoptStub(stubType = DeoptStub.StubType.InterpreterEnterStub)
    @NeverInline("needs ABI boundary")
    @Uninterruptible(reason = REASON_REFERENCES_ON_STACK)
    @InterpreterEnterStub(InterpreterEnterStub.Kind.DIRECT)
    public static long enterDirectInterpreterStub(InterpreterResolvedJavaMethod interpreterMethod, Pointer enterData) {
        VMError.guarantee(interpreterMethod != null);

        return enterHelper(interpreterMethod, enterData);
    }

    @DeoptStub(stubType = DeoptStub.StubType.InterpreterEnterStub)
    @NeverInline("needs ABI boundary")
    @Uninterruptible(reason = REASON_REFERENCES_ON_STACK)
    @InterpreterEnterStub(InterpreterEnterStub.Kind.VTABLE)
    public static long enterVTableInterpreterStub(int vTableIndex, Pointer enterData) {
        InterpreterAccessStubData accessHelper = ImageSingletons.lookup(InterpreterAccessStubData.class);

        /* assuming that this is a virtual method, i.e. has a 'this' argument */
        Object receiver = ((Pointer) Word.pointer(accessHelper.getGpArgumentAt(0, NO_STACK_OFFSET, enterData))).toObject();

        DynamicHub hub = DynamicHub.fromClass(receiver.getClass());
        InterpreterResolvedObjectType thisType = (InterpreterResolvedObjectType) DynamicHubUtils.getInterpreterType(hub);
        InterpreterResolvedJavaMethod interpreterMethod = thisType.getVtable()[vTableIndex];

        return enterHelper(interpreterMethod, enterData);
    }

    public static final class FFMUpcallEnterPrologue implements CEntryPointOptions.Prologue {
        @Uninterruptible(reason = "prologue")
        public static void enter(Isolate isolate) {
            int enterResult = CEntryPointActions.enterAttachThread(isolate, true);
            if (enterResult != CEntryPointErrors.NO_ERROR) {
                CEntryPointActions.failFatally(enterResult, FFM_UPCALL_ENTER_ERROR.get());
            }
        }
    }

    @CEntryPoint(include = CEntryPoint.NotIncludedAutomatically.class, publishAs = CEntryPoint.Publish.NotPublished)
    @CEntryPointOptions(prologue = FFMUpcallEnterPrologue.class)
    public static long enterInterpreterForFFMUpcall(Pointer runtimeData, @SuppressWarnings("unused") Isolate isolate, Pointer enterData) throws Throwable {
        /* The trampoline keeps the runtime data pinned, explicitly when necessary, for its lifetime. */
        ForeignUpcallData data = (ForeignUpcallData) runtimeData.toObject();
        ForeignUpcallPlan plan = data.plan();
        InterpreterAccessStubData accessHelper = ImageSingletons.lookup(InterpreterAccessStubData.class);
        Pointer upcallData = accessHelper.getFFMUpcallData();
        int[] argumentTypes = plan.signature().getArgumentTypes();
        Object[] arguments = new Object[argumentTypes.length];
        Pointer returnBuffer = Word.nullPointer();
        for (int i = 0; i < argumentTypes.length; i++) {
            int argumentType = argumentTypes[i];
            if (PreparedSignature.isStubLocation(argumentType)) {
                VMError.guarantee(PreparedSignature.getStubLocation(argumentType) == PreparedSignature.STUB_LOCATION_RETURN_BUFFER && returnBuffer.isNull(),
                                "Unexpected stub location for a foreign upcall argument");
                returnBuffer = accessHelper.getFFMUpcallReturnBuffer(upcallData);
                arguments[i] = returnBuffer.rawValue();
            } else {
                arguments[i] = readForeignUpcallArgument(accessHelper, enterData, argumentType);
            }
        }

        VMError.guarantee(plan.buffersReturn() == returnBuffer.isNonNull(), "Unexpected foreign upcall return buffer");
        Object result = data.target().invokeWithArguments(arguments);
        if (plan.buffersReturn()) {
            copyReturnBufferToUpcallData(accessHelper, upcallData, returnBuffer, plan.preparedReturns());
        } else {
            int returnKind = plan.signature().getReturnKind().getBasicType();
            long rawResult = encodeReturnValue(returnKind, result, ObjectReturnKind.NONE);
            if (isFloatingPointArgument(returnKind)) {
                accessHelper.setFpArgumentAt(0, NO_STACK_OFFSET, upcallData, rawResult);
            } else {
                writeUpcallGpResultToUpcallData(accessHelper, 0, upcallData, rawResult);
            }
        }
        return upcallData.rawValue();
    }

    @AlwaysInline("Performance")
    private static Object readForeignUpcallArgument(InterpreterAccessStubData accessHelper, Pointer enterData, int argumentType) {
        int basicType = PreparedSignature.getKind(argumentType).getBasicType();
        int register = PreparedSignature.getRegister(argumentType);
        int stackOffset = PreparedSignature.getStackOffset(argumentType);
        long raw = isFloatingPointArgument(basicType) ? accessHelper.getFpArgumentAt(register, stackOffset, enterData) : readIncomingGpArgument(accessHelper, register, stackOffset, enterData);
        return decodeIncomingArgument(raw, basicType, basicType, ObjectArgumentKind.NONE);
    }

    @AlwaysInline("Performance")
    private static Object decodeIncomingArgument(long raw, int sourceKind, int targetKind, ObjectArgumentKind objectKind) {
        return switch (targetKind) {
            case JVM_ArrayType_Boolean -> (raw & 0xff) != 0;
            case JVM_ArrayType_Byte -> (byte) raw;
            case JVM_ArrayType_Short -> (short) raw;
            case JVM_ArrayType_Char -> (char) raw;
            case JVM_ArrayType_Int -> (int) raw;
            case JVM_ArrayType_Long -> raw;
            case JVM_ArrayType_Object -> switch (objectKind) {
                case JNI_HANDLE -> JNIObjectHandles.getObject(Word.pointer(raw));
                case INTERPRETER_HANDLE -> {
                    ThreadLocalInterpreterHandle handle = Word.pointer(raw);
                    yield handle.rawValue() == 0L ? null : tlsHandles().getObject(handle);
                }
                default -> throw VMError.shouldNotReachHereAtRuntime();
            };
            // JNI varargs promote float arguments to double.
            case JVM_ArrayType_Float -> sourceKind == JVM_ArrayType_Double ? (float) Double.longBitsToDouble(raw) : Float.intBitsToFloat((int) raw);
            case JVM_ArrayType_Double -> Double.longBitsToDouble(raw);
            default -> throw VMError.shouldNotReachHereAtRuntime();
        };
    }

    private static void copyReturnBufferToUpcallData(InterpreterAccessStubData accessHelper, Pointer upcallData, Pointer returnBuffer, int[] preparedReturns) {
        int offset = 0;
        for (int preparedReturn : preparedReturns) {
            JavaKind kind = PreparedSignature.getKind(preparedReturn);
            if (kind == JavaKind.Double) {
                int registerIndex = PreparedSignature.getRegister(preparedReturn);
                accessHelper.setFpResultLaneAt(upcallData, registerIndex, 0, returnBuffer.readLong(offset));
                if (PreparedSignature.isWideFpReturn(preparedReturn)) {
                    accessHelper.setFpResultLaneAt(upcallData, registerIndex, 1, returnBuffer.readLong(offset + Long.BYTES));
                    offset += 2 * Long.BYTES;
                } else {
                    offset += Long.BYTES;
                }
            } else {
                VMError.guarantee(kind == JavaKind.Long);
                VMError.guarantee(!PreparedSignature.isWideFpReturn(preparedReturn));
                writeUpcallGpResultToUpcallData(accessHelper, PreparedSignature.getRegister(preparedReturn), upcallData, returnBuffer.readLong(offset));
                offset += Long.BYTES;
            }
        }
    }

    @Uninterruptible(reason = SWITCH_TO_UNINTERRUPTIBLE)
    private static void writeUpcallGpResultToUpcallData(InterpreterAccessStubData accessHelper, int register, Pointer upcallData, long value) {
        accessHelper.setGpArgumentAtIncoming(register, NO_STACK_OFFSET, upcallData, value);
    }

    @Uninterruptible(reason = SWITCH_TO_UNINTERRUPTIBLE)
    private static long readIncomingGpArgument(InterpreterAccessStubData accessHelper, int register, int stackOffset, Pointer enterData) {
        return accessHelper.getGpArgumentAt(register, stackOffset, enterData);
    }

    public static long enterInterpreterForJNIUpcallArrayVirtual(JNIObjectHandle receiverOrClass, JNIMethodId methodId, Pointer array) throws InstantiationException {
        InterpreterResolvedJavaMethod method = (InterpreterResolvedJavaMethod) InterpreterJNIMethodIds.getMethod(methodId);
        Object[] args = prepareJNIUpcallArgsFromArray(receiverOrClass, method, array, false);
        return enterInterpreterForJNIUpcallVirtual(method, args);
    }

    public static long enterInterpreterForJNIUpcallArrayNonVirtual(JNIObjectHandle receiverOrClass, JNIMethodId methodId, Pointer array) throws InstantiationException {
        InterpreterResolvedJavaMethod method = (InterpreterResolvedJavaMethod) InterpreterJNIMethodIds.getMethod(methodId);
        Object[] args = prepareJNIUpcallArgsFromArray(receiverOrClass, method, array, false);
        return enterInterpreterForJNIUpcallNonVirtual(method, args);
    }

    public static long enterInterpreterForJNIUpcallArrayReadDoubleForFloatVirtual(JNIObjectHandle receiverOrClass, JNIMethodId methodId, Pointer array) throws InstantiationException {
        InterpreterResolvedJavaMethod method = (InterpreterResolvedJavaMethod) InterpreterJNIMethodIds.getMethod(methodId);
        Object[] args = prepareJNIUpcallArgsFromArray(receiverOrClass, method, array, true);
        return enterInterpreterForJNIUpcallVirtual(method, args);
    }

    public static long enterInterpreterForJNIUpcallArrayReadDoubleForFloatNonVirtual(JNIObjectHandle receiverOrClass, JNIMethodId methodId, Pointer array) throws InstantiationException {
        InterpreterResolvedJavaMethod method = (InterpreterResolvedJavaMethod) InterpreterJNIMethodIds.getMethod(methodId);
        Object[] args = prepareJNIUpcallArgsFromArray(receiverOrClass, method, array, true);
        return enterInterpreterForJNIUpcallNonVirtual(method, args);
    }

    public static long enterInterpreterForJNIUpcallVarargsVirtual(JNIObjectHandle receiverOrClass, JNIMethodId methodId, Pointer jniEnterData) throws InstantiationException {
        InterpreterResolvedJavaMethod method = (InterpreterResolvedJavaMethod) InterpreterJNIMethodIds.getMethod(methodId);
        Object[] args = prepareJNIUpcallArgsFromVarargs(receiverOrClass, method, jniEnterData, false);
        return enterInterpreterForJNIUpcallVirtual(method, args);
    }

    public static long enterInterpreterForJNIUpcallVarargsNonVirtual(JNIObjectHandle receiverOrClass, JNIMethodId methodId, Pointer jniEnterData) throws InstantiationException {
        InterpreterResolvedJavaMethod method = (InterpreterResolvedJavaMethod) InterpreterJNIMethodIds.getMethod(methodId);
        Object[] args = prepareJNIUpcallArgsFromVarargs(receiverOrClass, method, jniEnterData, true);
        return enterInterpreterForJNIUpcallNonVirtual(method, args);
    }

    public static long enterInterpreterForJNIUpcallVaListVirtual(JNIObjectHandle receiverOrClass, JNIMethodId methodId, Pointer vaList) throws InstantiationException {
        InterpreterResolvedJavaMethod method = (InterpreterResolvedJavaMethod) InterpreterJNIMethodIds.getMethod(methodId);
        Pointer vaListInitialized = VaListInitializationNode.vaListInitialization(vaList);
        Object[] args = prepareJNIUpcallArgsFromVaList(receiverOrClass, method, vaListInitialized);
        return enterInterpreterForJNIUpcallVirtual(method, args);
    }

    public static long enterInterpreterForJNIUpcallVaListNonVirtual(JNIObjectHandle receiverOrClass, JNIMethodId methodId, Pointer vaList) throws InstantiationException {
        InterpreterResolvedJavaMethod method = (InterpreterResolvedJavaMethod) InterpreterJNIMethodIds.getMethod(methodId);
        Pointer vaListInitialized = VaListInitializationNode.vaListInitialization(vaList);
        Object[] args = prepareJNIUpcallArgsFromVaList(receiverOrClass, method, vaListInitialized);
        return enterInterpreterForJNIUpcallNonVirtual(method, args);
    }

    private static long enterInterpreterForJNIUpcallVirtual(InterpreterResolvedJavaMethod method, Object[] args) {
        return enterInterpreterForJNIUpcall(method, args, CallKind.getCallKind(method));
    }

    private static long enterInterpreterForJNIUpcallNonVirtual(InterpreterResolvedJavaMethod method, Object[] args) {
        return enterInterpreterForJNIUpcall(method, args, CallKind.DIRECT);
    }

    private static long enterInterpreterForJNIUpcall(InterpreterResolvedJavaMethod method, Object[] args, CallKind callKind) {
        Object result = CremaSupport.singleton().execute(method, args, callKind);
        if (method.isConstructor()) {
            return encodeReturnValue(JVM_ArrayType_Object, args[0], ObjectReturnKind.HANDLE);
        }
        return encodeReturnValue(method.getReturnBasicType(), result, ObjectReturnKind.HANDLE);
    }

    private static Object[] createJNIUpcallArgs(InterpreterResolvedJavaMethod method) {
        return new Object[method.getArgumentCount()];
    }

    private static int promoteJNIUpcallArgument(int basicType) {
        return switch (basicType) {
            // C varargs promote sub-words to int (C99, 6.5.2.2-6).
            case JVM_ArrayType_Boolean, JVM_ArrayType_Byte, JVM_ArrayType_Short, JVM_ArrayType_Char -> JVM_ArrayType_Int;
            // C varargs promote float to double (C99, 6.5.2.2-6).
            case JVM_ArrayType_Float -> JVM_ArrayType_Double;
            // JNI object arguments are handles represented as machine words.
            default -> basicType;
        };
    }

    private static Object[] prepareJNIUpcallArgsFromArray(JNIObjectHandle receiverOrClass, InterpreterResolvedJavaMethod method, Pointer array, boolean readDoubleForFloat)
                    throws InstantiationException {
        int offset = 0;
        Object[] args = createJNIUpcallArgs(method);
        int index = prepareJNIUpcallReceiver(receiverOrClass, method, args);
        for (int i = index; i < args.length; i++) {
            int basicType = method.getArgumentBasicType(i);
            args[i] = readJNIUpcallArray(array, offset, basicType, readDoubleForFloat);
            offset += SubstrateTarget.getWordSize();
        }
        return args;
    }

    private static int prepareJNIUpcallReceiver(JNIObjectHandle receiverOrClass, InterpreterResolvedJavaMethod method, Object[] args) throws InstantiationException {
        if (!method.hasReceiver()) {
            return 0;
        }
        Object receiver = JNIObjectHandles.getObject(receiverOrClass);

        if (method.isConstructor()) {
            /*
             * The called function could either be NewObject or Call<Type>Method with a constructor
             * (without creating a new object).
             *
             * To distinguish them, we look at the second parameter, which is either `jobject obj` (the
             * receiver object) for `Call<Type>Method`, or `jclass clazz` (hub of the receiver object)
             * for `NewObject`.
             */
            if (receiver == InterpreterSupport.singleton().toClass(method.getDeclaringClass())) {
                receiver = CremaSupport.singleton().allocateInstance(method.getDeclaringClass());
            }
        }
        args[0] = receiver;
        return 1;
    }

    @AlwaysInline("Performance")
    private static Object readJNIUpcallArray(Pointer array, int offset, int basicType, boolean readDoubleForFloat) {
        return switch (basicType) {
            case JVM_ArrayType_Boolean -> array.readByte(offset) != 0;
            case JVM_ArrayType_Byte -> array.readByte(offset);
            case JVM_ArrayType_Short -> array.readShort(offset);
            case JVM_ArrayType_Char -> array.readChar(offset);
            case JVM_ArrayType_Int -> array.readInt(offset);
            case JVM_ArrayType_Long -> array.readLong(offset);
            case JVM_ArrayType_Float -> readDoubleForFloat
                            ? (float) array.readDouble(offset)
                            : array.readFloat(offset);
            case JVM_ArrayType_Double -> array.readDouble(offset);
            case JVM_ArrayType_Object -> JNIObjectHandles.getObject(array.readWord(offset));
            default -> throw VMError.shouldNotReachHereAtRuntime();
        };
    }

    private static Object[] prepareJNIUpcallArgsFromVarargs(JNIObjectHandle receiverOrClass, InterpreterResolvedJavaMethod method, Pointer jniEnterData, boolean nonVirtual)
                    throws InstantiationException {
        InterpreterAccessStubData accessHelper = ImageSingletons.lookup(InterpreterAccessStubData.class);
        int sourceLeadingArgumentCount = nonVirtual ? 4 : 3;
        int argumentIndex = sourceLeadingArgumentCount;
        int gpIndex = sourceLeadingArgumentCount;
        int fpIndex = 0;
        ArgumentLayout argumentLayout = getArgumentLayout();
        int stackOffset = argumentLayout.getInitialArgumentStackOffset(true);
        Object[] args = createJNIUpcallArgs(method);
        int targetArgumentIndex = prepareJNIUpcallReceiver(receiverOrClass, method, args);
        /*
         * Varargs JNI calls start with JNIEnv, the receiver/class handle, and the jmethodID. The
         * non-virtual variants have one additional class handle before the jmethodID that selects the
         * implementation class, so Java arguments start after 4 native arguments instead of 3.
        */
        for (; targetArgumentIndex < args.length; targetArgumentIndex++) {
            int targetKind = method.getArgumentBasicType(targetArgumentIndex);
            int sourceKind = promoteJNIUpcallArgument(targetKind);
            boolean floatingPoint = isFloatingPointArgument(sourceKind);
            int register = argumentLayout.getArgumentRegisterIndex(true, floatingPoint, argumentIndex, gpIndex, fpIndex);
            int argumentStackOffset = getArgumentStackOffset(argumentLayout, true, sourceKind, register, stackOffset);
            stackOffset = advanceStackOffset(argumentLayout, true, sourceKind, argumentStackOffset, stackOffset);
            long raw;
            if (floatingPoint) {
                raw = accessHelper.getFpArgumentAt(register, argumentStackOffset, jniEnterData);
                fpIndex++;
            } else {
                raw = readIncomingGpArgument(accessHelper, register, argumentStackOffset, jniEnterData);
                gpIndex++;
            }
            args[targetArgumentIndex] = decodeIncomingArgument(raw, sourceKind, targetKind, ObjectArgumentKind.JNI_HANDLE);
            argumentIndex++;
        }
        return args;
    }

    private static Object[] prepareJNIUpcallArgsFromVaList(JNIObjectHandle receiverOrClass, InterpreterResolvedJavaMethod method, Pointer vaList) throws InstantiationException {
        Object[] args = createJNIUpcallArgs(method);
        int index = prepareJNIUpcallReceiver(receiverOrClass, method, args);
        for (int i = index; i < args.length; i++) {
            int basicType = method.getArgumentBasicType(i);
            args[i] = readJNIUpcallVaList(vaList, basicType);
        }
        return args;
    }

    @AlwaysInline("Performance")
    private static Object readJNIUpcallVaList(Pointer vaList, int basicType) {
        return switch (basicType) {
            case JVM_ArrayType_Boolean -> readJNIUpcallVaListBoolean(vaList);
            case JVM_ArrayType_Byte -> readJNIUpcallVaListByte(vaList);
            case JVM_ArrayType_Short -> readJNIUpcallVaListShort(vaList);
            case JVM_ArrayType_Char -> readJNIUpcallVaListChar(vaList);
            case JVM_ArrayType_Int -> readJNIUpcallVaListInt(vaList);
            case JVM_ArrayType_Long -> readJNIUpcallVaListLong(vaList);
            case JVM_ArrayType_Object -> JNIObjectHandles.getObject(Word.pointer(readJNIUpcallVaListLong(vaList)));
            case JVM_ArrayType_Float -> readJNIUpcallVaListFloat(vaList);
            case JVM_ArrayType_Double -> readJNIUpcallVaListDouble(vaList);
            default -> throw VMError.shouldNotReachHereAtRuntime();
        };
    }

    @AlwaysInline("Performance")
    private static boolean readJNIUpcallVaListBoolean(Pointer vaList) {
        return VaListNextArgNode.vaListNextBoolean(JavaKind.Boolean, vaList);
    }

    @AlwaysInline("Performance")
    private static byte readJNIUpcallVaListByte(Pointer vaList) {
        return VaListNextArgNode.vaListNextByte(JavaKind.Byte, vaList);
    }

    @AlwaysInline("Performance")
    private static short readJNIUpcallVaListShort(Pointer vaList) {
        return VaListNextArgNode.vaListNextShort(JavaKind.Short, vaList);
    }

    @AlwaysInline("Performance")
    private static char readJNIUpcallVaListChar(Pointer vaList) {
        return VaListNextArgNode.vaListNextChar(JavaKind.Char, vaList);
    }

    @AlwaysInline("Performance")
    private static int readJNIUpcallVaListInt(Pointer vaList) {
        return VaListNextArgNode.vaListNextInt(JavaKind.Int, vaList);
    }

    @AlwaysInline("Performance")
    private static long readJNIUpcallVaListLong(Pointer vaList) {
        return VaListNextArgNode.vaListNextLong(JavaKind.Long, vaList);
    }

    @AlwaysInline("Performance")
    private static float readJNIUpcallVaListFloat(Pointer vaList) {
        return VaListNextArgNode.vaListNextFloat(JavaKind.Float, vaList);
    }

    @AlwaysInline("Performance")
    private static double readJNIUpcallVaListDouble(Pointer vaList) {
        return VaListNextArgNode.vaListNextDouble(JavaKind.Double, vaList);
    }

    private enum ObjectReturnKind {
        NONE,
        HANDLE,
        OOP
    }

    private enum ObjectArgumentKind {
        NONE,
        JNI_HANDLE,
        INTERPRETER_HANDLE
    }

    @AlwaysInline("Performance")
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static long encodeReturnValue(int returnKind, Object retVal, ObjectReturnKind objectKind) {
        /*
         * A return-type mismatch violates an interpreter invariant. Fail with a fatal VM error from
         * the explicit assertions instead of leaking a ClassCastException from this internal VM
         * method.
         */
        return switch (returnKind) {
            case JVM_ArrayType_Boolean -> {
                InterpreterUtil.assertion(retVal instanceof Boolean, "invalid return type");
                yield ((Boolean) retVal) ? 1 : 0;
            }
            case JVM_ArrayType_Byte -> {
                InterpreterUtil.assertion(retVal instanceof Byte, "invalid return type");
                yield ((Byte) retVal).longValue();
            }
            case JVM_ArrayType_Short -> {
                InterpreterUtil.assertion(retVal instanceof Short, "invalid return type");
                yield ((Short) retVal).longValue();
            }
            case JVM_ArrayType_Char -> {
                InterpreterUtil.assertion(retVal instanceof Character, "invalid return type");
                yield ((Character) retVal).charValue();
            }
            case JVM_ArrayType_Int -> {
                InterpreterUtil.assertion(retVal instanceof Integer, "invalid return type");
                yield ((Integer) retVal).longValue();
            }
            case JVM_ArrayType_Long -> {
                InterpreterUtil.assertion(retVal instanceof Long, "invalid return type");
                yield (Long) retVal;
            }
            case JVM_ArrayType_Float -> {
                InterpreterUtil.assertion(retVal instanceof Float, "invalid return type");
                yield Float.floatToRawIntBits((float) retVal);
            }
            case JVM_ArrayType_Double -> {
                InterpreterUtil.assertion(retVal instanceof Double, "invalid return type");
                yield Double.doubleToRawLongBits((double) retVal);
            }
            case JVM_ArrayType_Object -> switch (objectKind) {
                case HANDLE -> JNIObjectHandles.createLocal(retVal).rawValue();
                case OOP -> {
                    /*
                     * A tracked non-null reference cannot be merged with the primitive results at
                     * the method-end infopoint. Dropping the tracking is safe because no safepoint
                     * is possible between this conversion and the ABI handoff. However, the
                     * untracked conversion maps the compiled null representation to zero, so
                     * return the heap base which represents null in compiled code.
                     */
                    if (retVal == null) {
                        yield KnownIntrinsics.heapBase().rawValue();
                    }
                    yield Word.objectToUntrackedPointer(retVal).rawValue();
                }
                default -> throw VMError.shouldNotReachHereAtRuntime();
            };
            case JVM_ArrayType_Void -> 0;
            default -> throw VMError.shouldNotReachHereAtRuntime();
        };
    }

    /**
     * The "enter stub" pretends to be like a compiled method, with the advantage that the caller
     * does not need to know where the call ends up. Therefore, it has to look like a compiled
     * entrypoint.
     * <p>
     * The low-level stubs calling this helper spill native ABI arguments to the stack frame, see
     * {@link com.oracle.svm.core.graal.amd64.AMD64InterpreterStubs.InterpreterEnterStubContext} and
     * {@link com.oracle.svm.core.graal.aarch64.AArch64InterpreterStubs.InterpreterEnterStubContext}.
     * Its layout is defined in
     * {@link com.oracle.svm.core.graal.amd64.AMD64InterpreterStubs.InterpreterDataAMD64} and
     * {@link com.oracle.svm.core.graal.aarch64.AArch64InterpreterStubs.InterpreterDataAArch64}.
     * <p>
     * The ABI arguments can contain references which the GC is not aware of, so until they are
     * moved to a known location, a safepoint must be avoided. ThreadLocalHandles are used for that.
     *
     * @param interpreterMethod method that should run in the interpreter.
     * @param enterData pointer to struct that contains ABI arguments.
     * @return the raw ABI result. The low-level caller stub copies the result to both the integer
     *         and floating-point return registers, and the compiled caller reads the register for
     *         its declared return kind.
     */
    @AlwaysInline("Performance")
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static long enterHelper(InterpreterResolvedJavaMethod interpreterMethod, Pointer enterData) {
        InterpreterAccessStubData accessHelper = ImageSingletons.lookup(InterpreterAccessStubData.class);

        int argumentCount = interpreterMethod.getArgumentCount();
        int gpIndex = 0;
        int fpIndex = 0;
        ArgumentLayout argumentLayout = getArgumentLayout();
        int stackOffset = argumentLayout.getInitialArgumentStackOffset(false);

        ThreadLocalHandles<ThreadLocalInterpreterHandle> handles = tlsHandles();
        VMError.guarantee(handles.getHandleCount() == 0);
        int handleFrameId = handles.pushFrameUninterruptible(InterpreterAccessStubData.MAX_ARGUMENT_HANDLES - 1);

        int handleCount = 0;
        for (int i = 0; i < argumentCount; i++) {
            int argKind = interpreterMethod.getArgumentBasicType(i);
            boolean floatingPoint = isFloatingPointArgument(argKind);
            int register = argumentLayout.getArgumentRegisterIndex(false, floatingPoint, i, gpIndex, fpIndex);
            int argumentStackOffset = getArgumentStackOffset(argumentLayout, false, argKind, register, stackOffset);
            stackOffset = advanceStackOffset(argumentLayout, false, argKind, argumentStackOffset, stackOffset);
            if (argKind == JVM_ArrayType_Object) {
                /*
                 * The GC is not aware of references in enterData, therefore they are replaced with
                 * object handles before allowing safepoints again.
                 */
                long rawAddr = accessHelper.getGpArgumentAt(register, argumentStackOffset, enterData);
                Object obj = ((Pointer) Word.pointer(rawAddr)).toObject();
                if (obj == null) {
                    accessHelper.setGpArgumentAtIncoming(register, argumentStackOffset, enterData, 0L);
                } else {
                    ThreadLocalInterpreterHandle threadLocalInterpreterHandle = handles.tryCreateNonNullUninterruptible(obj);
                    VMError.guarantee(threadLocalInterpreterHandle.isNonNull());
                    accessHelper.setGpArgumentAtIncoming(register, argumentStackOffset, enterData, threadLocalInterpreterHandle.rawValue());
                    handleCount++;
                }
            }
            if (floatingPoint) {
                fpIndex++;
            } else {
                gpIndex++;
            }
        }

        Object retVal = enterInterpreterStub0(interpreterMethod, enterData, handleCount, handleFrameId);

        /*
         * enterData is a pointer into this stub's stack frame. The interpreter can block and cause
         * a virtual thread to migrate, so enterData must not be accessed after the interpreter
         * returns. Return the raw result directly instead.
         */
        return encodeReturnValue(interpreterMethod.getReturnBasicType(), retVal, ObjectReturnKind.OOP);
    }

    @Uninterruptible(reason = "Switch to interruptible code.", mayBeInlined = true, calleeMustBe = false)
    private static Object enterInterpreterStub0(InterpreterResolvedJavaMethod interpreterMethod, Pointer enterData, int handleCount, int handleFrameId) {
        TestingBackdoor.stressEnterStub();
        return enterInterpreterStubCore(interpreterMethod, enterData, handleCount, handleFrameId);
    }

    private static Object enterInterpreterStubCore(InterpreterResolvedJavaMethod interpreterMethod, Pointer enterData, int handleCount, int handleFrameId) {
        InterpreterAccessStubData accessHelper = ImageSingletons.lookup(InterpreterAccessStubData.class);
        ThreadLocalHandles<ThreadLocalInterpreterHandle> handles = tlsHandles();
        int count = interpreterMethod.getArgumentCount();
        int gpIndex = 0;
        int fpIndex = 0;
        ArgumentLayout argumentLayout = getArgumentLayout();
        int stackOffset = argumentLayout.getInitialArgumentStackOffset(false);

        Object[] args = new Object[count];

        for (int i = 0; i < count; i++) {
            int argKind = interpreterMethod.getArgumentBasicType(i);
            boolean floatingPoint = isFloatingPointArgument(argKind);
            int register = argumentLayout.getArgumentRegisterIndex(false, floatingPoint, i, gpIndex, fpIndex);
            int argumentStackOffset = getArgumentStackOffset(argumentLayout, false, argKind, register, stackOffset);
            stackOffset = advanceStackOffset(argumentLayout, false, argKind, argumentStackOffset, stackOffset);
            long raw;
            if (floatingPoint) {
                raw = accessHelper.getFpArgumentAt(register, argumentStackOffset, enterData);
                fpIndex++;
            } else {
                raw = readIncomingGpArgument(accessHelper, register, argumentStackOffset, enterData);
                gpIndex++;
            }
            args[i] = decodeIncomingArgument(raw, argKind, argKind, ObjectArgumentKind.INTERPRETER_HANDLE);
        }

        VMError.guarantee(handles.getHandleCount() == handleCount);
        VMError.guarantee(handleFrameId == handles.popFrame());

        if (interpreterMethod.isNative() && interpreterMethod instanceof CremaResolvedJavaMethod) {
            try {
                return Interpreter.JNIDowncallRoot.execute(interpreterMethod, args);
            } catch (Throwable t) {
                throw uncheckedThrow(t);
            }
        }

        return call(interpreterMethod, args, true);
    }

    /**
     * Leaves interpreter execution, invokes {@code entryPoint}, and returns the raw ABI result of
     * that call. For general-purpose returns this is the value from the integer return register;
     * for floating-point returns the leave-stub backend moves the raw bits from the floating-point
     * return register into the integer return register before returning to Java.
     */
    @DeoptStub(stubType = DeoptStub.StubType.InterpreterLeaveStub)
    @NeverInline("needs ABI boundary")
    @Uninterruptible(reason = REASON_REFERENCES_ON_STACK)
    @SuppressWarnings("unused")
    public static long leaveInterpreterStub(CFunctionPointer entryPoint, Pointer leaveData, long stackSize, boolean returnInFpRegister) {
        /*
         * The backend overwrites this value and makes the stub return the raw result of invoking
         * entryPoint instead. Nevertheless, it relies on entryPoint.rawValue() being in the integer
         * return register, so this Java method must not return a different value.
         */
        return entryPoint.rawValue();
    }

    @Uninterruptible(reason = REASON_DEOPT_INSTALLED_CODE)
    public static Object leaveInterpreter(CFunctionPointer compiledEntryPoint, InterpreterResolvedJavaMethod seedMethod, Object[] args) {
        return leaveInterpreterImpl(compiledEntryPoint, seedMethod, args);
    }

    /**
     * Enters Ristretto OSR-compiled code without marshaling Java method-entry arguments.
     *
     * The OSR graph must not read Java ABI parameters. It materializes live locals and monitors through
     * {@code RistrettoOSRSupport}'s thread-local transfer state instead. The method signature is
     * still used for the return kind and for the outgoing stack area size required by the leave stub.
     */
    @Uninterruptible(reason = REASON_DEOPT_INSTALLED_CODE)
    public static Object leaveInterpreterOSR(CFunctionPointer compiledEntryPoint, InterpreterResolvedJavaMethod seedMethod) {
        return leaveInterpreterImpl(compiledEntryPoint, seedMethod, null);
    }

    @Uninterruptible(reason = REASON_DEOPT_INSTALLED_CODE)
    private static Object leaveInterpreterImpl(CFunctionPointer compiledEntryPoint, InterpreterResolvedJavaMethod seedMethod, Object[] args) {
        InterpreterAccessStubData accessHelper = ImageSingletons.lookup(InterpreterAccessStubData.class);
        Pointer leaveData = StackValue.get(accessHelper.allocateStubDataSize());

        writeStackBufferToLeaveData(accessHelper, leaveData);
        // GR-55022: Stack overflow check should be done here
        return leaveInterpreter0(compiledEntryPoint, args, seedMethod, accessHelper, leaveData);
    }

    @AlwaysInline("Performance")
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static int getStackSize(int stackOffset) {
        InterpreterStubSection stubSection = ImageSingletons.lookup(InterpreterStubSection.class);
        return NumUtil.roundUp(stackOffset, stubSection.target.stackAlignment);
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static ArgumentLayout getArgumentLayout() {
        return ImageSingletons.lookup(InterpreterStubSection.class).argumentLayout;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static boolean isFloatingPointArgument(int basicType) {
        return basicType == JVM_ArrayType_Float || basicType == JVM_ArrayType_Double;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static int getArgumentStackOffset(ArgumentLayout argumentLayout, boolean nativeABI, int basicType, int register, int stackOffset) {
        return register == NO_REGISTER
                        ? argumentLayout.alignArgumentStackOffset(nativeABI, getArgumentSize(basicType), stackOffset)
                        : NO_STACK_OFFSET;
    }

    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static int advanceStackOffset(ArgumentLayout argumentLayout, boolean nativeABI, int basicType, int argumentStackOffset, int stackOffset) {
        return argumentStackOffset == NO_STACK_OFFSET
                        ? stackOffset
                        : argumentStackOffset + argumentLayout.getArgumentStackSlotSize(nativeABI, getArgumentSize(basicType));
    }

    @AlwaysInline("Performance")
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static void writeStackBufferToLeaveData(InterpreterAccessStubData accessHelper, Pointer leaveData) {
        accessHelper.setSp(leaveData, TL_LEAVE_STACK_BUFFER.getAddress());
    }

    @AlwaysInline("Performance")
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static int writeStackSizeToLeaveData(InterpreterAccessStubData accessHelper, Pointer leaveData, int stackOffset, boolean saveStackSizeInDeoptSlot) {
        int stackSize = getStackSize(stackOffset);
        VMError.guarantee(stackSize <= InterpreterAccessStubData.getStackBufferSize(), "Interpreter stack buffer capacity exceeded.");
        accessHelper.setStackSize(leaveData, stackSize, saveStackSizeInDeoptSlot);
        return stackSize;
    }

    @AlwaysInline("Performance")
    @Uninterruptible(reason = "Uses raw object pointers.", mayBeInlined = true)
    private static Object decodeReturnValue(int returnKind, long rawReturnValue, ObjectReturnKind objectKind) {
        if (returnKind == JVM_ArrayType_Boolean) {
            return (rawReturnValue & 0xff) != 0 ? Boolean.TRUE : Boolean.FALSE;
        } else if (returnKind == JVM_ArrayType_Void) {
            return null;
        } else if (returnKind == JVM_ArrayType_Object && objectKind == ObjectReturnKind.OOP) {
            return ((Pointer) Word.pointer(rawReturnValue)).toObject();
        } else {
            return decodeReturnValueInterruptibly(returnKind, rawReturnValue, objectKind);
        }
    }

    @Uninterruptible(reason = "Switch to interruptible code to decode other return values.", calleeMustBe = false)
    private static Object decodeReturnValueInterruptibly(int returnKind, long rawReturnValue, ObjectReturnKind objectKind) {
        return decodeReturnValueInterruptibly0(returnKind, rawReturnValue, objectKind);
    }

    private static Object decodeReturnValueInterruptibly0(int returnKind, long rawReturnValue, ObjectReturnKind objectKind) {
        return switch (returnKind) {
            case JVM_ArrayType_Byte -> (byte) rawReturnValue;
            case JVM_ArrayType_Short -> (short) rawReturnValue;
            case JVM_ArrayType_Char -> (char) rawReturnValue;
            case JVM_ArrayType_Int -> (int) rawReturnValue;
            case JVM_ArrayType_Long -> rawReturnValue;
            case JVM_ArrayType_Float -> Float.intBitsToFloat((int) rawReturnValue);
            case JVM_ArrayType_Double -> Double.longBitsToDouble(rawReturnValue);
            case JVM_ArrayType_Object -> {
                VMError.guarantee(objectKind == ObjectReturnKind.HANDLE);
                yield JNIMethodSupport.unboxHandle(Word.pointer(rawReturnValue));
            }
            default -> throw VMError.shouldNotReachHereAtRuntime();
        };
    }

    @Uninterruptible(reason = "References are put on the stack which the GC is unaware of.")
    private static Object leaveInterpreter0(CFunctionPointer compiledEntryPoint, Object[] args, InterpreterResolvedJavaMethod method,
                    InterpreterAccessStubData accessHelper, Pointer leaveData) {
        int gpIndex = 0;
        int fpIndex = 0;
        ArgumentLayout argumentLayout = getArgumentLayout();
        int stackOffset = argumentLayout.getInitialArgumentStackOffset(false);

        int argCount = method.getArgumentCount();
        for (int i = 0; i < argCount; i++) {
            int argKind = method.getArgumentBasicType(i);
            boolean floatingPoint = isFloatingPointArgument(argKind);
            int register = argumentLayout.getArgumentRegisterIndex(false, floatingPoint, i, gpIndex, fpIndex);
            int argumentStackOffset = getArgumentStackOffset(argumentLayout, false, argKind, register, stackOffset);
            stackOffset = advanceStackOffset(argumentLayout, false, argKind, argumentStackOffset, stackOffset);
            if (args != null) {
                Object arg = args[i];
                switch (argKind) {
                    case JVM_ArrayType_Boolean:
                        accessHelper.setGpArgumentAtOutgoing(register, argumentStackOffset, leaveData, (boolean) arg ? 1 : 0);
                        break;
                    case JVM_ArrayType_Byte:
                        accessHelper.setGpArgumentAtOutgoing(register, argumentStackOffset, leaveData, (byte) arg);
                        break;
                    case JVM_ArrayType_Short:
                        accessHelper.setGpArgumentAtOutgoing(register, argumentStackOffset, leaveData, (short) arg);
                        break;
                    case JVM_ArrayType_Char:
                        accessHelper.setGpArgumentAtOutgoing(register, argumentStackOffset, leaveData, (char) arg);
                        break;
                    case JVM_ArrayType_Int:
                        accessHelper.setGpArgumentAtOutgoing(register, argumentStackOffset, leaveData, (int) arg);
                        break;
                    case JVM_ArrayType_Long:
                        accessHelper.setGpArgumentAtOutgoing(register, argumentStackOffset, leaveData, (long) arg);
                        break;
                    case JVM_ArrayType_Object: {
                        // objectToUntrackedPointer converts `null` to 0L but, the Java ABI expects
                        // it to be the heap-base null representation
                        Pointer val = arg == null ? KnownIntrinsics.heapBase() : Word.objectToUntrackedPointer(arg);
                        accessHelper.setGpArgumentAtOutgoing(register, argumentStackOffset, leaveData, val.rawValue());
                        break;
                    }
                    case JVM_ArrayType_Float:
                        accessHelper.setFpArgumentAt(register, argumentStackOffset, leaveData, Float.floatToRawIntBits((float) arg));
                        break;
                    case JVM_ArrayType_Double:
                        accessHelper.setFpArgumentAt(register, argumentStackOffset, leaveData, Double.doubleToRawLongBits((double) arg));
                        break;

                    default:
                        throw VMError.shouldNotReachHereAtRuntime();
                }
            }
            if (floatingPoint) {
                fpIndex++;
            } else {
                gpIndex++;
            }
        }

        return invokePrepared(compiledEntryPoint, accessHelper, leaveData, stackOffset, method.getReturnBasicType());
    }

    @Uninterruptible(reason = "References are put on the stack which the GC is unaware of.")
    private static Object invokePrepared(CFunctionPointer compiledEntryPoint, InterpreterAccessStubData accessHelper, Pointer leaveData, int stackOffset, int returnKind) {
        int stackSize = writeStackSizeToLeaveData(accessHelper, leaveData, stackOffset, true);
        assert stackSize > 0 : "Stack size should include deopt slot.";
        VMError.guarantee(compiledEntryPoint.isNonNull());
        boolean returnInFpRegister = isFloatingPointArgument(returnKind);
        /*
         * leaveData should no longer be accessed by accessHelper after the stub call. This is
         * because leaveData is a pointer to the stack which may become invalid when virtual threads
         * are used.
         */
        long rawReturnValue = leaveInterpreterStub(compiledEntryPoint, leaveData, stackSize, returnInFpRegister);

        return decodeReturnValue(returnKind, rawReturnValue, ObjectReturnKind.OOP);
    }

    @DeoptStub(stubType = DeoptStub.StubType.InterpreterNativeDowncallStub)
    @NeverInline("needs ABI boundary")
    @Uninterruptible(reason = REASON_REFERENCES_ON_STACK)
    @SuppressWarnings("unused")
    public static long leaveInterpreterForNativeDowncallStub(CFunctionPointer entryPoint, Pointer leaveData, long stackSize, byte returnFlags) {
        /*
         * The backend overwrites this value and makes the stub return the raw result of invoking
         * entryPoint instead. Nevertheless, it relies on entryPoint.rawValue() being in the integer
         * return register, so this Java method must not return a different value.
         */
        return entryPoint.rawValue();
    }

    @AlwaysInline("Performance")
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static byte getNativeDowncallReturnFlags(int returnKind, boolean returnsInBuffer) {
        byte returnFlags = 0;
        if (isFloatingPointArgument(returnKind)) {
            returnFlags |= InterpreterSupport.NATIVE_DOWNCALL_RETURNS_IN_FP_REGISTER;
        }
        if (returnsInBuffer) {
            returnFlags |= InterpreterSupport.NATIVE_DOWNCALL_RETURNS_IN_BUFFER;
        }
        return returnFlags;
    }

    public static Object leaveInterpreterForJNIDowncall(InterpreterResolvedJavaMethod seedMethod, Object[] args) throws Throwable {
        VMError.guarantee(seedMethod instanceof CremaResolvedJavaMethod, "Unexpected native interpreter method");

        CremaResolvedJavaMethod target = (CremaResolvedJavaMethod) seedMethod;

        JNINativeLinkage linkage = target.getJNINativeLinkage();
        CFunctionPointer nativeEntryPoint = (CFunctionPointer) JNIMethodSupport.nativeCallAddress(linkage);

        Object receiverOrClass = target.isStatic() ? seedMethod.getDeclaringClass().getJavaClass() : args[0];
        VMError.guarantee(receiverOrClass != null);
        Object lockTarget = null;
        if (target.isSynchronized()) {
            lockTarget = receiverOrClass;
            MonitorSupport.singleton().monitorEnter(lockTarget, MonitorInflationCause.MONITOR_ENTER);
        }

        Object result;
        try {
            int handleFrame = JNIMethodSupport.nativeCallPrologue();
            try {
                InterpreterAccessStubData accessHelper = ImageSingletons.lookup(InterpreterAccessStubData.class);
                Pointer leaveData = StackValue.get(accessHelper.allocateStubDataSize());
                writeStackBufferToLeaveData(accessHelper, leaveData);
                result = leaveInterpreterForJNIDowncall(nativeEntryPoint, args, seedMethod, accessHelper, leaveData, receiverOrClass, JNIMethodSupport.environment());
            } finally {
                JNIMethodSupport.nativeCallEpilogue(handleFrame);
            }
        } finally {
            if (lockTarget != null) {
                MonitorSupport.singleton().monitorExit(lockTarget, MonitorInflationCause.VM_INTERNAL);
            }
        }
        JNIMethodSupport.rethrowPendingException();
        return result;
    }

    @Uninterruptible(reason = REASON_DEOPT_INSTALLED_CODE)
    public static Object leaveInterpreterForJNIDowncall(CFunctionPointer nativeEntryPoint, Object[] args, InterpreterResolvedJavaMethod method,
                    InterpreterAccessStubData accessHelper, Pointer leaveDataOnEntry, Object receiverOrClass, JNIEnvironment jniEnvironment) {
        Pointer leaveData = leaveDataOnEntry;
        int gpIndex = 0;
        int fpIndex = 0;
        ArgumentLayout argumentLayout = getArgumentLayout();
        int stackOffset = argumentLayout.getInitialArgumentStackOffset(true);
        int register = argumentLayout.getArgumentRegisterIndex(true, false, 0, gpIndex, fpIndex);
        int argumentStackOffset = getArgumentStackOffset(argumentLayout, true, JVM_ArrayType_Object, register, stackOffset);
        stackOffset = advanceStackOffset(argumentLayout, true, JVM_ArrayType_Object, argumentStackOffset, stackOffset);
        accessHelper.setGpArgumentAtOutgoingNative(register, argumentStackOffset, leaveData, jniEnvironment.rawValue());
        gpIndex++;
        register = argumentLayout.getArgumentRegisterIndex(true, false, 1, gpIndex, fpIndex);
        argumentStackOffset = getArgumentStackOffset(argumentLayout, true, JVM_ArrayType_Object, register, stackOffset);
        stackOffset = advanceStackOffset(argumentLayout, true, JVM_ArrayType_Object, argumentStackOffset, stackOffset);
        accessHelper.setGpArgumentAtOutgoingNative(register, argumentStackOffset, leaveData, JNIMethodSupport.boxObjectInLocalHandle(receiverOrClass).rawValue());
        gpIndex++;
        int argCount = method.getArgumentCount();
        int argsIndex = method.hasReceiver() ? 1 : 0;
        for (int i = 2; argsIndex < argCount; i++, argsIndex++) {
            Object arg = args[argsIndex];
            /* Preserve the object basic type so references are boxed into JNI handles below. */
            int argKind = method.getArgumentBasicType(argsIndex);
            boolean floatingPoint = isFloatingPointArgument(argKind);
            register = argumentLayout.getArgumentRegisterIndex(true, floatingPoint, i, gpIndex, fpIndex);
            argumentStackOffset = getArgumentStackOffset(argumentLayout, true, argKind, register, stackOffset);
            stackOffset = advanceStackOffset(argumentLayout, true, argKind, argumentStackOffset, stackOffset);
            switch (argKind) {
                case JVM_ArrayType_Boolean:
                    accessHelper.setGpArgumentAtOutgoingNative(register, argumentStackOffset, leaveData, (boolean) arg ? 1 : 0);
                    break;
                case JVM_ArrayType_Byte:
                    accessHelper.setGpArgumentAtOutgoingNative(register, argumentStackOffset, leaveData, (byte) arg);
                    break;
                case JVM_ArrayType_Short:
                    accessHelper.setGpArgumentAtOutgoingNative(register, argumentStackOffset, leaveData, (short) arg);
                    break;
                case JVM_ArrayType_Char:
                    accessHelper.setGpArgumentAtOutgoingNative(register, argumentStackOffset, leaveData, (char) arg);
                    break;
                case JVM_ArrayType_Int:
                    accessHelper.setGpArgumentAtOutgoingNative(register, argumentStackOffset, leaveData, (int) arg);
                    break;
                case JVM_ArrayType_Long:
                    accessHelper.setGpArgumentAtOutgoingNative(register, argumentStackOffset, leaveData, (long) arg);
                    break;
                case JVM_ArrayType_Object:
                    accessHelper.setGpArgumentAtOutgoingNative(register, argumentStackOffset, leaveData, JNIMethodSupport.boxObjectInLocalHandle(arg).rawValue());
                    break;
                case JVM_ArrayType_Float:
                    accessHelper.setFpArgumentAt(register, argumentStackOffset, leaveData, Float.floatToRawIntBits((float) arg));
                    break;
                case JVM_ArrayType_Double:
                    accessHelper.setFpArgumentAt(register, argumentStackOffset, leaveData, Double.doubleToRawLongBits((double) arg));
                    break;

                default:
                    throw VMError.shouldNotReachHereAtRuntime();
            }
            if (floatingPoint) {
                fpIndex++;
            } else {
                gpIndex++;
            }
        }

        int stackSize = writeStackSizeToLeaveData(accessHelper, leaveData, stackOffset, false);
        VMError.guarantee(nativeEntryPoint.isNonNull());
        int returnKind = method.getReturnBasicType();
        byte returnFlags = getNativeDowncallReturnFlags(returnKind, false);
        Pointer leaveDataArgument = leaveData;
        /*
         * leaveData should no longer be accessed by accessHelper after the stub call. This is
         * because leaveData is a pointer to the stack which may become invalid when virtual threads
         * are used.
         */
        leaveData = Word.nullPointer();
        CFunctionPrologueNode.cFunctionPrologue(StatusSupport.STATUS_IN_NATIVE);
        long rawReturnValue = leaveInterpreterForNativeDowncallStub(nativeEntryPoint, leaveDataArgument, stackSize, returnFlags);
        CFunctionEpilogueNode.cFunctionEpilogue(StatusSupport.STATUS_IN_NATIVE);

        return decodeReturnValue(returnKind, rawReturnValue, ObjectReturnKind.HANDLE);
    }

    @Uninterruptible(reason = SWITCH_TO_UNINTERRUPTIBLE)
    public static Object leaveInterpreterForForeignDowncall(ForeignDowncallPlan plan, Object[] arguments, int captureMask, int returnKind) {
        PreparedSignature signature = plan.signature();
        VMError.guarantee(signature.getArgumentTypes().length == arguments.length - 1,
                        "The trailing NativeEntryPoint argument is not represented in the prepared signature");
        InterpreterAccessStubData accessHelper = ImageSingletons.lookup(InterpreterAccessStubData.class);
        Pointer leaveData = StackValue.get(accessHelper.allocateStubDataSize());
        writeStackBufferToLeaveData(accessHelper, leaveData);
        return leaveInterpreterForForeignDowncall0(plan, arguments, captureMask, signature, returnKind, accessHelper, leaveData);
    }

    /**
     * Runtime counterpart of {@code DowncallStub.createCFunctionCallWithCapture}. Heap references
     * become raw pointers only after entering this uninterruptible method. The prepared signature
     * maps original method-handle arguments to their ABI locations.
     */
    @Uninterruptible(reason = REASON_REFERENCES_ON_STACK)
    private static Object leaveInterpreterForForeignDowncall0(ForeignDowncallPlan plan,
                    Object[] args, int captureMask, PreparedSignature signature, int returnKind,
                    InterpreterAccessStubData accessHelper, Pointer leaveDataOnEntry) {

        Pointer leaveData = leaveDataOnEntry;
        CFunctionPointer nativeEntryPoint = Word.nullPointer();
        Pointer returnBuffer = Word.nullPointer();
        boolean capturesCallState = false;
        long captureAddress = 0;
        int[] argumentTypes = signature.getArgumentTypes();
        for (int i = 0; i < argumentTypes.length; i++) {
            int argumentType = argumentTypes[i];
            if (PreparedSignature.isStubLocation(argumentType)) {
                int stubLocation = PreparedSignature.getStubLocation(argumentType);
                ArgumentAdaptation adaptation = PreparedSignature.getArgumentAdaptation(argumentType);
                if (stubLocation == PreparedSignature.STUB_LOCATION_TARGET_ADDRESS) {
                    VMError.guarantee(adaptation == ArgumentAdaptation.NONE && nativeEntryPoint.isNull());
                    nativeEntryPoint = Word.pointer((long) args[i]);
                } else if (stubLocation == PreparedSignature.STUB_LOCATION_RETURN_BUFFER) {
                    VMError.guarantee(adaptation == ArgumentAdaptation.NONE && returnBuffer.isNull());
                    returnBuffer = Word.pointer((long) args[i]);
                } else if (stubLocation == PreparedSignature.STUB_LOCATION_CAPTURED_STATE_BUFFER) {
                    VMError.guarantee(!capturesCallState);
                    capturesCallState = true;
                    if (adaptation == ArgumentAdaptation.HEAP_ADDRESS) {
                        captureAddress = Word.objectToUntrackedPointer(args[i]).rawValue() + (long) args[i + 1];
                    } else {
                        VMError.guarantee(adaptation == ArgumentAdaptation.NONE);
                        captureAddress = (long) args[i];
                    }
                } else {
                    throw VMError.shouldNotReachHereAtRuntime();
                }
            } else if (PreparedSignature.getKind(argumentType) != JavaKind.Void) {
                writeForeignDowncallArgumentToLeaveData(args, i, argumentType, accessHelper, leaveData);
            }
        }

        VMError.guarantee(nativeEntryPoint.isNonNull());
        boolean needsReturnBuffer = plan.needsReturnBuffer();
        VMError.guarantee(needsReturnBuffer == returnBuffer.isNonNull());
        byte returnFlags = getNativeDowncallReturnFlags(returnKind, needsReturnBuffer);
        int stackSize = writeStackSizeToLeaveData(accessHelper, leaveData, signature.getStackSize(), false);

        Pointer currentSp = KnownIntrinsics.readStackPointer();
        VMError.guarantee(leaveData.aboveOrEqual(currentSp));
        int leaveDataOffset = NumUtil.safeToInt(leaveData.subtract(currentSp).rawValue());
        Pointer leaveDataArgument = leaveData;
        /*
         * leaveData should no longer be accessed by accessHelper after the stub call. This is
         * because leaveData is a pointer to the stack which may become invalid when virtual threads
         * are used.
         */
        leaveData = Word.nullPointer();

        long rawReturnValue;
        if (plan.skipsTransition()) {
            rawReturnValue = leaveInterpreterForForeignDowncallWithoutTransition(nativeEntryPoint, leaveDataArgument, stackSize, returnFlags, capturesCallState, captureMask, captureAddress);
        } else {
            rawReturnValue = leaveInterpreterForForeignDowncallWithTransition(nativeEntryPoint, leaveDataArgument, stackSize, returnFlags, capturesCallState, captureMask, captureAddress);
        }

        leaveData = KnownIntrinsics.readStackPointer().add(leaveDataOffset);
        if (needsReturnBuffer) {
            copyForeignDowncallReturnValuesToReturnBuffer(plan.preparedReturns(), returnBuffer, accessHelper, leaveData);
            return null;
        }

        return decodeReturnValue(returnKind, rawReturnValue, ObjectReturnKind.NONE);
    }

    @AlwaysInline("Performance")
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static void writeForeignDowncallArgumentToLeaveData(Object[] args, int argumentIndex, int argumentType,
                    InterpreterAccessStubData accessHelper, Pointer leaveData) {
        JavaKind kind = PreparedSignature.getKind(argumentType);
        Object arg = args[argumentIndex];
        ArgumentAdaptation adaptation = PreparedSignature.getArgumentAdaptation(argumentType);
        int register = PreparedSignature.getRegister(argumentType);
        int stackOffset = PreparedSignature.getStackOffset(argumentType);
        switch (kind) {
            case Boolean -> {
                VMError.guarantee(adaptation == ArgumentAdaptation.NONE);
                accessHelper.setGpArgumentAtOutgoingNative(register, stackOffset, leaveData, (boolean) arg ? 1 : 0);
            }
            case Byte -> {
                VMError.guarantee(adaptation == ArgumentAdaptation.NONE);
                accessHelper.setGpArgumentAtOutgoingNative(register, stackOffset, leaveData, (byte) arg);
            }
            case Short -> {
                VMError.guarantee(adaptation == ArgumentAdaptation.NONE);
                accessHelper.setGpArgumentAtOutgoingNative(register, stackOffset, leaveData, (short) arg);
            }
            case Char -> {
                VMError.guarantee(adaptation == ArgumentAdaptation.NONE);
                accessHelper.setGpArgumentAtOutgoingNative(register, stackOffset, leaveData, (char) arg);
            }
            case Int -> {
                VMError.guarantee(adaptation == ArgumentAdaptation.NONE);
                accessHelper.setGpArgumentAtOutgoingNative(register, stackOffset, leaveData, (int) arg);
            }
            case Long -> {
                long value = switch (adaptation) {
                    case NONE -> (long) arg;
                    case FLOAT_TO_LONG -> Float.floatToRawIntBits((float) arg) & 0xffff_ffffL;
                    case DOUBLE_TO_LONG -> Double.doubleToRawLongBits((double) arg);
                    case HEAP_ADDRESS -> Word.objectToUntrackedPointer(arg).rawValue() + (long) args[argumentIndex + 1];
                    default -> throw VMError.shouldNotReachHereAtRuntime();
                };
                accessHelper.setGpArgumentAtOutgoingNative(register, stackOffset, leaveData, value);
            }
            case Float -> {
                VMError.guarantee(adaptation == ArgumentAdaptation.NONE);
                accessHelper.setFpArgumentAt(register, stackOffset, leaveData, Float.floatToRawIntBits((float) arg));
            }
            case Double -> {
                VMError.guarantee(adaptation == ArgumentAdaptation.NONE);
                accessHelper.setFpArgumentAt(register, stackOffset, leaveData, Double.doubleToRawLongBits((double) arg));
            }
            default -> throw VMError.shouldNotReachHereAtRuntime();
        }
    }

    /**
     * This is the interpreter equivalent of the stores emitted after CFunctionCall in
     * {@code DowncallStub.createCFunctionCall}. The leave stub has saved the ABI return
     * registers in the leaveData.
     */
    @AlwaysInline("Performance")
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static void copyForeignDowncallReturnValuesToReturnBuffer(int[] preparedReturns, Pointer buffer,
                    InterpreterAccessStubData accessHelper, Pointer leaveData) {
        VMError.guarantee(buffer.isNonNull());
        int offset = 0;
        for (int preparedReturn : preparedReturns) {
            VMError.guarantee(PreparedSignature.isRegister(preparedReturn));
            JavaKind kind = PreparedSignature.getKind(preparedReturn);
            int registerIndex = PreparedSignature.getRegister(preparedReturn);
            switch (kind) {
                case Long -> {
                    VMError.guarantee(!PreparedSignature.isWideFpReturn(preparedReturn));
                    buffer.writeLong(offset, accessHelper.getGpResultAt(leaveData, registerIndex));
                    offset += Long.BYTES;
                }
                case Double -> {
                    buffer.writeLong(offset, accessHelper.getFpResultLaneAt(leaveData, registerIndex, 0));
                    if (PreparedSignature.isWideFpReturn(preparedReturn)) {
                        buffer.writeLong(offset + Long.BYTES, accessHelper.getFpResultLaneAt(leaveData, registerIndex, 1));
                        offset += 2 * Long.BYTES;
                    } else {
                        offset += Long.BYTES;
                    }
                }
                default -> throw VMError.shouldNotReachHereAtRuntime();
            }
        }
    }

    @NeverInline("Can have only a single invoke between CFunctionPrologueNode and CFunctionEpilogueNode.")
    @Uninterruptible(reason = REASON_REFERENCES_ON_STACK)
    private static long leaveInterpreterForForeignDowncallWithoutTransition(CFunctionPointer nativeEntryPoint, Pointer leaveData, int stackSize, byte returnFlags, boolean capturesCallState,
                    int captureMask, long captureAddress) {
        long result = leaveInterpreterForNativeDowncallStub(nativeEntryPoint, leaveData, stackSize, returnFlags);
        if (capturesCallState) {
            ForeignSupport.singleton().captureCallStateFromInterpreter(captureMask, Word.pointer(captureAddress));
        }
        return result;
    }

    @AlwaysInline("Performance")
    @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
    private static long leaveInterpreterForForeignDowncallWithTransition(CFunctionPointer nativeEntryPoint, Pointer leaveData, int stackSize, byte returnFlags, boolean capturesCallState,
                    int captureMask, long captureAddress) {
        CFunctionPrologueNode.cFunctionPrologue(StatusSupport.STATUS_IN_NATIVE);
        long result = leaveInterpreterForForeignDowncallWithoutTransition(nativeEntryPoint, leaveData, stackSize, returnFlags, capturesCallState, captureMask, captureAddress);
        CFunctionEpilogueNode.cFunctionEpilogue(StatusSupport.STATUS_IN_NATIVE);
        return result;
    }

    public static class TestingBackdoor {
        private static boolean stressEnterStub = false;

        public static void enableStressEnterStub() {
            VMError.guarantee(InterpreterOptions.InterpreterBackdoor.getValue());
            stressEnterStub = true;
        }

        public static void disableStressEnterStub() {
            VMError.guarantee(InterpreterOptions.InterpreterBackdoor.getValue());
            stressEnterStub = false;
        }

        public static void stressEnterStub() {
            if (InterpreterOptions.InterpreterBackdoor.getValue() && stressEnterStub) {
                Heap.getHeap().getGC().collect(GCCause.WhiteBoxTestFullGC);
            }
        }

        private static boolean checkFastPath = false;

        public static void enableFastPathCheck() {
            VMError.guarantee(InterpreterOptions.InterpreterBackdoor.getValue());
            checkFastPath = true;
        }

        public static void disableFastPathCheck() {
            VMError.guarantee(InterpreterOptions.InterpreterBackdoor.getValue());
            checkFastPath = false;
        }

        @Uninterruptible(reason = CALLED_FROM_UNINTERRUPTIBLE_CODE, mayBeInlined = true)
        public static void handleFastPathWasNotTaken() {
            if (InterpreterOptions.InterpreterBackdoor.getValue() && checkFastPath) {
                VMError.shouldNotReachHere("JIT method is available, but the fast path was not taken.");
            }
        }
    }

    /**
     * Try to query {@link InstalledCode} for the given {@link InterpreterResolvedJavaMethod}. In
     * order to guarantee that no safepoint happens during this operation and the execution of the
     * first instruction inside {@code installedCode} this method is marked as
     * {@code Uninterruptible}. Callers must ensure no safepoint happens between the return and the
     * call to the installed code.
     */
    @Uninterruptible(reason = REASON_DEOPT_INSTALLED_CODE, callerMustBe = true)
    private static CFunctionPointer getInstalledCodeEntryPoint(InterpreterResolvedJavaMethod interpreterMethod) {
        if (!SubstrateOptions.useRistretto()) {
            return Word.nullPointer();
        }
        return RistrettoInterpreterSupport.singleton().getInstalledCodeEntryPoint(interpreterMethod);
    }

    @Uninterruptible(reason = REASON_DEOPT_INSTALLED_CODE)
    public static Object call(InterpreterResolvedJavaMethod interpreterMethod, Object[] args, boolean callerIsCompiled) {
        CFunctionPointer entryPoint = getOrCompileEntryPoint(interpreterMethod, callerIsCompiled);
        if (entryPoint.isNonNull()) {
            return leaveInterpreter(entryPoint, interpreterMethod, args);
        }
        return callInterpreterInterruptibly(interpreterMethod, args);
    }

    @Uninterruptible(reason = REASON_DEOPT_INSTALLED_CODE, callerMustBe = true)
    @AlwaysInline("Keep installed-code lookup and the branch in the same uninterruptible caller")
    private static CFunctionPointer getOrCompileEntryPoint(InterpreterResolvedJavaMethod interpreterMethod, boolean callerIsCompiled) {
        /*
         * Determine if a JIT compiled version is available and if so execute this one instead.
         */
        CFunctionPointer entryPoint = getInstalledCodeEntryPoint(interpreterMethod);
        if (entryPoint.isNonNull()) {
            if (callerIsCompiled) {
                TestingBackdoor.handleFastPathWasNotTaken();
            }
            return entryPoint;
        }

        if (SubstrateOptions.useRistretto() && RistrettoInterpreterSupport.singleton().isJITXCompEnabled()) {
            /*
             * In Xcomp mode, the first interpreter entry waits for compilation of the method. The
             * interruptible compile helper returns only a success signal; re-read the installed
             * entry point in this uninterruptible context before transferring to compiled code.
             */
            SubstrateInstalledCodeImpl installedCode = compileImmediatelyForXCompInterruptibly(interpreterMethod);
            if (installedCode != null) {
                CFunctionPointer xcompEntryPoint = getInstalledCodeEntryPoint(interpreterMethod);
                if (xcompEntryPoint.isNonNull()) {
                    return xcompEntryPoint;
                }
            }
        }

        return Word.nullPointer();
    }

    @Uninterruptible(reason = "Ristretto compilation is interruptible.", calleeMustBe = false)
    private static SubstrateInstalledCodeImpl compileImmediatelyForXCompInterruptibly(InterpreterResolvedJavaMethod interpreterMethod) {
        return (SubstrateInstalledCodeImpl) RistrettoInterpreterSupport.singleton().compileImmediatelyForXComp(interpreterMethod);
    }

    @Uninterruptible(reason = "No JIT compiled code found, so it is safe to switch to interruptible code.", calleeMustBe = false)
    private static Object callInterpreterInterruptibly(InterpreterResolvedJavaMethod interpreterMethod, Object[] args) {
        return Interpreter.execute(interpreterMethod, args);
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> RuntimeException uncheckedThrow(Throwable t) throws T {
        throw (T) t;
    }
}

@SingletonTraits(access = AllAccess.class, layeredCallbacks = NoLayeredCallbacks.class, other = DisallowLayered.class)
@InternalVMMethod
final class InterpreterForeignFunctionsSupportImpl implements InterpreterForeignFunctionsSupport {
    @UnknownPrimitiveField(availability = com.oracle.svm.shared.BuildPhaseProvider.ReadyForCompilation.class) //
    private CFunctionPointer upcallStubPointer;

    @Override
    public Object linkToNative(ForeignDowncallPlan plan, Object[] arguments, int captureMask) {
        int returnKind = plan.signature().getReturnKind().getBasicType();
        return InterpreterStubSection.leaveInterpreterForForeignDowncall(plan, arguments, captureMask, returnKind);
    }

    @Override
    public CFunctionPointer getUpcallStubPointer() {
        return upcallStubPointer;
    }

    @Override
    public void setUpcallStubPointer(CFunctionPointer pointer) {
        upcallStubPointer = pointer;
    }
}
