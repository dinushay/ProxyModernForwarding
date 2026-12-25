package dev.fabricmodernforwarding.protocol;

import com.google.common.net.InetAddresses;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * Self-contained implementation of Velocity's Modern Player Information Forwarding protocol
 * supporting all modern forwarding protocol versions (1, 2, 3, and 4).
 */
public final class VelocityForwardingProtocol {
    public static final String CHANNEL_NAMESPACE = "velocity";
    public static final String CHANNEL_PATH = "player_info";
    public static final String CHANNEL_ID = CHANNEL_NAMESPACE + ":" + CHANNEL_PATH;

    public static final int MODERN_DEFAULT = 1;
    public static final int MODERN_WITH_KEY = 2;
    public static final int MODERN_WITH_KEY_V2 = 3;
    public static final int MODERN_LAZY_SESSION = 4;
    public static final int MODERN_MAX_VERSION = MODERN_LAZY_SESSION;

    public static final int MAX_PAYLOAD_SIZE = 1048576;
    public static final int SIGNATURE_LENGTH = 32;
    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private static final int MAX_STRING_LENGTH = 32767;
    private static final int MAX_USERNAME_LENGTH = 16;
    private static final int MAX_PROPERTIES = 64;
    private static final int MAX_PUBLIC_KEY_BYTES = 512;
    private static final int MAX_KEY_SIGNATURE_BYTES = 4096;

    private VelocityForwardingProtocol() {
    }

    /**
     * Verifies the leading 32-byte HMAC-SHA256 signature against the remaining payload bytes
     * using constant-time comparison.
     */
    public static boolean verifyIntegrity(byte[] payload, byte[] secret) {
        if (payload == null || secret == null || secret.length == 0 || payload.length <= SIGNATURE_LENGTH) {
            return false;
        }
        byte[] expectedSignature = computeHmac(payload, SIGNATURE_LENGTH, payload.length - SIGNATURE_LENGTH, secret);
        byte[] actualSignature = Arrays.copyOfRange(payload, 0, SIGNATURE_LENGTH);
        return MessageDigest.isEqual(actualSignature, expectedSignature);
    }

    /**
     * Computes an HMAC-SHA256 signature over a slice of bytes.
     */
    public static byte[] computeHmac(byte[] data, int offset, int length, byte[] secret) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret, HMAC_ALGORITHM));
            mac.update(data, offset, length);
            return mac.doFinal();
        } catch (InvalidKeyException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Unable to compute HMAC-SHA256 signature", e);
        }
    }

    /**
     * Verifies and parses a complete Velocity {@code velocity:player_info} response payload.
     */
    public static ForwardedPlayerData parseForwardingData(byte[] payload, byte[] secret) throws ForwardingException {
        if (payload == null || payload.length <= SIGNATURE_LENGTH) {
            throw new ForwardingException("Forwarding payload is missing or truncated");
        }
        if (payload.length > MAX_PAYLOAD_SIZE) {
            throw new ForwardingException("Forwarding payload exceeds maximum allowed size");
        }
        if (!verifyIntegrity(payload, secret)) {
            throw new ForwardingException("HMAC-SHA256 signature verification failed");
        }

        ByteReader reader = new ByteReader(payload, SIGNATURE_LENGTH, payload.length);

        int version = reader.readVarInt();
        if (version < MODERN_DEFAULT || version > MODERN_MAX_VERSION) {
            throw new ForwardingException("Unsupported Velocity forwarding version: " + version);
        }

        String rawAddress = reader.readString(MAX_STRING_LENGTH);
        InetAddress address = parseAddress(rawAddress);

        UUID uuid = reader.readUuid();
        String username = reader.readString(MAX_USERNAME_LENGTH);
        if (username.isEmpty()) {
            throw new ForwardingException("Forwarded username is empty");
        }

        int propertyCount = reader.readVarInt();
        if (propertyCount < 0 || propertyCount > MAX_PROPERTIES) {
            throw new ForwardingException("Invalid profile property count: " + propertyCount);
        }

        List<ProfileProperty> properties = new ArrayList<ProfileProperty>(propertyCount);
        for (int i = 0; i < propertyCount; i++) {
            String name = reader.readString(MAX_STRING_LENGTH);
            String value = reader.readString(MAX_STRING_LENGTH);
            boolean hasSignature = reader.readBoolean();
            String signature = hasSignature ? reader.readString(MAX_STRING_LENGTH) : null;
            properties.add(new ProfileProperty(name, value, signature));
        }

        PlayerKeyData playerKey = null;
        if (version == MODERN_WITH_KEY || version == MODERN_WITH_KEY_V2) {
            long expiresAt = reader.readLong();
            byte[] publicKey = reader.readByteArray(MAX_PUBLIC_KEY_BYTES);
            byte[] keySignature = reader.readByteArray(MAX_KEY_SIGNATURE_BYTES);
            UUID signerUuid = null;
            if (version == MODERN_WITH_KEY_V2) {
                boolean hasSignerUuid = reader.readBoolean();
                if (hasSignerUuid) {
                    signerUuid = reader.readUuid();
                }
            }
            playerKey = new PlayerKeyData(expiresAt, publicKey, keySignature, signerUuid);
        }

        return new ForwardedPlayerData(version, address, uuid, username, properties, playerKey);
    }

    private static InetAddress parseAddress(String rawAddress) throws ForwardingException {
        if (rawAddress == null || rawAddress.isEmpty()) {
            throw new ForwardingException("Forwarded IP address is empty");
        }
        String sanitized = rawAddress.trim();
        // Strip IPv6 brackets if present
        if (sanitized.startsWith("[") && sanitized.endsWith("]") && sanitized.length() > 2) {
            sanitized = sanitized.substring(1, sanitized.length() - 1);
        }
        // Strip IPv6 zone identifier (e.g. fe80::1%eth0) because InetAddresses.forString rejects it
        int percentIdx = sanitized.indexOf('%');
        if (percentIdx > 0) {
            sanitized = sanitized.substring(0, percentIdx);
        }
        try {
            return InetAddresses.forString(sanitized);
        } catch (IllegalArgumentException e) {
            throw new ForwardingException("Invalid forwarded IP address: " + rawAddress, e);
        }
    }

    /**
     * Minimal, allocation-safe binary reader matching Minecraft's FriendlyByteBuf/PacketByteBuf wire encoding.
     */
    private static final class ByteReader {
        private final byte[] data;
        private final int end;
        private int pos;

        ByteReader(byte[] data, int start, int end) {
            this.data = data;
            this.pos = start;
            this.end = end;
        }

        private void ensureReadable(int bytes) throws ForwardingException {
            if (bytes < 0 || pos + bytes > end) {
                throw new ForwardingException("Unexpected end of Velocity forwarding payload");
            }
        }

        boolean readBoolean() throws ForwardingException {
            ensureReadable(1);
            return data[pos++] != 0;
        }

        int readVarInt() throws ForwardingException {
            int value = 0;
            int shift = 0;
            while (true) {
                ensureReadable(1);
                byte b = data[pos++];
                value |= (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    return value;
                }
                shift += 7;
                if (shift >= 35) {
                    throw new ForwardingException("VarInt is too large");
                }
            }
        }

        long readLong() throws ForwardingException {
            ensureReadable(8);
            long result = 0L;
            for (int i = 0; i < 8; i++) {
                result = (result << 8) | (data[pos++] & 0xFFL);
            }
            return result;
        }

        UUID readUuid() throws ForwardingException {
            long mostSigBits = readLong();
            long leastSigBits = readLong();
            return new UUID(mostSigBits, leastSigBits);
        }

        byte[] readByteArray(int maxLength) throws ForwardingException {
            int length = readVarInt();
            if (length < 0 || length > maxLength) {
                throw new ForwardingException("Byte array length out of bounds: " + length);
            }
            ensureReadable(length);
            byte[] copy = Arrays.copyOfRange(data, pos, pos + length);
            pos += length;
            return copy;
        }

        String readString(int maxCharLength) throws ForwardingException {
            int byteLength = readVarInt();
            int maxByteLength = maxCharLength * 4;
            if (byteLength < 0 || byteLength > maxByteLength) {
                throw new ForwardingException("String byte length out of bounds: " + byteLength);
            }
            ensureReadable(byteLength);
            String str = new String(data, pos, byteLength, StandardCharsets.UTF_8);
            pos += byteLength;
            if (str.length() > maxCharLength) {
                throw new ForwardingException("String character length exceeds limit: " + str.length());
            }
            return str;
        }
    }

    public static final class ForwardedPlayerData {
        private final int protocolVersion;
        private final InetAddress address;
        private final UUID uuid;
        private final String username;
        private final List<ProfileProperty> properties;
        private final PlayerKeyData playerKey;

        public ForwardedPlayerData(
                int protocolVersion,
                InetAddress address,
                UUID uuid,
                String username,
                List<ProfileProperty> properties,
                PlayerKeyData playerKey
        ) {
            this.protocolVersion = protocolVersion;
            this.address = address;
            this.uuid = uuid;
            this.username = username;
            this.properties = Collections.unmodifiableList(new ArrayList<ProfileProperty>(properties));
            this.playerKey = playerKey;
        }

        public int getProtocolVersion() {
            return protocolVersion;
        }

        public InetAddress getAddress() {
            return address;
        }

        public UUID getUuid() {
            return uuid;
        }

        public String getUsername() {
            return username;
        }

        public List<ProfileProperty> getProperties() {
            return properties;
        }

        public PlayerKeyData getPlayerKey() {
            return playerKey;
        }
    }

    public static final class ProfileProperty {
        private final String name;
        private final String value;
        private final String signature;

        public ProfileProperty(String name, String value, String signature) {
            this.name = name;
            this.value = value;
            this.signature = signature;
        }

        public String getName() {
            return name;
        }

        public String getValue() {
            return value;
        }

        public String getSignature() {
            return signature;
        }
    }

    public static final class PlayerKeyData {
        private final long expiresAtMillis;
        private final byte[] publicKeyBytes;
        private final byte[] signatureBytes;
        private final UUID signerUuid;

        public PlayerKeyData(long expiresAtMillis, byte[] publicKeyBytes, byte[] signatureBytes, UUID signerUuid) {
            this.expiresAtMillis = expiresAtMillis;
            this.publicKeyBytes = publicKeyBytes.clone();
            this.signatureBytes = signatureBytes.clone();
            this.signerUuid = signerUuid;
        }

        public long getExpiresAtMillis() {
            return expiresAtMillis;
        }

        public byte[] getPublicKeyBytes() {
            return publicKeyBytes.clone();
        }

        public byte[] getSignatureBytes() {
            return signatureBytes.clone();
        }

        public UUID getSignerUuid() {
            return signerUuid;
        }
    }

    public static final class ForwardingException extends Exception {
        public ForwardingException(String message) {
            super(message);
        }

        public ForwardingException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
