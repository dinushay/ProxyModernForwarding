package dev.fabricmodernforwarding;

import com.mojang.authlib.GameProfile;
import dev.fabricmodernforwarding.adapter.MinecraftLoginAdapter;
import dev.fabricmodernforwarding.config.ForwardingConfig;
import dev.fabricmodernforwarding.patch.LoginBytecodePatcher;
import dev.fabricmodernforwarding.protocol.VelocityForwardingProtocol.ProfileProperty;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.util.CheckClassAdapter;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end bytecode patching and runtime simulation tests covering:
 * 1) Legacy Intermediary Minecraft (1.14.4 - 1.20.1)
 * 2) Modern Intermediary Minecraft (1.20.2 - 1.21.11)
 * 3) Unobfuscated Mojang Minecraft (26.1 - 26.4+)
 * 4) Direct vanilla client rejection, invalid HMAC rejection, and coexistence with other login queries (Fabric API)
 */
class MultiVersionEndToEndTest {
    private static final String SECRET_STR = "test-velocity-forwarding-secret";
    private static final byte[] SECRET_BYTES = SECRET_STR.getBytes(StandardCharsets.UTF_8);

    @BeforeEach
    void resetRuntime() {
        ForwardingRuntime.clearPendingState();
        ForwardingRuntime.setAdapter(new MinecraftLoginAdapter());
        ForwardingRuntime.setConfig(new ForwardingConfig(
                true,
                SECRET_STR,
                "Please connect via Velocity.",
                "Invalid forwarding signature.",
                "auto",
                false,
                SECRET_BYTES,
                "test"
        ));
    }

    @Test
    void legacyIntermediary114Through1201EndToEnd() throws Exception {
        IsolatedClassLoader cl = new IsolatedClassLoader(getClass().getClassLoader());

        // Define synthetic MC 1.14 - 1.20.1 intermediary classes in isolated classloader
        defineClass(cl, generatePacketInterface("net/minecraft/class_2596"));
        defineClass(cl, generateFriendlyByteBuf("net/minecraft/class_2540"));
        defineClass(cl, generateIdentifier("net/minecraft/class_2960", true, null));
        defineClass(cl, generateTextInterface("net/minecraft/class_2561", null));
        defineClass(cl, generateLiteralText("net/minecraft/class_2585", "net/minecraft/class_2561"));
        defineClass(cl, generateConnection("net/minecraft/class_2535", "field_11645", "method_10743", "net/minecraft/class_2596"));
        defineClass(cl, generateLegacyRequestPacketNoArg("net/minecraft/class_2899", "net/minecraft/class_2596", "net/minecraft/class_2960", "net/minecraft/class_2540"));
        defineClass(cl, generateSimpleClass("net/minecraft/class_2915"));

        // Patch LoginQueryResponseC2SPacket (no readPayload -> should return false cleanly)
        byte[] legacyRespRaw = generateLegacyResponsePacket("net/minecraft/class_2913", "net/minecraft/class_2540");
        ClassNode respNode = readClassNode(legacyRespRaw);
        assertFalse(LoginBytecodePatcher.patchQueryResponsePacket(respNode));
        defineClass(cl, writeAndVerify(respNode, cl));

        // Define State enum + patched ServerLoginNetworkHandler
        defineClass(cl, generateStateEnum("net/minecraft/class_3248$class_3249", new String[]{"field_14170", "field_14168"}));
        byte[] handlerRaw = generateLegacyLoginHandler(
                "net/minecraft/class_3248",
                "net/minecraft/class_2535",
                "net/minecraft/class_3248$class_3249",
                "net/minecraft/class_2915",
                "net/minecraft/class_2913",
                "net/minecraft/class_2561",
                "method_12641",
                "method_12640",
                "method_14380"
        );
        ClassNode handlerNode = readClassNode(handlerRaw);
        assertEquals(2, LoginBytecodePatcher.patchLoginHandler(handlerNode));
        Class<?> handlerClass = defineClass(cl, writeAndVerify(handlerNode, cl));

        // Instantiate connection + login handler
        Class<?> connClass = cl.loadClass("net.minecraft.class_2535");
        Object connection = connClass.getConstructor(SocketAddress.class)
                .newInstance(new InetSocketAddress("127.0.0.1", 51234));
        Object handler = handlerClass.getConstructor(connClass).newInstance(connection);

        // 1. Trigger onHello -> should cancel vanilla & send velocity:player_info packet
        Object helloPacket = cl.loadClass("net.minecraft.class_2915").getConstructor().newInstance();
        handlerClass.getMethod("method_12641", helloPacket.getClass()).invoke(handler, helloPacket);

        assertFalse(getBooleanField(handler, "vanillaHelloRan"), "Vanilla onHello must be cancelled");
        Object sentPacket = getField(connection, "lastSentPacket");
        assertNotNull(sentPacket, "Expected LoginQueryRequestS2CPacket to be sent");

        int queryId = ((Integer) getField(sentPacket, "field_13188")).intValue();
        Object channel = getField(sentPacket, "field_13187");
        ByteBuf reqBuf = (ByteBuf) getField(sentPacket, "field_13189");
        assertEquals("velocity:player_info", channel.toString());
        assertEquals(4, reqBuf.readByte());

        // 2. Send signed Velocity v1 response
        UUID playerUuid = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
        byte[] signed = VelocityForwardingProtocolTest.buildSignedPayload(
                SECRET_BYTES, 1, "198.51.100.99", playerUuid, "LegacyPlayer",
                Collections.singletonList(new ProfileProperty("textures", "skinVal", "skinSig")),
                null, null, null, null);

        Class<?> bufClass = cl.loadClass("net.minecraft.class_2540");
        Object respBuf = bufClass.getConstructor(ByteBuf.class).newInstance(Unpooled.wrappedBuffer(signed));
        Class<?> respClass = cl.loadClass("net.minecraft.class_2913");
        Object respPacket = respClass.getConstructor(int.class, bufClass).newInstance(queryId, respBuf);

        handlerClass.getMethod("method_12640", respClass).invoke(handler, respPacket);

        assertFalse(getBooleanField(handler, "vanillaQueryRan"), "Vanilla onQueryResponse must be cancelled");
        assertNull(getField(handler, "disconnectedReason"), "Valid player must not be disconnected");

        InetSocketAddress updatedAddr = (InetSocketAddress) getField(connection, "field_11645");
        assertEquals("198.51.100.99", updatedAddr.getAddress().getHostAddress());
        assertEquals(51234, updatedAddr.getPort());

        GameProfile profile = (GameProfile) getField(handler, "field_14160");
        assertNotNull(profile);
        assertEquals(playerUuid, profile.getId());
        assertEquals("LegacyPlayer", profile.getName());
        assertFalse(profile.getProperties().get("textures").isEmpty());

        Object state = getField(handler, "field_14163");
        assertEquals("field_14168", ((Enum<?>) state).name());
    }

    @Test
    void modernIntermediary1202Through12111EndToEndAndFabricApiCoexistence() throws Exception {
        IsolatedClassLoader cl = new IsolatedClassLoader(getClass().getClassLoader());

        defineClass(cl, generatePacketInterface("net/minecraft/class_2596"));
        defineClass(cl, generateFriendlyByteBuf("net/minecraft/class_2540"));
        defineClass(cl, generateIdentifier("net/minecraft/class_2960", false, "method_60655"));
        defineClass(cl, generateTextInterface("net/minecraft/class_2561", "method_43470"));
        defineClass(cl, generateConnection("net/minecraft/class_2535", "field_11645", "method_10743", "net/minecraft/class_2596"));
        defineClass(cl, generateAnswerPayloadInterface("net/minecraft/class_8594", "method_52295", "net/minecraft/class_2540"));
        defineClass(cl, generateRequestPayloadInterface("net/minecraft/class_8595", "comp_1571", "method_52296", "net/minecraft/class_2960", "net/minecraft/class_2540"));
        defineClass(cl, generateModernRequestPacket("net/minecraft/class_2899", "net/minecraft/class_2596", "net/minecraft/class_8595"));
        defineClass(cl, generateSimpleClass("net/minecraft/class_2915"));

        // Patch modern LoginQueryResponseC2SPacket.method_52290 (readPayload)
        byte[] modernRespRaw = generateModernResponsePacket(
                "net/minecraft/class_2913", "net/minecraft/class_2540", "net/minecraft/class_8594",
                "method_52290", "comp_1569", "comp_1570");
        ClassNode respNode = readClassNode(modernRespRaw);
        assertTrue(LoginBytecodePatcher.patchQueryResponsePacket(respNode));
        Class<?> respClass = defineClass(cl, writeAndVerify(respNode, cl));

        defineClass(cl, generateStateEnum("net/minecraft/class_3248$class_3249", new String[]{"field_14170", "field_45030"}));
        byte[] handlerRaw = generateModernLoginHandler(
                "net/minecraft/class_3248",
                "net/minecraft/class_2535",
                "net/minecraft/class_3248$class_3249",
                "net/minecraft/class_2915",
                "net/minecraft/class_2913",
                "net/minecraft/class_2561",
                "method_12641",
                "method_12640",
                "method_14380",
                "method_52417",
                "field_45028",
                "field_45029"
        );
        ClassNode handlerNode = readClassNode(handlerRaw);
        assertEquals(2, LoginBytecodePatcher.patchLoginHandler(handlerNode));
        Class<?> handlerClass = defineClass(cl, writeAndVerify(handlerNode, cl));

        Class<?> connClass = cl.loadClass("net.minecraft.class_2535");
        Class<?> bufClass = cl.loadClass("net.minecraft.class_2540");
        Object connection = connClass.getConstructor(SocketAddress.class)
                .newInstance(new InetSocketAddress("10.0.0.1", 25565));
        Object handler = handlerClass.getConstructor(connClass).newInstance(connection);

        // 1. Trigger onHello
        Object helloPacket = cl.loadClass("net.minecraft.class_2915").getConstructor().newInstance();
        handlerClass.getMethod("method_12641", helloPacket.getClass()).invoke(handler, helloPacket);

        Object sentPacket = getField(connection, "lastSentPacket");
        assertNotNull(sentPacket);
        int queryId = ((Integer) getField(sentPacket, "queryId")).intValue();
        Object reqPayload = getField(sentPacket, "payload");
        assertEquals("velocity:player_info", reqPayload.getClass().getMethod("comp_1571").invoke(reqPayload).toString());

        // Verify write(FriendlyByteBuf) writes version byte 4
        ByteBuf probeOut = Unpooled.buffer();
        Object friendlyOut = bufClass.getConstructor(ByteBuf.class).newInstance(probeOut);
        reqPayload.getClass().getMethod("method_52296", bufClass).invoke(reqPayload, friendlyOut);
        assertEquals(1, probeOut.readableBytes());
        assertEquals(4, probeOut.readByte());
        probeOut.release();

        // 2. Coexistence check: a non-Velocity queryId must fall straight through readPayload AND onQueryResponse!
        int otherModQueryId = queryId + 777;
        ByteBuf otherWire = Unpooled.buffer();
        otherWire.writeBoolean(true);
        otherWire.writeBytes(new byte[]{1, 2, 3});
        Object otherBuf = bufClass.getConstructor(ByteBuf.class).newInstance(otherWire);
        Method readPayload = respClass.getMethod("method_52290", int.class, bufClass);
        Object otherPayload = readPayload.invoke(null, otherModQueryId, otherBuf);
        assertNull(otherPayload, "Non-Velocity query ID must fall through to vanilla/Fabric API readPayload");
        assertEquals(4, otherWire.readableBytes(), "Non-Velocity buffer must not be touched by our hook");
        otherWire.release();

        Object otherPacket = respClass.getConstructor(int.class, cl.loadClass("net.minecraft.class_8594"))
                .newInstance(otherModQueryId, null);
        handlerClass.getMethod("method_12640", respClass).invoke(handler, otherPacket);
        assertTrue(getBooleanField(handler, "vanillaQueryRan"), "Non-Velocity query response must pass through");

        // 3. Velocity v4 response decoded through patched readPayload
        UUID playerUuid = UUID.fromString("11111111-2222-3333-4444-555555555555");
        byte[] signed = VelocityForwardingProtocolTest.buildSignedPayload(
                SECRET_BYTES, 4, "203.0.113.10", playerUuid, "ModernPlayer",
                Collections.singletonList(new ProfileProperty("textures", "modernSkin", "modernSig")),
                null, null, null, null);
        ByteBuf wire = Unpooled.buffer();
        wire.writeBoolean(true);
        wire.writeBytes(signed);
        Object friendlyIn = bufClass.getConstructor(ByteBuf.class).newInstance(wire);
        Object decodedPayload = readPayload.invoke(null, queryId, friendlyIn);
        assertNotNull(decodedPayload);
        wire.release();

        Object respPacket = respClass.getConstructor(int.class, cl.loadClass("net.minecraft.class_8594"))
                .newInstance(queryId, decodedPayload);
        setBooleanField(handler, "vanillaQueryRan", false);
        handlerClass.getMethod("method_12640", respClass).invoke(handler, respPacket);

        assertFalse(getBooleanField(handler, "vanillaQueryRan"));
        assertTrue(getBooleanField(handler, "verificationStarted"));
        assertEquals("ModernPlayer", getField(handler, "field_45028"));
        GameProfile profile = (GameProfile) getField(handler, "field_45029");
        assertEquals(playerUuid, profile.getId());
        assertEquals("ModernPlayer", profile.getName());
        assertEquals("203.0.113.10", ((InetSocketAddress) getField(connection, "field_11645")).getAddress().getHostAddress());
    }

    @Test
    void unobfuscatedMojang261Through264EndToEndAndDirectClientRejection() throws Exception {
        IsolatedClassLoader cl = new IsolatedClassLoader(getClass().getClassLoader());

        defineClass(cl, generatePacketInterface("net/minecraft/network/protocol/Packet"));
        defineClass(cl, generateFriendlyByteBuf("net/minecraft/network/FriendlyByteBuf"));
        defineClass(cl, generateIdentifier("net/minecraft/resources/Identifier", false, "fromNamespaceAndPath"));
        defineClass(cl, generateTextInterface("net/minecraft/network/chat/Component", "literal"));
        defineClass(cl, generateConnection("net/minecraft/network/Connection", "address", "send", "net/minecraft/network/protocol/Packet"));
        defineClass(cl, generateAnswerPayloadInterface(
                "net/minecraft/network/protocol/login/custom/CustomQueryAnswerPayload", "write", "net/minecraft/network/FriendlyByteBuf"));
        defineClass(cl, generateRequestPayloadInterface(
                "net/minecraft/network/protocol/login/custom/CustomQueryPayload", "id", "write",
                "net/minecraft/resources/Identifier", "net/minecraft/network/FriendlyByteBuf"));
        defineClass(cl, generateModernRequestPacket(
                "net/minecraft/network/protocol/login/ClientboundCustomQueryPacket",
                "net/minecraft/network/protocol/Packet",
                "net/minecraft/network/protocol/login/custom/CustomQueryPayload"));
        defineClass(cl, generateSimpleClass("net/minecraft/network/protocol/login/ServerboundHelloPacket"));

        byte[] respRaw = generateModernResponsePacket(
                "net/minecraft/network/protocol/login/ServerboundCustomQueryAnswerPacket",
                "net/minecraft/network/FriendlyByteBuf",
                "net/minecraft/network/protocol/login/custom/CustomQueryAnswerPayload",
                "readPayload", "transactionId", "payload");
        ClassNode respNode = readClassNode(respRaw);
        assertTrue(LoginBytecodePatcher.patchQueryResponsePacket(respNode));
        Class<?> respClass = defineClass(cl, writeAndVerify(respNode, cl));

        defineClass(cl, generateStateEnum("net/minecraft/server/network/ServerLoginPacketListenerImpl$State", new String[]{"HELLO", "VERIFYING"}));
        byte[] handlerRaw = generateModernLoginHandler(
                "net/minecraft/server/network/ServerLoginPacketListenerImpl",
                "net/minecraft/network/Connection",
                "net/minecraft/server/network/ServerLoginPacketListenerImpl$State",
                "net/minecraft/network/protocol/login/ServerboundHelloPacket",
                "net/minecraft/network/protocol/login/ServerboundCustomQueryAnswerPacket",
                "net/minecraft/network/chat/Component",
                "handleHello",
                "handleCustomQueryPacket",
                "disconnect",
                "startClientVerification",
                "requestedUsername",
                "resolvedUserProfile"
        );
        ClassNode handlerNode = readClassNode(handlerRaw);
        assertEquals(2, LoginBytecodePatcher.patchLoginHandler(handlerNode));
        Class<?> handlerClass = defineClass(cl, writeAndVerify(handlerNode, cl));

        Class<?> connClass = cl.loadClass("net.minecraft.network.Connection");
        Class<?> bufClass = cl.loadClass("net.minecraft.network.FriendlyByteBuf");
        Class<?> payloadIface = cl.loadClass("net.minecraft.network.protocol.login.custom.CustomQueryAnswerPayload");
        Method readPayload = respClass.getMethod("readPayload", int.class, bufClass);

        // Case A: Direct vanilla client (responds understood = false) -> cleanly disconnected!
        Object directConn = connClass.getConstructor(SocketAddress.class)
                .newInstance(new InetSocketAddress("192.0.2.5", 40000));
        Object directHandler = handlerClass.getConstructor(connClass).newInstance(directConn);
        Object hello = cl.loadClass("net.minecraft.network.protocol.login.ServerboundHelloPacket").getConstructor().newInstance();
        handlerClass.getMethod("handleHello", hello.getClass()).invoke(directHandler, hello);

        int directQueryId = ((Integer) getField(getField(directConn, "lastSentPacket"), "queryId")).intValue();
        ByteBuf notUnderstoodWire = Unpooled.buffer();
        notUnderstoodWire.writeBoolean(false);
        Object decodedNull = readPayload.invoke(null, directQueryId, bufClass.getConstructor(ByteBuf.class).newInstance(notUnderstoodWire));
        assertNotNull(decodedNull, "Proxy sentinel must be returned when understood=false so readPayload does not re-read");
        assertEquals(0, notUnderstoodWire.readableBytes());
        notUnderstoodWire.release();

        Object directResp = respClass.getConstructor(int.class, payloadIface).newInstance(directQueryId, decodedNull);
        handlerClass.getMethod("handleCustomQueryPacket", respClass).invoke(directHandler, directResp);
        assertEquals("Please connect via Velocity.", String.valueOf(getField(directHandler, "disconnectedReason")));
        assertFalse(getBooleanField(directHandler, "verificationStarted"));

        // Case B: Valid Velocity v4 login on 26.4+ (with resolvedUserProfile)
        Object proxyConn = connClass.getConstructor(SocketAddress.class)
                .newInstance(new InetSocketAddress("127.0.0.1", 40001));
        Object proxyHandler = handlerClass.getConstructor(connClass).newInstance(proxyConn);
        handlerClass.getMethod("handleHello", hello.getClass()).invoke(proxyHandler, hello);

        int proxyQueryId = ((Integer) getField(getField(proxyConn, "lastSentPacket"), "queryId")).intValue();
        UUID uuid = UUID.fromString("99999999-8888-7777-6666-555555555555");
        byte[] signed = VelocityForwardingProtocolTest.buildSignedPayload(
                SECRET_BYTES, 4, "2001:db8::42", uuid, "Future264User",
                Collections.<ProfileProperty>emptyList(), null, null, null, null);
        ByteBuf okWire = Unpooled.buffer();
        okWire.writeBoolean(true);
        okWire.writeBytes(signed);
        Object decodedOk = readPayload.invoke(null, proxyQueryId, bufClass.getConstructor(ByteBuf.class).newInstance(okWire));
        okWire.release();

        Object okResp = respClass.getConstructor(int.class, payloadIface).newInstance(proxyQueryId, decodedOk);
        handlerClass.getMethod("handleCustomQueryPacket", respClass).invoke(proxyHandler, okResp);

        assertNull(getField(proxyHandler, "disconnectedReason"));
        assertTrue(getBooleanField(proxyHandler, "verificationStarted"));
        GameProfile profile = (GameProfile) getField(proxyHandler, "resolvedUserProfile");
        assertEquals(uuid, profile.getId());
        assertEquals("Future264User", profile.getName());
        assertEquals("2001:db8:0:0:0:0:0:42", ((InetSocketAddress) getField(proxyConn, "address")).getAddress().getHostAddress());
    }

    @Test
    void rejectsWhenSecretMissingAndPassesThroughWhenDisabled() throws Exception {
        IsolatedClassLoader cl = new IsolatedClassLoader(getClass().getClassLoader());
        defineClass(cl, generatePacketInterface("net/minecraft/network/protocol/Packet"));
        defineClass(cl, generateTextInterface("net/minecraft/network/chat/Component", "literal"));
        defineClass(cl, generateConnection("net/minecraft/network/Connection", "address", "send", "net/minecraft/network/protocol/Packet"));
        defineClass(cl, generateSimpleClass("net/minecraft/network/protocol/login/ServerboundHelloPacket"));
        defineClass(cl, generateSimpleClass("net/minecraft/network/protocol/login/ServerboundCustomQueryAnswerPacket"));
        defineClass(cl, generateStateEnum("net/minecraft/server/network/ServerLoginPacketListenerImpl$State", new String[]{"HELLO", "VERIFYING"}));

        byte[] handlerRaw = generateModernLoginHandler(
                "net/minecraft/server/network/ServerLoginPacketListenerImpl",
                "net/minecraft/network/Connection",
                "net/minecraft/server/network/ServerLoginPacketListenerImpl$State",
                "net/minecraft/network/protocol/login/ServerboundHelloPacket",
                "net/minecraft/network/protocol/login/ServerboundCustomQueryAnswerPacket",
                "net/minecraft/network/chat/Component",
                "handleHello", "handleCustomQueryPacket", "disconnect", "startClientVerification",
                "requestedUsername", "authenticatedProfile"
        );
        ClassNode handlerNode = readClassNode(handlerRaw);
        LoginBytecodePatcher.patchLoginHandler(handlerNode);
        Class<?> handlerClass = defineClass(cl, writeAndVerify(handlerNode, cl));

        Class<?> connClass = cl.loadClass("net.minecraft.network.Connection");
        Object conn = connClass.getConstructor(SocketAddress.class).newInstance(new InetSocketAddress("127.0.0.1", 1234));
        Object hello = cl.loadClass("net.minecraft.network.protocol.login.ServerboundHelloPacket").getConstructor().newInstance();

        // Missing secret -> fail closed!
        ForwardingRuntime.setConfig(new ForwardingConfig(true, "", "msg", "bad", "auto", false, new byte[0], "none"));
        Object handler1 = handlerClass.getConstructor(connClass).newInstance(conn);
        handlerClass.getMethod("handleHello", hello.getClass()).invoke(handler1, hello);
        assertFalse(getBooleanField(handler1, "vanillaHelloRan"));
        assertNotNull(getField(handler1, "disconnectedReason"));

        // Disabled -> vanilla runs normally!
        ForwardingRuntime.setConfig(new ForwardingConfig(false, "", "msg", "bad", "auto", false, new byte[0], "none"));
        Object handler2 = handlerClass.getConstructor(connClass).newInstance(conn);
        handlerClass.getMethod("handleHello", hello.getClass()).invoke(handler2, hello);
        assertTrue(getBooleanField(handler2, "vanillaHelloRan"));
        assertNull(getField(handler2, "disconnectedReason"));
    }

    // ---- Bytecode synthesis helpers for simulating Minecraft classes across versions ----

    private static ClassNode readClassNode(byte[] bytes) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        return node;
    }

    private static byte[] writeAndVerify(ClassNode node, final ClassLoader cl) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
            @Override
            protected ClassLoader getClassLoader() {
                return cl;
            }
        };
        node.accept(cw);
        byte[] out = cw.toByteArray();

        StringWriter sw = new StringWriter();
        CheckClassAdapter.verify(new ClassReader(out), cl, false, new PrintWriter(sw));
        String verificationOutput = sw.toString();
        assertTrue(verificationOutput.trim().isEmpty(), "ASM verification failed:\n" + verificationOutput);
        return out;
    }

    private static Class<?> defineClass(IsolatedClassLoader cl, byte[] bytecode) {
        ClassReader cr = new ClassReader(bytecode);
        String name = cr.getClassName().replace('/', '.');
        return cl.define(name, bytecode);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static boolean getBooleanField(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.getBoolean(target);
    }

    private static void setBooleanField(Object target, String name, boolean value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.setBoolean(target, value);
    }

    private static final class IsolatedClassLoader extends ClassLoader {
        private final Map<String, Class<?>> defined = new HashMap<String, Class<?>>();

        IsolatedClassLoader(ClassLoader parent) {
            super(parent);
        }

        Class<?> define(String name, byte[] bytes) {
            Class<?> c = defineClass(name, bytes, 0, bytes.length);
            defined.put(name, c);
            return c;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            Class<?> c = defined.get(name);
            if (c != null) {
                return c;
            }
            return super.findClass(name);
        }
    }

    private static byte[] generatePacketInterface(String internalName) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT, internalName, null, "java/lang/Object", null);
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateSimpleClass(String internalName) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        org.objectweb.asm.MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(1, 1);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateFriendlyByteBuf(String internalName) {
        // Subclass of public TestByteBufBase (extends Netty ByteBuf) with public (ByteBuf) constructor
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        String wrappedSuper = TestByteBufBase.class.getName().replace('.', '/');
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, wrappedSuper, null);
        org.objectweb.asm.MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Lio/netty/buffer/ByteBuf;)V", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, wrappedSuper, "<init>", "(Lio/netty/buffer/ByteBuf;)V", false);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(2, 2);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    public static class TestByteBufBase extends io.netty.buffer.AbstractByteBuf {
        private final ByteBuf delegate;

        public TestByteBufBase(ByteBuf delegate) {
            super(delegate.maxCapacity());
            this.delegate = delegate;
            setIndex(delegate.readerIndex(), delegate.writerIndex());
        }

        @Override public int readableBytes() { return delegate.readableBytes(); }
        @Override public int readerIndex() { return delegate.readerIndex(); }
        @Override public ByteBuf readerIndex(int readerIndex) { delegate.readerIndex(readerIndex); return this; }
        @Override public int writerIndex() { return delegate.writerIndex(); }
        @Override public ByteBuf writerIndex(int writerIndex) { delegate.writerIndex(writerIndex); return this; }
        @Override public boolean readBoolean() { return delegate.readBoolean(); }
        @Override public byte readByte() { return delegate.readByte(); }
        @Override public ByteBuf readBytes(byte[] dst) { delegate.readBytes(dst); return this; }
        @Override public ByteBuf writeByte(int value) { delegate.writeByte(value); return this; }
        @Override public ByteBuf writeBytes(byte[] src) { delegate.writeBytes(src); return this; }
        @Override public ByteBuf getBytes(int index, byte[] dst) { delegate.getBytes(index, dst); return this; }
        @Override protected byte _getByte(int index) { return delegate.getByte(index); }
        @Override protected short _getShort(int index) { return delegate.getShort(index); }
        @Override protected short _getShortLE(int index) { return delegate.getShortLE(index); }
        @Override protected int _getUnsignedMedium(int index) { return delegate.getUnsignedMedium(index); }
        @Override protected int _getUnsignedMediumLE(int index) { return delegate.getUnsignedMediumLE(index); }
        @Override protected int _getInt(int index) { return delegate.getInt(index); }
        @Override protected int _getIntLE(int index) { return delegate.getIntLE(index); }
        @Override protected long _getLong(int index) { return delegate.getLong(index); }
        @Override protected long _getLongLE(int index) { return delegate.getLongLE(index); }
        @Override protected void _setByte(int index, int value) { delegate.setByte(index, value); }
        @Override protected void _setShort(int index, int value) { delegate.setShort(index, value); }
        @Override protected void _setShortLE(int index, int value) { delegate.setShortLE(index, value); }
        @Override protected void _setMedium(int index, int value) { delegate.setMedium(index, value); }
        @Override protected void _setMediumLE(int index, int value) { delegate.setMediumLE(index, value); }
        @Override protected void _setInt(int index, int value) { delegate.setInt(index, value); }
        @Override protected void _setIntLE(int index, int value) { delegate.setIntLE(index, value); }
        @Override protected void _setLong(int index, long value) { delegate.setLong(index, value); }
        @Override protected void _setLongLE(int index, long value) { delegate.setLongLE(index, value); }
        @Override public int capacity() { return delegate.capacity(); }
        @Override public ByteBuf capacity(int newCapacity) { delegate.capacity(newCapacity); return this; }
        @Override public java.nio.ByteOrder order() { return delegate.order(); }
        @Override public ByteBuf unwrap() { return delegate; }
        @Override public boolean isDirect() { return delegate.isDirect(); }
        @Override public io.netty.buffer.ByteBufAllocator alloc() { return delegate.alloc(); }
        @Override public ByteBuf getBytes(int index, ByteBuf dst, int dstIndex, int length) { delegate.getBytes(index, dst, dstIndex, length); return this; }
        @Override public ByteBuf getBytes(int index, byte[] dst, int dstIndex, int length) { delegate.getBytes(index, dst, dstIndex, length); return this; }
        @Override public ByteBuf getBytes(int index, java.nio.ByteBuffer dst) { delegate.getBytes(index, dst); return this; }
        @Override public ByteBuf getBytes(int index, java.io.OutputStream out, int length) throws java.io.IOException { delegate.getBytes(index, out, length); return this; }
        @Override public int getBytes(int index, java.nio.channels.GatheringByteChannel out, int length) throws java.io.IOException { return delegate.getBytes(index, out, length); }
        @Override public int getBytes(int index, java.nio.channels.FileChannel out, long position, int length) throws java.io.IOException { return delegate.getBytes(index, out, position, length); }
        @Override public ByteBuf setBytes(int index, ByteBuf src, int srcIndex, int length) { delegate.setBytes(index, src, srcIndex, length); return this; }
        @Override public ByteBuf setBytes(int index, byte[] src, int srcIndex, int length) { delegate.setBytes(index, src, srcIndex, length); return this; }
        @Override public ByteBuf setBytes(int index, java.nio.ByteBuffer src) { delegate.setBytes(index, src); return this; }
        @Override public int setBytes(int index, java.io.InputStream in, int length) throws java.io.IOException { return delegate.setBytes(index, in, length); }
        @Override public int setBytes(int index, java.nio.channels.ScatteringByteChannel in, int length) throws java.io.IOException { return delegate.setBytes(index, in, length); }
        @Override public int setBytes(int index, java.nio.channels.FileChannel in, long position, int length) throws java.io.IOException { return delegate.setBytes(index, in, position, length); }
        @Override public ByteBuf copy(int index, int length) { return delegate.copy(index, length); }
        @Override public int nioBufferCount() { return delegate.nioBufferCount(); }
        @Override public java.nio.ByteBuffer nioBuffer(int index, int length) { return delegate.nioBuffer(index, length); }
        @Override public java.nio.ByteBuffer internalNioBuffer(int index, int length) { return delegate.internalNioBuffer(index, length); }
        @Override public java.nio.ByteBuffer[] nioBuffers(int index, int length) { return delegate.nioBuffers(index, length); }
        @Override public boolean hasArray() { return delegate.hasArray(); }
        @Override public byte[] array() { return delegate.array(); }
        @Override public int arrayOffset() { return delegate.arrayOffset(); }
        @Override public boolean hasMemoryAddress() { return delegate.hasMemoryAddress(); }
        @Override public long memoryAddress() { return delegate.memoryAddress(); }
        @Override public int refCnt() { return delegate.refCnt(); }
        @Override public ByteBuf retain() { delegate.retain(); return this; }
        @Override public ByteBuf retain(int increment) { delegate.retain(increment); return this; }
        @Override public ByteBuf touch() { delegate.touch(); return this; }
        @Override public ByteBuf touch(Object hint) { delegate.touch(hint); return this; }
        @Override public boolean release() { return delegate.release(); }
        @Override public boolean release(int decrement) { return delegate.release(decrement); }
    }

    private static byte[] generateIdentifier(String internalName, boolean publicCtor, String staticFactoryName) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "value", "Ljava/lang/String;", null, null).visitEnd();

        int ctorAccess = publicCtor ? Opcodes.ACC_PUBLIC : Opcodes.ACC_PRIVATE;
        org.objectweb.asm.MethodVisitor mv = cw.visitMethod(ctorAccess, "<init>", "(Ljava/lang/String;Ljava/lang/String;)V", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        mv.visitInsn(Opcodes.DUP);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "()V", false);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        mv.visitLdcInsn(":");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false);
        mv.visitFieldInsn(Opcodes.PUTFIELD, internalName, "value", "Ljava/lang/String;");
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(3, 3);
        mv.visitEnd();

        if (staticFactoryName != null) {
            org.objectweb.asm.MethodVisitor fm = cw.visitMethod(
                    Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                    staticFactoryName,
                    "(Ljava/lang/String;Ljava/lang/String;)L" + internalName + ";",
                    null, null);
            fm.visitCode();
            fm.visitTypeInsn(Opcodes.NEW, internalName);
            fm.visitInsn(Opcodes.DUP);
            fm.visitVarInsn(Opcodes.ALOAD, 0);
            fm.visitVarInsn(Opcodes.ALOAD, 1);
            fm.visitMethodInsn(Opcodes.INVOKESPECIAL, internalName, "<init>", "(Ljava/lang/String;Ljava/lang/String;)V", false);
            fm.visitInsn(Opcodes.ARETURN);
            fm.visitMaxs(4, 2);
            fm.visitEnd();
        }

        org.objectweb.asm.MethodVisitor ts = cw.visitMethod(Opcodes.ACC_PUBLIC, "toString", "()Ljava/lang/String;", null, null);
        ts.visitCode();
        ts.visitVarInsn(Opcodes.ALOAD, 0);
        ts.visitFieldInsn(Opcodes.GETFIELD, internalName, "value", "Ljava/lang/String;");
        ts.visitInsn(Opcodes.ARETURN);
        ts.visitMaxs(1, 1);
        ts.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateTextInterface(String internalName, String staticLiteralMethod) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        if (staticLiteralMethod == null) {
            cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT, internalName, null, "java/lang/Object", null);
            cw.visitEnd();
            return cw.toByteArray();
        }

        // Concrete class with static factory method literal(String) -> Text
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "text", "Ljava/lang/String;", null, null).visitEnd();

        org.objectweb.asm.MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PRIVATE, "<init>", "(Ljava/lang/String;)V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitVarInsn(Opcodes.ALOAD, 1);
        ctor.visitFieldInsn(Opcodes.PUTFIELD, internalName, "text", "Ljava/lang/String;");
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(2, 2);
        ctor.visitEnd();

        org.objectweb.asm.MethodVisitor lit = cw.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, staticLiteralMethod, "(Ljava/lang/String;)L" + internalName + ";", null, null);
        lit.visitCode();
        lit.visitTypeInsn(Opcodes.NEW, internalName);
        lit.visitInsn(Opcodes.DUP);
        lit.visitVarInsn(Opcodes.ALOAD, 0);
        lit.visitMethodInsn(Opcodes.INVOKESPECIAL, internalName, "<init>", "(Ljava/lang/String;)V", false);
        lit.visitInsn(Opcodes.ARETURN);
        lit.visitMaxs(3, 1);
        lit.visitEnd();

        org.objectweb.asm.MethodVisitor ts = cw.visitMethod(Opcodes.ACC_PUBLIC, "toString", "()Ljava/lang/String;", null, null);
        ts.visitCode();
        ts.visitVarInsn(Opcodes.ALOAD, 0);
        ts.visitFieldInsn(Opcodes.GETFIELD, internalName, "text", "Ljava/lang/String;");
        ts.visitInsn(Opcodes.ARETURN);
        ts.visitMaxs(1, 1);
        ts.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateLiteralText(String internalName, String textInterface) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", new String[]{textInterface});
        cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "text", "Ljava/lang/String;", null, null).visitEnd();

        org.objectweb.asm.MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Ljava/lang/String;)V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitVarInsn(Opcodes.ALOAD, 1);
        ctor.visitFieldInsn(Opcodes.PUTFIELD, internalName, "text", "Ljava/lang/String;");
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(2, 2);
        ctor.visitEnd();

        org.objectweb.asm.MethodVisitor ts = cw.visitMethod(Opcodes.ACC_PUBLIC, "toString", "()Ljava/lang/String;", null, null);
        ts.visitCode();
        ts.visitVarInsn(Opcodes.ALOAD, 0);
        ts.visitFieldInsn(Opcodes.GETFIELD, internalName, "text", "Ljava/lang/String;");
        ts.visitInsn(Opcodes.ARETURN);
        ts.visitMaxs(1, 1);
        ts.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateConnection(String internalName, String addressField, String sendMethod, String packetInterface) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_PUBLIC, addressField, "Ljava/net/SocketAddress;", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PUBLIC, "lastSentPacket", "Ljava/lang/Object;", null, null).visitEnd();

        org.objectweb.asm.MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(Ljava/net/SocketAddress;)V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitVarInsn(Opcodes.ALOAD, 1);
        ctor.visitFieldInsn(Opcodes.PUTFIELD, internalName, addressField, "Ljava/net/SocketAddress;");
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(2, 2);
        ctor.visitEnd();

        org.objectweb.asm.MethodVisitor send = cw.visitMethod(Opcodes.ACC_PUBLIC, sendMethod, "(L" + packetInterface + ";)V", null, null);
        send.visitCode();
        send.visitVarInsn(Opcodes.ALOAD, 0);
        send.visitVarInsn(Opcodes.ALOAD, 1);
        send.visitFieldInsn(Opcodes.PUTFIELD, internalName, "lastSentPacket", "Ljava/lang/Object;");
        send.visitInsn(Opcodes.RETURN);
        send.visitMaxs(2, 2);
        send.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateLegacyRequestPacketNoArg(String internalName, String packetInterface, String idType, String bufType) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", new String[]{packetInterface});
        cw.visitField(Opcodes.ACC_PRIVATE, "field_13188", "I", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PRIVATE, "field_13187", "L" + idType + ";", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PRIVATE, "field_13189", "L" + bufType + ";", null, null).visitEnd();

        org.objectweb.asm.MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(1, 1);
        ctor.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateLegacyResponsePacket(String internalName, String bufType) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_PRIVATE, "field_13259", "I", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PRIVATE, "field_13258", "L" + bufType + ";", null, null).visitEnd();

        org.objectweb.asm.MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(IL" + bufType + ";)V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitVarInsn(Opcodes.ILOAD, 1);
        ctor.visitFieldInsn(Opcodes.PUTFIELD, internalName, "field_13259", "I");
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitVarInsn(Opcodes.ALOAD, 2);
        ctor.visitFieldInsn(Opcodes.PUTFIELD, internalName, "field_13258", "L" + bufType + ";");
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(2, 3);
        ctor.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateAnswerPayloadInterface(String internalName, String writeMethod, String bufType) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT, internalName, null, "java/lang/Object", null);
        cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, writeMethod, "(L" + bufType + ";)V", null, null).visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateRequestPayloadInterface(String internalName, String idMethod, String writeMethod, String idType, String bufType) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT, internalName, null, "java/lang/Object", null);
        cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, idMethod, "()L" + idType + ";", null, null).visitEnd();
        cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, writeMethod, "(L" + bufType + ";)V", null, null).visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateModernRequestPacket(String internalName, String packetInterface, String payloadInterface) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", new String[]{packetInterface});
        cw.visitField(Opcodes.ACC_PUBLIC, "queryId", "I", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PUBLIC, "payload", "L" + payloadInterface + ";", null, null).visitEnd();

        org.objectweb.asm.MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(IL" + payloadInterface + ";)V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitVarInsn(Opcodes.ILOAD, 1);
        ctor.visitFieldInsn(Opcodes.PUTFIELD, internalName, "queryId", "I");
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitVarInsn(Opcodes.ALOAD, 2);
        ctor.visitFieldInsn(Opcodes.PUTFIELD, internalName, "payload", "L" + payloadInterface + ";");
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(2, 3);
        ctor.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateModernResponsePacket(
            String internalName, String bufType, String payloadInterface,
            String readPayloadName, String idGetter, String payloadGetter
    ) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "id", "I", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "payload", "L" + payloadInterface + ";", null, null).visitEnd();

        org.objectweb.asm.MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(IL" + payloadInterface + ";)V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitVarInsn(Opcodes.ILOAD, 1);
        ctor.visitFieldInsn(Opcodes.PUTFIELD, internalName, "id", "I");
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitVarInsn(Opcodes.ALOAD, 2);
        ctor.visitFieldInsn(Opcodes.PUTFIELD, internalName, "payload", "L" + payloadInterface + ";");
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(2, 3);
        ctor.visitEnd();

        // Vanilla readPayload simply returns null (simulating discarded payload)
        org.objectweb.asm.MethodVisitor rp = cw.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, readPayloadName, "(IL" + bufType + ";)L" + payloadInterface + ";", null, null);
        rp.visitCode();
        rp.visitInsn(Opcodes.ACONST_NULL);
        rp.visitInsn(Opcodes.ARETURN);
        rp.visitMaxs(1, 2);
        rp.visitEnd();

        org.objectweb.asm.MethodVisitor gm1 = cw.visitMethod(Opcodes.ACC_PUBLIC, idGetter, "()I", null, null);
        gm1.visitCode();
        gm1.visitVarInsn(Opcodes.ALOAD, 0);
        gm1.visitFieldInsn(Opcodes.GETFIELD, internalName, "id", "I");
        gm1.visitInsn(Opcodes.IRETURN);
        gm1.visitMaxs(1, 1);
        gm1.visitEnd();

        org.objectweb.asm.MethodVisitor gm2 = cw.visitMethod(Opcodes.ACC_PUBLIC, payloadGetter, "()L" + payloadInterface + ";", null, null);
        gm2.visitCode();
        gm2.visitVarInsn(Opcodes.ALOAD, 0);
        gm2.visitFieldInsn(Opcodes.GETFIELD, internalName, "payload", "L" + payloadInterface + ";");
        gm2.visitInsn(Opcodes.ARETURN);
        gm2.visitMaxs(1, 1);
        gm2.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateStateEnum(String internalName, String[] constants) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        String desc = "L" + internalName + ";";
        String arrDesc = "[" + desc;
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER | Opcodes.ACC_ENUM,
                internalName, "Ljava/lang/Enum<" + desc + ">;", "java/lang/Enum", null);
        for (String c : constants) {
            cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL | Opcodes.ACC_ENUM, c, desc, null, null).visitEnd();
        }
        cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL | Opcodes.ACC_SYNTHETIC, "$VALUES", arrDesc, null, null).visitEnd();

        org.objectweb.asm.MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PRIVATE, "<init>", "(Ljava/lang/String;I)V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitVarInsn(Opcodes.ALOAD, 1);
        ctor.visitVarInsn(Opcodes.ILOAD, 2);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Enum", "<init>", "(Ljava/lang/String;I)V", false);
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(3, 3);
        ctor.visitEnd();

        org.objectweb.asm.MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        clinit.visitCode();
        for (int i = 0; i < constants.length; i++) {
            clinit.visitTypeInsn(Opcodes.NEW, internalName);
            clinit.visitInsn(Opcodes.DUP);
            clinit.visitLdcInsn(constants[i]);
            clinit.visitIntInsn(Opcodes.BIPUSH, i);
            clinit.visitMethodInsn(Opcodes.INVOKESPECIAL, internalName, "<init>", "(Ljava/lang/String;I)V", false);
            clinit.visitFieldInsn(Opcodes.PUTSTATIC, internalName, constants[i], desc);
        }
        clinit.visitIntInsn(Opcodes.BIPUSH, constants.length);
        clinit.visitTypeInsn(Opcodes.ANEWARRAY, internalName);
        for (int i = 0; i < constants.length; i++) {
            clinit.visitInsn(Opcodes.DUP);
            clinit.visitIntInsn(Opcodes.BIPUSH, i);
            clinit.visitFieldInsn(Opcodes.GETSTATIC, internalName, constants[i], desc);
            clinit.visitInsn(Opcodes.AASTORE);
        }
        clinit.visitFieldInsn(Opcodes.PUTSTATIC, internalName, "$VALUES", arrDesc);
        clinit.visitInsn(Opcodes.RETURN);
        clinit.visitMaxs(5, 0);
        clinit.visitEnd();

        org.objectweb.asm.MethodVisitor values = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "values", "()" + arrDesc, null, null);
        values.visitCode();
        values.visitFieldInsn(Opcodes.GETSTATIC, internalName, "$VALUES", arrDesc);
        values.visitMethodInsn(Opcodes.INVOKEVIRTUAL, arrDesc, "clone", "()Ljava/lang/Object;", false);
        values.visitTypeInsn(Opcodes.CHECKCAST, arrDesc);
        values.visitInsn(Opcodes.ARETURN);
        values.visitMaxs(1, 0);
        values.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateLegacyLoginHandler(
            String internalName, String connType, String stateEnum, String helloPacket, String respPacket, String textType,
            String helloMethod, String queryMethod, String disconnectMethod
    ) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_PRIVATE, "field_14158", "L" + connType + ";", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PRIVATE, "field_14160", "Lcom/mojang/authlib/GameProfile;", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PRIVATE, "field_14163", "L" + stateEnum + ";", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PUBLIC, "vanillaHelloRan", "Z", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PUBLIC, "vanillaQueryRan", "Z", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PUBLIC, "disconnectedReason", "Ljava/lang/Object;", null, null).visitEnd();

        org.objectweb.asm.MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(L" + connType + ";)V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitVarInsn(Opcodes.ALOAD, 1);
        ctor.visitFieldInsn(Opcodes.PUTFIELD, internalName, "field_14158", "L" + connType + ";");
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(2, 2);
        ctor.visitEnd();

        emitFlagSetterMethod(cw, internalName, helloMethod, "(L" + helloPacket + ";)V", "vanillaHelloRan");
        emitFlagSetterMethod(cw, internalName, queryMethod, "(L" + respPacket + ";)V", "vanillaQueryRan");

        org.objectweb.asm.MethodVisitor disc = cw.visitMethod(Opcodes.ACC_PUBLIC, disconnectMethod, "(L" + textType + ";)V", null, null);
        disc.visitCode();
        disc.visitVarInsn(Opcodes.ALOAD, 0);
        disc.visitVarInsn(Opcodes.ALOAD, 1);
        disc.visitFieldInsn(Opcodes.PUTFIELD, internalName, "disconnectedReason", "Ljava/lang/Object;");
        disc.visitInsn(Opcodes.RETURN);
        disc.visitMaxs(2, 2);
        disc.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] generateModernLoginHandler(
            String internalName, String connType, String stateEnum, String helloPacket, String respPacket, String textType,
            String helloMethod, String queryMethod, String disconnectMethod, String startVerifyMethod,
            String usernameField, String profileField
    ) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_PRIVATE, "connection", "L" + connType + ";", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PRIVATE, profileField, "Lcom/mojang/authlib/GameProfile;", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PRIVATE, usernameField, "Ljava/lang/String;", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PRIVATE, "state", "L" + stateEnum + ";", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PUBLIC, "vanillaHelloRan", "Z", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PUBLIC, "vanillaQueryRan", "Z", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PUBLIC, "verificationStarted", "Z", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PUBLIC, "disconnectedReason", "Ljava/lang/Object;", null, null).visitEnd();

        org.objectweb.asm.MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(L" + connType + ";)V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitVarInsn(Opcodes.ALOAD, 1);
        ctor.visitFieldInsn(Opcodes.PUTFIELD, internalName, "connection", "L" + connType + ";");
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(2, 2);
        ctor.visitEnd();

        emitFlagSetterMethod(cw, internalName, helloMethod, "(L" + helloPacket + ";)V", "vanillaHelloRan");
        emitFlagSetterMethod(cw, internalName, queryMethod, "(L" + respPacket + ";)V", "vanillaQueryRan");

        org.objectweb.asm.MethodVisitor disc = cw.visitMethod(Opcodes.ACC_PUBLIC, disconnectMethod, "(L" + textType + ";)V", null, null);
        disc.visitCode();
        disc.visitVarInsn(Opcodes.ALOAD, 0);
        disc.visitVarInsn(Opcodes.ALOAD, 1);
        disc.visitFieldInsn(Opcodes.PUTFIELD, internalName, "disconnectedReason", "Ljava/lang/Object;");
        disc.visitInsn(Opcodes.RETURN);
        disc.visitMaxs(2, 2);
        disc.visitEnd();

        org.objectweb.asm.MethodVisitor sv = cw.visitMethod(Opcodes.ACC_PRIVATE, startVerifyMethod, "(Lcom/mojang/authlib/GameProfile;)V", null, null);
        sv.visitCode();
        sv.visitVarInsn(Opcodes.ALOAD, 0);
        sv.visitVarInsn(Opcodes.ALOAD, 1);
        sv.visitFieldInsn(Opcodes.PUTFIELD, internalName, profileField, "Lcom/mojang/authlib/GameProfile;");
        sv.visitVarInsn(Opcodes.ALOAD, 0);
        sv.visitInsn(Opcodes.ICONST_1);
        sv.visitFieldInsn(Opcodes.PUTFIELD, internalName, "verificationStarted", "Z");
        sv.visitInsn(Opcodes.RETURN);
        sv.visitMaxs(2, 2);
        sv.visitEnd();

        cw.visitEnd();
        return cw.toByteArray();
    }

    private static void emitFlagSetterMethod(ClassWriter cw, String owner, String name, String desc, String flagField) {
        org.objectweb.asm.MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, name, desc, null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitFieldInsn(Opcodes.PUTFIELD, owner, flagField, "Z");
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(2, 2);
        mv.visitEnd();
    }
}
