package dev.fabricmodernforwarding;

import dev.fabricmodernforwarding.adapter.MinecraftLoginAdapter;
import dev.fabricmodernforwarding.config.ForwardingConfig;
import dev.fabricmodernforwarding.protocol.VelocityForwardingProtocol;
import dev.fabricmodernforwarding.protocol.VelocityForwardingProtocol.ForwardedPlayerData;
import dev.fabricmodernforwarding.protocol.VelocityForwardingProtocol.ForwardingException;
import dev.fabricmodernforwarding.util.ModLogger;
import io.netty.buffer.ByteBuf;

import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Runtime entry point called by bytecode hooks injected into Minecraft's login handler and
 * login custom query answer packet.
 */
public final class ForwardingRuntime {
    private static final long QUERY_EXPIRY_MILLIS = 60_000L;

    private static volatile ForwardingConfig config = new ForwardingConfig(
            true,
            "",
            ForwardingConfig.DEFAULT_DISCONNECT_MESSAGE,
            ForwardingConfig.DEFAULT_INVALID_SECRET_MESSAGE,
            "auto",
            false,
            new byte[0],
            "uninitialized"
    );

    private static volatile MinecraftLoginAdapter adapter = new MinecraftLoginAdapter();

    private static final Map<Object, Integer> PENDING_HANDLER_QUERIES =
            Collections.synchronizedMap(new WeakHashMap<Object, Integer>());
    private static final ConcurrentHashMap<Integer, Long> PENDING_QUERY_IDS =
            new ConcurrentHashMap<Integer, Long>();

    private ForwardingRuntime() {
    }

    public static void setConfig(ForwardingConfig newConfig) {
        if (newConfig != null) {
            config = newConfig;
            ModLogger.setDebugEnabled(newConfig.isDebugLogging());
        }
    }

    public static ForwardingConfig getConfig() {
        return config;
    }

    public static void setAdapter(MinecraftLoginAdapter newAdapter) {
        if (newAdapter != null) {
            adapter = newAdapter;
        }
    }

    public static void clearPendingState() {
        PENDING_HANDLER_QUERIES.clear();
        PENDING_QUERY_IDS.clear();
    }

    /**
     * Hooked at the start of {@code ServerLoginPacketListenerImpl.handleHello} /
     * {@code ServerLoginNetworkHandler.onHello}.
     *
     * @return {@code true} to cancel vanilla {@code handleHello} while waiting for Velocity's response;
     *         {@code false} to let vanilla proceed unchanged.
     */
    public static boolean onHello(Object loginHandler, Object helloPacket) {
        ForwardingConfig currentConfig = config;
        if (!currentConfig.isEnabled()) {
            return false;
        }

        if (!currentConfig.hasSecret()) {
            ModLogger.error("Rejected incoming login because no forwarding secret is configured! "
                    + "Set 'secret' in config/" + ForwardingConfig.CONFIG_FILE_NAME
                    + " or set the " + ForwardingConfig.SECRET_ENV_VAR + " environment variable.");
            adapter.safeDisconnect(loginHandler, "Server forwarding secret is not configured.");
            return true;
        }

        pruneExpiredQueries();

        int queryId = allocateUniqueQueryId();
        Integer previous = PENDING_HANDLER_QUERIES.put(loginHandler, Integer.valueOf(queryId));
        if (previous != null) {
            PENDING_QUERY_IDS.remove(previous);
        }

        int requestedVersion = currentConfig.getRequestedForwardingVersion();
        try {
            adapter.sendForwardingQuery(loginHandler, queryId, requestedVersion);
            ModLogger.debug("Sent Velocity player_info login query (id=" + queryId
                    + ", requestedVersion=" + requestedVersion + ").");
            return true;
        } catch (Throwable t) {
            PENDING_HANDLER_QUERIES.remove(loginHandler);
            PENDING_QUERY_IDS.remove(Integer.valueOf(queryId));
            ModLogger.error("Failed to send Velocity modern forwarding query packet", t);
            adapter.safeDisconnect(loginHandler, currentConfig.getInvalidSecretMessage());
            return true;
        }
    }

    /**
     * Hooked at the start of {@code ServerboundCustomQueryAnswerPacket.readPayload(int, FriendlyByteBuf)}
     * on Minecraft 1.20.2 through 26.4+.
     *
     * <p>Only intercepts packets whose {@code transactionId} matches an active Velocity forwarding
     * query sent by this mod; all other login queries (such as Fabric API's login networking) are
     * left completely untouched.</p>
     */
    public static Object tryReadVelocityPayload(int transactionId, Object rawBuf, Class<?> payloadInterface) {
        ForwardingConfig currentConfig = config;
        if (!currentConfig.isEnabled() || !PENDING_QUERY_IDS.containsKey(Integer.valueOf(transactionId))) {
            return null;
        }

        if (!(rawBuf instanceof ByteBuf)) {
            throw new IllegalStateException("Expected Netty ByteBuf in readPayload, got: "
                    + (rawBuf == null ? "null" : rawBuf.getClass().getName()));
        }

        ByteBuf buf = (ByteBuf) rawBuf;
        boolean hasPayload = buf.readBoolean();
        if (!hasPayload) {
            // Return non-null proxy carrying null bytes so we do NOT fall through after consuming the boolean byte
            return adapter.createAnswerPayloadProxy(payloadInterface, null);
        }

        int readable = buf.readableBytes();
        if (readable < 0 || readable > VelocityForwardingProtocol.MAX_PAYLOAD_SIZE) {
            throw new IllegalArgumentException(
                    "Velocity forwarding payload may not be larger than "
                            + VelocityForwardingProtocol.MAX_PAYLOAD_SIZE + " bytes (got " + readable + ")");
        }

        byte[] payloadBytes = new byte[readable];
        buf.readBytes(payloadBytes);
        return adapter.createAnswerPayloadProxy(payloadInterface, payloadBytes);
    }

    /**
     * Hooked at the start of {@code ServerLoginPacketListenerImpl.handleCustomQueryPacket} /
     * {@code ServerLoginNetworkHandler.onQueryResponse}.
     *
     * @return {@code true} if the response belonged to our Velocity query and was handled;
     *         {@code false} if it belongs to another mod or vanilla.
     */
    public static boolean onQueryResponse(Object loginHandler, Object responsePacket) {
        ForwardingConfig currentConfig = config;
        if (!currentConfig.isEnabled()) {
            return false;
        }

        Integer expectedId = PENDING_HANDLER_QUERIES.get(loginHandler);
        if (expectedId == null) {
            return false;
        }

        int actualId;
        try {
            actualId = adapter.getQueryResponseId(responsePacket);
        } catch (Throwable t) {
            ModLogger.error("Failed to inspect login query response transaction ID", t);
            return false;
        }

        if (actualId != expectedId.intValue()) {
            // Belongs to another mod (e.g. Fabric API ServerLoginNetworking)
            return false;
        }

        PENDING_HANDLER_QUERIES.remove(loginHandler);
        PENDING_QUERY_IDS.remove(expectedId);

        byte[] payloadBytes;
        try {
            payloadBytes = adapter.getQueryResponseBytes(responsePacket);
        } catch (Throwable t) {
            ModLogger.error("Failed to extract Velocity forwarding payload bytes", t);
            adapter.safeDisconnect(loginHandler, currentConfig.getInvalidSecretMessage());
            return true;
        }

        if (payloadBytes == null) {
            ModLogger.debug("Client did not understand velocity:player_info query (direct connection without Velocity).");
            adapter.safeDisconnect(loginHandler, currentConfig.getDisconnectMessage());
            return true;
        }

        ForwardedPlayerData forwardedData;
        try {
            forwardedData = VelocityForwardingProtocol.parseForwardingData(payloadBytes, currentConfig.getSecretBytes());
        } catch (ForwardingException e) {
            ModLogger.warn("Rejected Velocity modern forwarding response: " + e.getMessage());
            adapter.safeDisconnect(loginHandler, currentConfig.getInvalidSecretMessage());
            return true;
        } catch (Throwable t) {
            ModLogger.error("Unexpected error while verifying Velocity forwarding payload", t);
            adapter.safeDisconnect(loginHandler, currentConfig.getInvalidSecretMessage());
            return true;
        }

        try {
            adapter.completeForwardedLogin(loginHandler, forwardedData);
        } catch (Throwable t) {
            ModLogger.error("Failed to complete forwarded login for " + forwardedData.getUsername(), t);
            adapter.safeDisconnect(loginHandler, currentConfig.getInvalidSecretMessage());
        }
        return true;
    }

    private static int allocateUniqueQueryId() {
        long now = System.currentTimeMillis();
        for (int attempt = 0; attempt < 32; attempt++) {
            int candidate = ThreadLocalRandom.current().nextInt();
            if (candidate != 0 && PENDING_QUERY_IDS.putIfAbsent(Integer.valueOf(candidate), Long.valueOf(now)) == null) {
                return candidate;
            }
        }
        // Deterministic fallback in the impossible case of 32 consecutive collisions
        int fallback = (int) (System.nanoTime() ^ 0x5A5A5A5AL);
        if (fallback == 0) {
            fallback = 1;
        }
        PENDING_QUERY_IDS.put(Integer.valueOf(fallback), Long.valueOf(now));
        return fallback;
    }

    private static void pruneExpiredQueries() {
        if (PENDING_QUERY_IDS.size() < 64) {
            return;
        }
        long cutoff = System.currentTimeMillis() - QUERY_EXPIRY_MILLIS;
        Iterator<Map.Entry<Integer, Long>> it = PENDING_QUERY_IDS.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Integer, Long> entry = it.next();
            if (entry.getValue().longValue() < cutoff) {
                it.remove();
            }
        }
    }
}
