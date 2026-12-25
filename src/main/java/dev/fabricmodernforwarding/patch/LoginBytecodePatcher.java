package dev.fabricmodernforwarding.patch;

import dev.fabricmodernforwarding.util.ModLogger;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Version-agnostic ASM bytecode patcher applied during Mixin {@code postApply}.
 * Lives outside the Mixin package so SpongePowered Mixin permits direct class loading.
 */
public final class LoginBytecodePatcher {
    private static final String RUNTIME_INTERNAL_NAME = "dev/fabricmodernforwarding/ForwardingRuntime";

    private static final Set<String> HELLO_METHOD_NAMES = new HashSet<String>(Arrays.asList(
            "method_12641",
            "handleHello",
            "onHello"
    ));

    private static final Set<String> QUERY_RESPONSE_METHOD_NAMES = new HashSet<String>(Arrays.asList(
            "method_12640",
            "handleCustomQueryPacket",
            "onQueryResponse"
    ));

    private static final Set<String> READ_PAYLOAD_METHOD_NAMES = new HashSet<String>(Arrays.asList(
            "method_52290",
            "readPayload"
    ));

    private LoginBytecodePatcher() {
    }

    /**
     * Patches {@code ServerLoginPacketListenerImpl} / {@code ServerLoginNetworkHandler} to delegate
     * {@code handleHello} and {@code handleCustomQueryPacket} to {@code ForwardingRuntime}.
     *
     * @return number of methods patched (expected 2)
     */
    public static int patchLoginHandler(ClassNode classNode) {
        int patched = 0;
        for (MethodNode method : classNode.methods) {
            if ((method.access & Opcodes.ACC_STATIC) != 0) {
                continue;
            }
            if (!isSingleObjectVoidMethod(method.desc)) {
                continue;
            }

            if (HELLO_METHOD_NAMES.contains(method.name)) {
                injectBooleanCancelHook(method, "onHello");
                patched++;
                ModLogger.debug("Patched login hello handler: " + classNode.name + "." + method.name + method.desc);
            } else if (QUERY_RESPONSE_METHOD_NAMES.contains(method.name)) {
                injectBooleanCancelHook(method, "onQueryResponse");
                patched++;
                ModLogger.debug("Patched login query response handler: " + classNode.name + "." + method.name + method.desc);
            }
        }
        return patched;
    }

    /**
     * Patches {@code ServerboundCustomQueryAnswerPacket.readPayload(int, FriendlyByteBuf)} on
     * Minecraft 1.20.2 through 26.4+ so Velocity forwarding responses are preserved instead of
     * discarded by vanilla's {@code DiscardedQueryAnswerPayload}.
     *
     * <p>On Minecraft 1.14.4 through 1.20.1, {@code readPayload} does not exist and this method
     * cleanly returns {@code false} without modifying the class.</p>
     *
     * @return {@code true} if {@code readPayload} was found and patched; {@code false} otherwise
     */
    public static boolean patchQueryResponsePacket(ClassNode classNode) {
        for (MethodNode method : classNode.methods) {
            if ((method.access & Opcodes.ACC_STATIC) == 0) {
                continue;
            }
            if (!READ_PAYLOAD_METHOD_NAMES.contains(method.name)) {
                continue;
            }
            Type[] argTypes = Type.getArgumentTypes(method.desc);
            Type returnType = Type.getReturnType(method.desc);
            if (argTypes.length == 2
                    && argTypes[0] == Type.INT_TYPE
                    && argTypes[1].getSort() == Type.OBJECT
                    && returnType.getSort() == Type.OBJECT) {
                injectReadPayloadHook(method, returnType);
                ModLogger.debug("Patched query response readPayload: " + classNode.name + "." + method.name + method.desc);
                return true;
            }
        }
        ModLogger.debug("No static readPayload method on " + classNode.name + " (legacy MC <= 1.20.1 detected).");
        return false;
    }

    private static boolean isSingleObjectVoidMethod(String desc) {
        Type[] args = Type.getArgumentTypes(desc);
        Type ret = Type.getReturnType(desc);
        return args.length == 1 && args[0].getSort() == Type.OBJECT && ret == Type.VOID_TYPE;
    }

    private static void injectBooleanCancelHook(MethodNode method, String runtimeMethodName) {
        LabelNode continueLabel = new LabelNode();
        InsnList insns = new InsnList();
        insns.add(new VarInsnNode(Opcodes.ALOAD, 0));
        insns.add(new VarInsnNode(Opcodes.ALOAD, 1));
        insns.add(new MethodInsnNode(
                Opcodes.INVOKESTATIC,
                RUNTIME_INTERNAL_NAME,
                runtimeMethodName,
                "(Ljava/lang/Object;Ljava/lang/Object;)Z",
                false
        ));
        insns.add(new JumpInsnNode(Opcodes.IFEQ, continueLabel));
        insns.add(new InsnNode(Opcodes.RETURN));
        insns.add(continueLabel);

        method.instructions.insert(insns);
        method.maxStack = Math.max(method.maxStack, 2);
    }

    private static void injectReadPayloadHook(MethodNode method, Type returnType) {
        LabelNode continueLabel = new LabelNode();
        InsnList insns = new InsnList();
        insns.add(new VarInsnNode(Opcodes.ILOAD, 0));
        insns.add(new VarInsnNode(Opcodes.ALOAD, 1));
        insns.add(new LdcInsnNode(returnType));
        insns.add(new MethodInsnNode(
                Opcodes.INVOKESTATIC,
                RUNTIME_INTERNAL_NAME,
                "tryReadVelocityPayload",
                "(ILjava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;",
                false
        ));
        insns.add(new InsnNode(Opcodes.DUP));
        insns.add(new JumpInsnNode(Opcodes.IFNULL, continueLabel));
        insns.add(new TypeInsnNode(Opcodes.CHECKCAST, returnType.getInternalName()));
        insns.add(new InsnNode(Opcodes.ARETURN));
        insns.add(continueLabel);
        insns.add(new InsnNode(Opcodes.POP));

        method.instructions.insert(insns);
        method.maxStack = Math.max(method.maxStack, 3);
    }
}
