package dev.fabricmodernforwarding.adapter;

import com.google.common.collect.ImmutableMultimap;
import com.google.common.collect.Multimap;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.properties.PropertyMap;
import dev.fabricmodernforwarding.protocol.VelocityForwardingProtocol;
import dev.fabricmodernforwarding.protocol.VelocityForwardingProtocol.ForwardedPlayerData;
import dev.fabricmodernforwarding.protocol.VelocityForwardingProtocol.PlayerKeyData;
import dev.fabricmodernforwarding.protocol.VelocityForwardingProtocol.ProfileProperty;
import dev.fabricmodernforwarding.util.ModLogger;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * Runtime reflection adapter bridging Minecraft versions from 1.14.4 through 1.21.11 (intermediary)
 * and 26.1+ (unobfuscated Mojang mappings), as well as Yarn development environments, in a single JAR.
 */
public final class MinecraftLoginAdapter {
    private static final List<String> REQUEST_PACKET_CLASS_NAMES = Arrays.asList(
            "net.minecraft.network.protocol.login.ClientboundCustomQueryPacket",
            "net.minecraft.class_2899",
            "net.minecraft.network.packet.s2c.login.LoginQueryRequestS2CPacket"
    );

    private static final List<String> CONNECTION_CLASS_NAMES = Arrays.asList(
            "net.minecraft.network.Connection",
            "net.minecraft.class_2535",
            "net.minecraft.network.ClientConnection"
    );

    private static final List<String> LITERAL_TEXT_CLASS_NAMES = Arrays.asList(
            "net.minecraft.class_2585",
            "net.minecraft.network.chat.TextComponent",
            "net.minecraft.text.LiteralText"
    );

    private final ConcurrentHashMap<Class<?>, HandlerMeta> handlerMetaCache = new ConcurrentHashMap<Class<?>, HandlerMeta>();
    private final ConcurrentHashMap<Class<?>, ConnectionMeta> connectionMetaCache = new ConcurrentHashMap<Class<?>, ConnectionMeta>();
    private final ConcurrentHashMap<Class<?>, QueryResponseMeta> queryResponseMetaCache = new ConcurrentHashMap<Class<?>, QueryResponseMeta>();
    private final ConcurrentHashMap<ClassLoader, RequestPacketFactory> requestFactoryCache = new ConcurrentHashMap<ClassLoader, RequestPacketFactory>();
    private final ConcurrentHashMap<Class<?>, Object> channelIdentifierCache = new ConcurrentHashMap<Class<?>, Object>();
    private final ConcurrentHashMap<Class<?>, TextFactory> textFactoryCache = new ConcurrentHashMap<Class<?>, TextFactory>();

    /**
     * Creates a dynamic {@code CustomQueryAnswerPayload} / {@code LoginQueryResponsePayload} proxy
     * holding the raw response bytes (or {@code null} when {@code understood == false}).
     */
    public Object createAnswerPayloadProxy(Class<?> payloadInterface, byte[] payloadBytes) {
        return Proxy.newProxyInstance(
                payloadInterface.getClassLoader(),
                new Class<?>[]{payloadInterface},
                new VelocityAnswerPayloadHandler(payloadBytes)
        );
    }

    /**
     * Sends Velocity's {@code velocity:player_info} login plugin query packet to the client/proxy.
     */
    public void sendForwardingQuery(Object loginHandler, int transactionId, int requestedVersion) throws Exception {
        HandlerMeta meta = getHandlerMeta(loginHandler.getClass());
        Object connection = meta.connectionField.get(loginHandler);
        if (connection == null) {
            throw new IllegalStateException("Login handler connection is null");
        }
        RequestPacketFactory packetFactory = getRequestPacketFactory(loginHandler.getClass().getClassLoader());
        Object packet = packetFactory.create(transactionId, requestedVersion);
        ConnectionMeta connMeta = getConnectionMeta(connection.getClass(), packet.getClass());
        connMeta.sendPacketMethod.invoke(connection, packet);
    }

    /**
     * Extracts the query/transaction ID from a {@code ServerboundCustomQueryAnswerPacket} /
     * {@code LoginQueryResponseC2SPacket}.
     */
    public int getQueryResponseId(Object responsePacket) throws Exception {
        QueryResponseMeta meta = getQueryResponseMeta(responsePacket.getClass());
        return meta.readTransactionId(responsePacket);
    }

    /**
     * Extracts the raw response bytes from a {@code ServerboundCustomQueryAnswerPacket} /
     * {@code LoginQueryResponseC2SPacket}, or returns {@code null} if the client responded
     * that it did not understand the query.
     */
    public byte[] getQueryResponseBytes(Object responsePacket) throws Exception {
        QueryResponseMeta meta = getQueryResponseMeta(responsePacket.getClass());
        Object rawPayload = meta.readPayloadObject(responsePacket);
        if (rawPayload == null) {
            return null;
        }

        // Case 1: Our own dynamic CustomQueryAnswerPayload proxy (MC 1.20.2 - 26.4+)
        if (Proxy.isProxyClass(rawPayload.getClass())) {
            InvocationHandler ih = Proxy.getInvocationHandler(rawPayload);
            if (ih instanceof VelocityAnswerPayloadHandler) {
                return ((VelocityAnswerPayloadHandler) ih).getPayloadBytes();
            }
        }

        // Case 2: Direct ByteBuf / PacketByteBuf (MC 1.14.4 - 1.20.1)
        if (rawPayload instanceof ByteBuf) {
            return copyReadableBytes((ByteBuf) rawPayload);
        }

        // Case 3: Another mod (e.g. Fabric API) wrapped the ByteBuf inside a CustomQueryAnswerPayload record/object
        ByteBuf nested = extractNestedByteBuf(rawPayload);
        if (nested != null) {
            return copyAllWrittenOrReadableBytes(nested);
        }

        return null;
    }

    /**
     * Applies the verified Velocity forwarding data (IP address, GameProfile, optional 1.19 public key)
     * and transitions the login handler to proceed with vanilla verification and player join.
     */
    public void completeForwardedLogin(final Object loginHandler, final ForwardedPlayerData data) throws Exception {
        final HandlerMeta meta = getHandlerMeta(loginHandler.getClass());
        final GameProfile profile = buildGameProfile(data);

        Runnable applyTask = new Runnable() {
            @Override
            public void run() {
                try {
                    applyForwardedLoginOnThread(loginHandler, meta, data, profile);
                } catch (Throwable t) {
                    ModLogger.error("Failed to apply forwarded player login for " + data.getUsername(), t);
                    safeDisconnect(loginHandler, "Unable to complete forwarded login.");
                }
            }
        };

        Object server = meta.serverField != null ? meta.serverField.get(loginHandler) : null;
        if (server instanceof Executor) {
            ((Executor) server).execute(applyTask);
        } else {
            applyTask.run();
        }
    }

    private void applyForwardedLoginOnThread(
            Object loginHandler,
            HandlerMeta meta,
            ForwardedPlayerData data,
            GameProfile profile
    ) throws Exception {
        // 1. Update the connection's remote SocketAddress to the player's real forwarded IP
        Object connection = meta.connectionField.get(loginHandler);
        if (connection == null) {
            throw new IllegalStateException("Login handler connection is null");
        }
        ConnectionMeta connMeta = getConnectionMeta(connection.getClass(), null);
        SocketAddress currentAddress = (SocketAddress) connMeta.addressField.get(connection);
        int port = (currentAddress instanceof InetSocketAddress)
                ? ((InetSocketAddress) currentAddress).getPort()
                : 0;
        connMeta.addressField.set(connection, new InetSocketAddress(data.getAddress(), port));

        // 2. Populate requestedUsername / profileName if present (MC 1.20.2+)
        if (meta.requestedUsernameField != null) {
            meta.requestedUsernameField.set(loginHandler, data.getUsername());
        }

        // 3. Populate optional 1.19.0 - 1.19.2 ProfilePublicKey$Data if present and currently unset
        if (data.getPlayerKey() != null && meta.profilePublicKeyDataField != null) {
            tryApplyProfilePublicKey(loginHandler, meta.profilePublicKeyDataField, data.getPlayerKey());
        }

        // 4. Hand off authenticated profile to vanilla login verification
        if (meta.startVerificationMethod != null) {
            // MC 1.20.2 - 26.4+
            meta.startVerificationMethod.invoke(loginHandler, profile);
        } else {
            // MC 1.14.4 - 1.20.1 (and fallback)
            meta.gameProfileField.set(loginHandler, profile);
            meta.stateField.set(loginHandler, meta.readyStateConstant);
        }

        ModLogger.debug("Completed Velocity modern forwarding (v" + data.getProtocolVersion() + ") for "
                + data.getUsername() + " (" + data.getUuid() + ") from " + data.getAddress().getHostAddress());
    }

    /**
     * Disconnects the login connection with a plain-text message across all Minecraft versions.
     */
    public void safeDisconnect(Object loginHandler, String message) {
        try {
            HandlerMeta meta = getHandlerMeta(loginHandler.getClass());
            Object textComponent = createLiteralText(meta.textClass, message);
            meta.disconnectMethod.invoke(loginHandler, textComponent);
        } catch (Throwable t) {
            ModLogger.error("Failed to disconnect login handler cleanly with message: " + message, t);
        }
    }

    /**
     * Builds an Authlib {@link GameProfile} compatible with both legacy mutable Authlib (MC 1.14 - 1.21.8)
     * and Authlib 7.x immutable record {@code GameProfile(UUID, String, PropertyMap)} (MC 1.21.9 - 26.4+).
     */
    public static GameProfile buildGameProfile(ForwardedPlayerData data) throws Exception {
        Constructor<GameProfile> recordCtor = findRecordGameProfileConstructor();
        if (recordCtor != null) {
            ImmutableMultimap.Builder<String, Property> builder = ImmutableMultimap.builder();
            for (ProfileProperty prop : data.getProperties()) {
                builder.put(prop.getName(), createAuthlibProperty(prop));
            }
            PropertyMap propertyMap = constructPropertyMap(builder.build());
            return recordCtor.newInstance(data.getUuid(), data.getUsername(), propertyMap);
        }

        // Legacy Authlib (1.14.4 - 1.21.8)
        Constructor<GameProfile> legacyCtor = GameProfile.class.getConstructor(UUID.class, String.class);
        GameProfile profile = legacyCtor.newInstance(data.getUuid(), data.getUsername());
        PropertyMap properties = profile.getProperties();
        for (ProfileProperty prop : data.getProperties()) {
            properties.put(prop.getName(), createAuthlibProperty(prop));
        }
        return profile;
    }

    private static Constructor<GameProfile> findRecordGameProfileConstructor() {
        try {
            return GameProfile.class.getConstructor(UUID.class, String.class, PropertyMap.class);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    private static PropertyMap constructPropertyMap(ImmutableMultimap<String, Property> map) throws Exception {
        for (Constructor<?> ctor : PropertyMap.class.getConstructors()) {
            Class<?>[] params = ctor.getParameterTypes();
            if (params.length == 1 && params[0].isAssignableFrom(Multimap.class)) {
                return (PropertyMap) ctor.newInstance(map);
            }
        }
        // Fallback: no-arg constructor + putAll
        PropertyMap propertyMap = PropertyMap.class.getConstructor().newInstance();
        propertyMap.putAll(map);
        return propertyMap;
    }

    private static Property createAuthlibProperty(ProfileProperty prop) {
        if (prop.getSignature() != null) {
            return new Property(prop.getName(), prop.getValue(), prop.getSignature());
        }
        return new Property(prop.getName(), prop.getValue());
    }

    private static void tryApplyProfilePublicKey(Object loginHandler, Field keyField, PlayerKeyData keyData) {
        try {
            if (keyField.get(loginHandler) != null) {
                return;
            }
            Class<?> dataClass = keyField.getType();
            KeyFactory keyFactory = KeyFactory.getInstance("RSA");
            PublicKey publicKey = keyFactory.generatePublic(new X509EncodedKeySpec(keyData.getPublicKeyBytes()));
            Instant expiresAt = Instant.ofEpochMilli(keyData.getExpiresAtMillis());

            for (Constructor<?> ctor : dataClass.getDeclaredConstructors()) {
                Class<?>[] p = ctor.getParameterTypes();
                if (p.length == 3
                        && p[0] == Instant.class
                        && PublicKey.class.isAssignableFrom(p[1])
                        && p[2] == byte[].class) {
                    ctor.setAccessible(true);
                    Object instance = ctor.newInstance(expiresAt, publicKey, keyData.getSignatureBytes());
                    keyField.set(loginHandler, instance);
                    return;
                }
            }
        } catch (Throwable t) {
            ModLogger.debug("Skipping optional 1.19 ProfilePublicKey assignment: " + t.getMessage());
        }
    }

    private static byte[] copyReadableBytes(ByteBuf buf) {
        int readable = buf.readableBytes();
        if (readable > VelocityForwardingProtocol.MAX_PAYLOAD_SIZE) {
            throw new IllegalArgumentException("Payload exceeds maximum allowed size: " + readable);
        }
        byte[] bytes = new byte[readable];
        buf.getBytes(buf.readerIndex(), bytes);
        return bytes;
    }

    private static byte[] copyAllWrittenOrReadableBytes(ByteBuf buf) {
        int readable = buf.readableBytes();
        if (readable > 0) {
            return copyReadableBytes(buf);
        }
        // If another mixin (such as Fabric API) already skipped readerIndex to writerIndex, recover from index 0
        int writerIdx = buf.writerIndex();
        if (writerIdx > 0 && writerIdx <= VelocityForwardingProtocol.MAX_PAYLOAD_SIZE) {
            byte[] bytes = new byte[writerIdx];
            buf.getBytes(0, bytes);
            return bytes;
        }
        return new byte[0];
    }

    private static ByteBuf extractNestedByteBuf(Object payload) {
        Class<?> cls = payload.getClass();
        for (Method m : cls.getDeclaredMethods()) {
            if (m.getParameterTypes().length == 0
                    && !Modifier.isStatic(m.getModifiers())
                    && ByteBuf.class.isAssignableFrom(m.getReturnType())) {
                try {
                    m.setAccessible(true);
                    Object val = m.invoke(payload);
                    if (val instanceof ByteBuf) {
                        return (ByteBuf) val;
                    }
                } catch (Throwable ignored) {
                    // Continue scanning
                }
            }
        }
        for (Field f : cls.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && ByteBuf.class.isAssignableFrom(f.getType())) {
                try {
                    f.setAccessible(true);
                    Object val = f.get(payload);
                    if (val instanceof ByteBuf) {
                        return (ByteBuf) val;
                    }
                } catch (Throwable ignored) {
                    // Continue scanning
                }
            }
        }
        return null;
    }

    private Object createChannelIdentifier(Class<?> idClass) throws Exception {
        Object cached = channelIdentifierCache.get(idClass);
        if (cached != null) {
            return cached;
        }

        String ns = VelocityForwardingProtocol.CHANNEL_NAMESPACE;
        String path = VelocityForwardingProtocol.CHANNEL_PATH;
        String expected = VelocityForwardingProtocol.CHANNEL_ID;

        // 1. Prefer well-known static factory methods (MC 1.21+ and 26.1+)
        List<String> preferredMethods = Arrays.asList(
                "fromNamespaceAndPath",
                "method_60655",
                "of",
                "tryBuild",
                "method_43902"
        );
        for (String name : preferredMethods) {
            try {
                Method m = idClass.getMethod(name, String.class, String.class);
                if (Modifier.isStatic(m.getModifiers()) && idClass.isAssignableFrom(m.getReturnType())) {
                    Object id = m.invoke(null, ns, path);
                    if (id != null && expected.equals(id.toString())) {
                        channelIdentifierCache.put(idClass, id);
                        return id;
                    }
                }
            } catch (NoSuchMethodException ignored) {
                // Try next candidate
            }
        }

        // 2. Try constructor (String, String) (MC 1.14 - 1.20.6, or private constructor in 1.21+)
        try {
            Constructor<?> ctor = idClass.getDeclaredConstructor(String.class, String.class);
            ctor.setAccessible(true);
            Object id = ctor.newInstance(ns, path);
            if (id != null && expected.equals(id.toString())) {
                channelIdentifierCache.put(idClass, id);
                return id;
            }
        } catch (NoSuchMethodException ignored) {
            // Try generic static scan
        }

        // 3. Generic fallback: any static (String, String) -> idClass producing "velocity:player_info"
        for (Method m : idClass.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers())
                    && idClass.isAssignableFrom(m.getReturnType())
                    && m.getParameterTypes().length == 2
                    && m.getParameterTypes()[0] == String.class
                    && m.getParameterTypes()[1] == String.class) {
                try {
                    m.setAccessible(true);
                    Object id = m.invoke(null, ns, path);
                    if (id != null && expected.equals(id.toString())) {
                        channelIdentifierCache.put(idClass, id);
                        return id;
                    }
                } catch (Throwable ignored) {
                    // Continue scanning
                }
            }
        }

        throw new IllegalStateException("Unable to create channel identifier 'velocity:player_info' for " + idClass.getName());
    }

    private Object createLiteralText(Class<?> textClass, String message) throws Exception {
        TextFactory factory = textFactoryCache.get(textClass);
        if (factory == null) {
            factory = discoverTextFactory(textClass);
            textFactoryCache.put(textClass, factory);
        }
        return factory.create(message);
    }

    private static TextFactory discoverTextFactory(Class<?> textClass) {
        // 1. Static factory methods on Component / Text (MC 1.16 - 26.4+)
        List<String> preferredNames = Arrays.asList(
                "literal",
                "method_43470",
                "nullToEmpty",
                "method_30163",
                "of"
        );
        for (String name : preferredNames) {
            try {
                Method m = textClass.getMethod(name, String.class);
                if (Modifier.isStatic(m.getModifiers()) && textClass.isAssignableFrom(m.getReturnType())) {
                    m.setAccessible(true);
                    final Method resolved = m;
                    return new TextFactory() {
                        @Override
                        public Object create(String text) throws Exception {
                            return resolved.invoke(null, text);
                        }
                    };
                }
            } catch (NoSuchMethodException ignored) {
                // Continue
            }
        }

        // 2. Any static (String) -> Text factory method
        for (Method m : textClass.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers())
                    && m.getParameterTypes().length == 1
                    && m.getParameterTypes()[0] == String.class
                    && textClass.isAssignableFrom(m.getReturnType())) {
                m.setAccessible(true);
                final Method resolved = m;
                return new TextFactory() {
                    @Override
                    public Object create(String text) throws Exception {
                        return resolved.invoke(null, text);
                    }
                };
            }
        }

        // 3. LiteralText / TextComponent constructor (MC 1.14 - 1.18.2)
        ClassLoader cl = textClass.getClassLoader();
        for (String literalClassName : LITERAL_TEXT_CLASS_NAMES) {
            try {
                Class<?> literalClass = Class.forName(literalClassName, false, cl);
                if (textClass.isAssignableFrom(literalClass)) {
                    final Constructor<?> ctor = literalClass.getConstructor(String.class);
                    ctor.setAccessible(true);
                    return new TextFactory() {
                        @Override
                        public Object create(String text) throws Exception {
                            return ctor.newInstance(text);
                        }
                    };
                }
            } catch (Throwable ignored) {
                // Try next class name
            }
        }

        throw new IllegalStateException("Unable to find Text/Component factory for " + textClass.getName());
    }

    private HandlerMeta getHandlerMeta(Class<?> handlerClass) {
        HandlerMeta meta = handlerMetaCache.get(handlerClass);
        if (meta == null) {
            meta = discoverHandlerMeta(handlerClass);
            handlerMetaCache.put(handlerClass, meta);
        }
        return meta;
    }

    private static HandlerMeta discoverHandlerMeta(Class<?> handlerClass) {
        Field connectionField = null;
        Field serverField = null;
        Field gameProfileField = null;
        Field stateField = null;
        Field requestedUsernameField = null;
        Field profilePublicKeyDataField = null;

        for (Field f : handlerClass.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            Class<?> type = f.getType();
            String typeName = type.getName();

            if (connectionField == null && isConnectionType(type)) {
                f.setAccessible(true);
                connectionField = f;
            } else if (serverField == null && typeName.endsWith("MinecraftServer")) {
                f.setAccessible(true);
                serverField = f;
            } else if (gameProfileField == null && type == GameProfile.class) {
                f.setAccessible(true);
                gameProfileField = f;
            } else if (stateField == null && type.isEnum()) {
                f.setAccessible(true);
                stateField = f;
            } else if (requestedUsernameField == null
                    && type == String.class
                    && (f.getName().equals("field_45028")
                    || f.getName().equals("requestedUsername")
                    || f.getName().equals("profileName"))) {
                f.setAccessible(true);
                requestedUsernameField = f;
            } else if (profilePublicKeyDataField == null
                    && (typeName.endsWith("class_7428$class_7443")
                    || typeName.endsWith("ProfilePublicKey$Data")
                    || typeName.endsWith("PlayerPublicKey$PublicKeyData"))) {
                f.setAccessible(true);
                profilePublicKeyDataField = f;
            }
        }

        if (connectionField == null) {
            throw new IllegalStateException("Could not find Connection field on " + handlerClass.getName());
        }
        if (gameProfileField == null) {
            throw new IllegalStateException("Could not find GameProfile field on " + handlerClass.getName());
        }
        if (stateField == null) {
            throw new IllegalStateException("Could not find State enum field on " + handlerClass.getName());
        }

        // Discover disconnect(Component / Text)
        Method disconnectMethod = findDisconnectMethod(handlerClass);
        Class<?> textClass = disconnectMethod.getParameterTypes()[0];

        // Discover startClientVerification(GameProfile) for MC 1.20.2 - 26.4+
        Method startVerificationMethod = findStartVerificationMethod(handlerClass);

        // Discover State.READY_TO_ACCEPT (MC 1.14 - 1.20.1) or State.VERIFYING (MC 1.20.2+)
        Object readyStateConstant = findReadyStateConstant(stateField.getType());

        return new HandlerMeta(
                connectionField,
                serverField,
                gameProfileField,
                stateField,
                requestedUsernameField,
                profilePublicKeyDataField,
                disconnectMethod,
                textClass,
                startVerificationMethod,
                readyStateConstant
        );
    }

    private static boolean isConnectionType(Class<?> type) {
        if (CONNECTION_CLASS_NAMES.contains(type.getName())) {
            return true;
        }
        if (type.isPrimitive() || type.isEnum() || type.getName().startsWith("java.")) {
            return false;
        }
        for (Field f : type.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && f.getType() == SocketAddress.class) {
                return true;
            }
        }
        return false;
    }

    private static Method findDisconnectMethod(Class<?> handlerClass) {
        List<String> preferred = Arrays.asList("disconnect", "method_14380");
        for (String name : preferred) {
            for (Method m : handlerClass.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers())
                        && m.getName().equals(name)
                        && m.getReturnType() == void.class
                        && m.getParameterTypes().length == 1) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        throw new IllegalStateException("Could not find disconnect(Text) method on " + handlerClass.getName());
    }

    private static Method findStartVerificationMethod(Class<?> handlerClass) {
        List<String> preferred = Arrays.asList("startClientVerification", "startVerify", "method_52417");
        for (String name : preferred) {
            for (Method m : handlerClass.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers())
                        && m.getName().equals(name)
                        && m.getReturnType() == void.class
                        && m.getParameterTypes().length == 1
                        && m.getParameterTypes()[0] == GameProfile.class) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        return null;
    }

    private static Object findReadyStateConstant(Class<?> stateEnumClass) {
        // Prefer READY_TO_ACCEPT (MC 1.14 - 1.20.1), then VERIFYING (MC 1.20.2+)
        List<String> preferredFields = Arrays.asList(
                "READY_TO_ACCEPT",
                "field_14168",
                "VERIFYING",
                "field_45030"
        );
        for (String fieldName : preferredFields) {
            try {
                Field f = stateEnumClass.getDeclaredField(fieldName);
                if (Modifier.isStatic(f.getModifiers()) && f.getType() == stateEnumClass) {
                    f.setAccessible(true);
                    return f.get(null);
                }
            } catch (Throwable ignored) {
                // Try next
            }
        }
        Object[] constants = stateEnumClass.getEnumConstants();
        if (constants != null && constants.length > 0) {
            for (Object c : constants) {
                String name = ((Enum<?>) c).name();
                if ("READY_TO_ACCEPT".equals(name) || "VERIFYING".equals(name)) {
                    return c;
                }
            }
        }
        return null;
    }

    private ConnectionMeta getConnectionMeta(Class<?> connectionClass, Class<?> samplePacketClass) {
        ConnectionMeta meta = connectionMetaCache.get(connectionClass);
        if (meta != null && (samplePacketClass == null || meta.sendPacketMethod != null)) {
            return meta;
        }
        Field addressField = findSocketAddressField(connectionClass);
        Method sendMethod = (samplePacketClass != null)
                ? findSendPacketMethod(connectionClass, samplePacketClass)
                : (meta != null ? meta.sendPacketMethod : null);
        ConnectionMeta updated = new ConnectionMeta(addressField, sendMethod);
        connectionMetaCache.put(connectionClass, updated);
        return updated;
    }

    private static Field findSocketAddressField(Class<?> connectionClass) {
        List<String> preferred = Arrays.asList("address", "field_11645");
        for (String name : preferred) {
            try {
                Field f = connectionClass.getDeclaredField(name);
                if (!Modifier.isStatic(f.getModifiers()) && SocketAddress.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    return f;
                }
            } catch (NoSuchFieldException ignored) {
                // Continue
            }
        }
        for (Field f : connectionClass.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && SocketAddress.class.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                return f;
            }
        }
        throw new IllegalStateException("Could not find SocketAddress field on " + connectionClass.getName());
    }

    private static Method findSendPacketMethod(Class<?> connectionClass, Class<?> packetClass) {
        List<String> preferred = Arrays.asList("send", "method_10743");
        for (String name : preferred) {
            for (Method m : connectionClass.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers())
                        && m.getName().equals(name)
                        && m.getReturnType() == void.class
                        && m.getParameterTypes().length == 1
                        && m.getParameterTypes()[0].isAssignableFrom(packetClass)) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        for (Method m : connectionClass.getMethods()) {
            if (!Modifier.isStatic(m.getModifiers())
                    && m.getReturnType() == void.class
                    && m.getParameterTypes().length == 1
                    && m.getParameterTypes()[0] != Object.class
                    && m.getParameterTypes()[0].isAssignableFrom(packetClass)) {
                m.setAccessible(true);
                return m;
            }
        }
        throw new IllegalStateException("Could not find send(Packet) method on " + connectionClass.getName());
    }

    private QueryResponseMeta getQueryResponseMeta(Class<?> packetClass) {
        QueryResponseMeta meta = queryResponseMetaCache.get(packetClass);
        if (meta == null) {
            meta = discoverQueryResponseMeta(packetClass);
            queryResponseMetaCache.put(packetClass, meta);
        }
        return meta;
    }

    private static QueryResponseMeta discoverQueryResponseMeta(Class<?> packetClass) {
        Method idMethod = null;
        Field idField = null;
        Method payloadMethod = null;
        Field payloadField = null;

        List<String> preferredIdMethods = Arrays.asList("transactionId", "queryId", "comp_1569", "getTransactionId", "method_36178");
        for (String name : preferredIdMethods) {
            try {
                Method m = packetClass.getDeclaredMethod(name);
                if (!Modifier.isStatic(m.getModifiers()) && m.getReturnType() == int.class) {
                    m.setAccessible(true);
                    idMethod = m;
                    break;
                }
            } catch (NoSuchMethodException ignored) {
                // Continue
            }
        }

        if (idMethod == null) {
            for (Field f : packetClass.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && f.getType() == int.class) {
                    f.setAccessible(true);
                    idField = f;
                    break;
                }
            }
        }

        List<String> preferredPayloadMethods = Arrays.asList("payload", "response", "comp_1570", "getData", "method_36179");
        for (String name : preferredPayloadMethods) {
            try {
                Method m = packetClass.getDeclaredMethod(name);
                if (!Modifier.isStatic(m.getModifiers()) && !m.getReturnType().isPrimitive() && m.getReturnType() != void.class) {
                    m.setAccessible(true);
                    payloadMethod = m;
                    break;
                }
            } catch (NoSuchMethodException ignored) {
                // Continue
            }
        }

        if (payloadMethod == null) {
            for (Field f : packetClass.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && !f.getType().isPrimitive()) {
                    f.setAccessible(true);
                    payloadField = f;
                    break;
                }
            }
        }

        if (idMethod == null && idField == null) {
            throw new IllegalStateException("Could not find transactionId accessor on " + packetClass.getName());
        }
        if (payloadMethod == null && payloadField == null) {
            throw new IllegalStateException("Could not find payload accessor on " + packetClass.getName());
        }

        return new QueryResponseMeta(idMethod, idField, payloadMethod, payloadField);
    }

    private RequestPacketFactory getRequestPacketFactory(ClassLoader cl) {
        RequestPacketFactory factory = requestFactoryCache.get(cl);
        if (factory == null) {
            factory = discoverRequestPacketFactory(cl);
            requestFactoryCache.put(cl, factory);
        }
        return factory;
    }

    private RequestPacketFactory discoverRequestPacketFactory(ClassLoader cl) {
        Class<?> packetClass = null;
        for (String name : REQUEST_PACKET_CLASS_NAMES) {
            try {
                packetClass = Class.forName(name, false, cl);
                break;
            } catch (ClassNotFoundException ignored) {
                // Try next
            }
        }
        if (packetClass == null) {
            throw new IllegalStateException("Could not locate ClientboundCustomQueryPacket / LoginQueryRequestS2CPacket class");
        }

        // 1. MC 1.20.2 - 26.4+: 2-arg constructor (int, CustomQueryPayload interface)
        for (Constructor<?> ctor : packetClass.getDeclaredConstructors()) {
            Class<?>[] params = ctor.getParameterTypes();
            if (params.length == 2 && params[0] == int.class && params[1].isInterface()) {
                ctor.setAccessible(true);
                return createModernRequestFactory(ctor, params[1]);
            }
        }

        // 2. MC 1.16 - 1.20.1: 3-arg constructor (int, Identifier, PacketByteBuf)
        for (Constructor<?> ctor : packetClass.getDeclaredConstructors()) {
            Class<?>[] params = ctor.getParameterTypes();
            if (params.length == 3 && params[0] == int.class && ByteBuf.class.isAssignableFrom(params[2])) {
                ctor.setAccessible(true);
                return createLegacyCtorRequestFactory(ctor, params[1], params[2]);
            }
        }

        // 3. MC 1.14 - 1.15.2: 0-arg constructor + field injection
        try {
            Constructor<?> noArg = packetClass.getDeclaredConstructor();
            noArg.setAccessible(true);
            return createLegacyFieldRequestFactory(packetClass, noArg);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Unsupported LoginQueryRequest packet constructor layout on " + packetClass.getName(), e);
        }
    }

    private RequestPacketFactory createModernRequestFactory(final Constructor<?> ctor, final Class<?> payloadInterface) {
        Class<?> idClass = null;
        for (Method m : payloadInterface.getMethods()) {
            if (m.getParameterTypes().length == 0 && m.getReturnType() != void.class && !m.getReturnType().isPrimitive()) {
                idClass = m.getReturnType();
                break;
            }
        }
        if (idClass == null) {
            throw new IllegalStateException("Could not determine Identifier return type on " + payloadInterface.getName());
        }
        final Class<?> resolvedIdClass = idClass;

        return new RequestPacketFactory() {
            @Override
            public Object create(int transactionId, final int requestedVersion) throws Exception {
                final Object channelId = createChannelIdentifier(resolvedIdClass);
                Object payloadProxy = Proxy.newProxyInstance(
                        payloadInterface.getClassLoader(),
                        new Class<?>[]{payloadInterface},
                        new InvocationHandler() {
                            @Override
                            public Object invoke(Object proxy, Method method, Object[] args) {
                                if (method.getDeclaringClass() == Object.class) {
                                    return handleObjectMethod(proxy, method, args);
                                }
                                if (method.getParameterTypes().length == 0) {
                                    return channelId;
                                }
                                if (args != null && args.length == 1 && args[0] instanceof ByteBuf) {
                                    ((ByteBuf) args[0]).writeByte(requestedVersion);
                                    return null;
                                }
                                return null;
                            }
                        }
                );
                return ctor.newInstance(transactionId, payloadProxy);
            }
        };
    }

    private RequestPacketFactory createLegacyCtorRequestFactory(
            final Constructor<?> packetCtor,
            final Class<?> idClass,
            final Class<?> packetBufClass
    ) {
        final Constructor<?> bufCtor = findByteBufWrapperConstructor(packetBufClass);
        return new RequestPacketFactory() {
            @Override
            public Object create(int transactionId, int requestedVersion) throws Exception {
                Object channelId = createChannelIdentifier(idClass);
                Object buf = bufCtor.newInstance(Unpooled.wrappedBuffer(new byte[]{(byte) requestedVersion}));
                return packetCtor.newInstance(transactionId, channelId, buf);
            }
        };
    }

    private RequestPacketFactory createLegacyFieldRequestFactory(Class<?> packetClass, final Constructor<?> noArgCtor) {
        Field idField = null;
        Field channelField = null;
        Field payloadField = null;

        for (Field f : packetClass.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            if (f.getType() == int.class && idField == null) {
                f.setAccessible(true);
                idField = f;
            } else if (ByteBuf.class.isAssignableFrom(f.getType()) && payloadField == null) {
                f.setAccessible(true);
                payloadField = f;
            } else if (!f.getType().isPrimitive() && channelField == null) {
                f.setAccessible(true);
                channelField = f;
            }
        }

        if (idField == null || channelField == null || payloadField == null) {
            throw new IllegalStateException("Unable to locate legacy LoginQueryRequest fields on " + packetClass.getName());
        }

        final Field fId = idField;
        final Field fChannel = channelField;
        final Field fPayload = payloadField;
        final Constructor<?> bufCtor = findByteBufWrapperConstructor(payloadField.getType());

        return new RequestPacketFactory() {
            @Override
            public Object create(int transactionId, int requestedVersion) throws Exception {
                Object packet = noArgCtor.newInstance();
                fId.setInt(packet, transactionId);
                fChannel.set(packet, createChannelIdentifier(fChannel.getType()));
                fPayload.set(packet, bufCtor.newInstance(Unpooled.wrappedBuffer(new byte[]{(byte) requestedVersion})));
                return packet;
            }
        };
    }

    private static Constructor<?> findByteBufWrapperConstructor(Class<?> packetBufClass) {
        try {
            Constructor<?> ctor = packetBufClass.getConstructor(ByteBuf.class);
            ctor.setAccessible(true);
            return ctor;
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Could not find (ByteBuf) constructor on " + packetBufClass.getName(), e);
        }
    }

    private static Object handleObjectMethod(Object proxy, Method method, Object[] args) {
        String name = method.getName();
        if ("toString".equals(name)) {
            return "VelocityForwardingPayloadProxy@" + Integer.toHexString(System.identityHashCode(proxy));
        }
        if ("hashCode".equals(name)) {
            return System.identityHashCode(proxy);
        }
        if ("equals".equals(name)) {
            return proxy == (args != null && args.length == 1 ? args[0] : null);
        }
        return null;
    }

    private interface TextFactory {
        Object create(String text) throws Exception;
    }

    private interface RequestPacketFactory {
        Object create(int transactionId, int requestedVersion) throws Exception;
    }

    private static final class VelocityAnswerPayloadHandler implements InvocationHandler {
        private final byte[] payloadBytes;

        VelocityAnswerPayloadHandler(byte[] payloadBytes) {
            this.payloadBytes = payloadBytes;
        }

        byte[] getPayloadBytes() {
            return payloadBytes;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            if (method.getDeclaringClass() == Object.class) {
                return handleObjectMethod(proxy, method, args);
            }
            // write(FriendlyByteBuf) - only used if re-serialized
            if (args != null && args.length == 1 && args[0] instanceof ByteBuf && payloadBytes != null) {
                ((ByteBuf) args[0]).writeBytes(payloadBytes);
            }
            return null;
        }
    }

    private static final class HandlerMeta {
        final Field connectionField;
        final Field serverField;
        final Field gameProfileField;
        final Field stateField;
        final Field requestedUsernameField;
        final Field profilePublicKeyDataField;
        final Method disconnectMethod;
        final Class<?> textClass;
        final Method startVerificationMethod;
        final Object readyStateConstant;

        HandlerMeta(
                Field connectionField,
                Field serverField,
                Field gameProfileField,
                Field stateField,
                Field requestedUsernameField,
                Field profilePublicKeyDataField,
                Method disconnectMethod,
                Class<?> textClass,
                Method startVerificationMethod,
                Object readyStateConstant
        ) {
            this.connectionField = connectionField;
            this.serverField = serverField;
            this.gameProfileField = gameProfileField;
            this.stateField = stateField;
            this.requestedUsernameField = requestedUsernameField;
            this.profilePublicKeyDataField = profilePublicKeyDataField;
            this.disconnectMethod = disconnectMethod;
            this.textClass = textClass;
            this.startVerificationMethod = startVerificationMethod;
            this.readyStateConstant = readyStateConstant;
        }
    }

    private static final class ConnectionMeta {
        final Field addressField;
        final Method sendPacketMethod;

        ConnectionMeta(Field addressField, Method sendPacketMethod) {
            this.addressField = addressField;
            this.sendPacketMethod = sendPacketMethod;
        }
    }

    private static final class QueryResponseMeta {
        private final Method idMethod;
        private final Field idField;
        private final Method payloadMethod;
        private final Field payloadField;

        QueryResponseMeta(Method idMethod, Field idField, Method payloadMethod, Field payloadField) {
            this.idMethod = idMethod;
            this.idField = idField;
            this.payloadMethod = payloadMethod;
            this.payloadField = payloadField;
        }

        int readTransactionId(Object packet) throws Exception {
            if (idMethod != null) {
                return ((Integer) idMethod.invoke(packet)).intValue();
            }
            return idField.getInt(packet);
        }

        Object readPayloadObject(Object packet) throws Exception {
            if (payloadMethod != null) {
                return payloadMethod.invoke(packet);
            }
            return payloadField.get(packet);
        }
    }
}
