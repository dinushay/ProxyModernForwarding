package dev.fabricmodernforwarding;

import dev.fabricmodernforwarding.protocol.VelocityForwardingProtocol;
import dev.fabricmodernforwarding.protocol.VelocityForwardingProtocol.ForwardedPlayerData;
import dev.fabricmodernforwarding.protocol.VelocityForwardingProtocol.ForwardingException;
import dev.fabricmodernforwarding.protocol.VelocityForwardingProtocol.ProfileProperty;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class VelocityForwardingProtocolTest {
    private static final byte[] SECRET = "super-secret-velocity-key-2026".getBytes(StandardCharsets.UTF_8);

    @Test
    void parsesVersion1ModernDefault() throws Exception {
        UUID uuid = UUID.fromString("12345678-1234-5678-9abc-def012345678");
        List<ProfileProperty> props = Arrays.asList(
                new ProfileProperty("textures", "base64TextureValue", "sig123"),
                new ProfileProperty("custom", "unsignedValue", null)
        );
        byte[] payload = buildSignedPayload(
                SECRET, VelocityForwardingProtocol.MODERN_DEFAULT, "203.0.113.42", uuid, "Notch", props, null, null, null, null);

        ForwardedPlayerData parsed = VelocityForwardingProtocol.parseForwardingData(payload, SECRET);
        assertEquals(1, parsed.getProtocolVersion());
        assertEquals("203.0.113.42", parsed.getAddress().getHostAddress());
        assertEquals(uuid, parsed.getUuid());
        assertEquals("Notch", parsed.getUsername());
        assertEquals(2, parsed.getProperties().size());
        assertEquals("textures", parsed.getProperties().get(0).getName());
        assertEquals("base64TextureValue", parsed.getProperties().get(0).getValue());
        assertEquals("sig123", parsed.getProperties().get(0).getSignature());
        assertNull(parsed.getProperties().get(1).getSignature());
        assertNull(parsed.getPlayerKey());
    }

    @Test
    void parsesVersion2WithKey() throws Exception {
        UUID uuid = UUID.randomUUID();
        byte[] pubKey = new byte[]{1, 2, 3, 4, 5, 6, 7, 8};
        byte[] keySig = new byte[]{9, 10, 11, 12};
        long expiresAt = 1798761600000L;

        byte[] payload = buildSignedPayload(
                SECRET, VelocityForwardingProtocol.MODERN_WITH_KEY, "198.51.100.7", uuid, "Alex",
                Collections.<ProfileProperty>emptyList(), expiresAt, pubKey, keySig, null);

        ForwardedPlayerData parsed = VelocityForwardingProtocol.parseForwardingData(payload, SECRET);
        assertEquals(2, parsed.getProtocolVersion());
        assertNotNull(parsed.getPlayerKey());
        assertEquals(expiresAt, parsed.getPlayerKey().getExpiresAtMillis());
        assertArrayEquals(pubKey, parsed.getPlayerKey().getPublicKeyBytes());
        assertArrayEquals(keySig, parsed.getPlayerKey().getSignatureBytes());
        assertNull(parsed.getPlayerKey().getSignerUuid());
    }

    @Test
    void parsesVersion3WithKeyAndSignerUuid() throws Exception {
        UUID uuid = UUID.randomUUID();
        UUID signerUuid = UUID.randomUUID();
        byte[] pubKey = new byte[]{10, 20, 30, 40};
        byte[] keySig = new byte[]{50, 60, 70};
        long expiresAt = 1800000000000L;

        byte[] payload = buildSignedPayload(
                SECRET, VelocityForwardingProtocol.MODERN_WITH_KEY_V2, "10.0.0.5", uuid, "Steve",
                Collections.<ProfileProperty>emptyList(), expiresAt, pubKey, keySig, signerUuid);

        ForwardedPlayerData parsed = VelocityForwardingProtocol.parseForwardingData(payload, SECRET);
        assertEquals(3, parsed.getProtocolVersion());
        assertNotNull(parsed.getPlayerKey());
        assertEquals(signerUuid, parsed.getPlayerKey().getSignerUuid());
    }

    @Test
    void parsesVersion4LazySessionWithIpv6AndScopedIpv6() throws Exception {
        UUID uuid = UUID.randomUUID();
        byte[] ipv6Payload = buildSignedPayload(
                SECRET, VelocityForwardingProtocol.MODERN_LAZY_SESSION, "[2001:db8::1]", uuid, "Ipv6User",
                Collections.<ProfileProperty>emptyList(), null, null, null, null);
        ForwardedPlayerData parsedIpv6 = VelocityForwardingProtocol.parseForwardingData(ipv6Payload, SECRET);
        assertEquals(4, parsedIpv6.getProtocolVersion());
        assertEquals("2001:db8:0:0:0:0:0:1", parsedIpv6.getAddress().getHostAddress());

        byte[] scopedPayload = buildSignedPayload(
                SECRET, VelocityForwardingProtocol.MODERN_LAZY_SESSION, "fe80::1%eth0", uuid, "ScopedUser",
                Collections.<ProfileProperty>emptyList(), null, null, null, null);
        ForwardedPlayerData parsedScoped = VelocityForwardingProtocol.parseForwardingData(scopedPayload, SECRET);
        assertEquals("fe80:0:0:0:0:0:0:1", parsedScoped.getAddress().getHostAddress());
    }

    @Test
    void rejectsTamperedPayloadOrWrongSecret() throws Exception {
        UUID uuid = UUID.randomUUID();
        byte[] payload = buildSignedPayload(
                SECRET, VelocityForwardingProtocol.MODERN_LAZY_SESSION, "127.0.0.1", uuid, "Player1",
                Collections.<ProfileProperty>emptyList(), null, null, null, null);

        // Wrong secret
        assertThrows(ForwardingException.class, () ->
                VelocityForwardingProtocol.parseForwardingData(payload, "wrong-secret".getBytes(StandardCharsets.UTF_8)));

        // Flip 1 bit in signature
        byte[] badSig = payload.clone();
        badSig[0] ^= 0x01;
        assertThrows(ForwardingException.class, () ->
                VelocityForwardingProtocol.parseForwardingData(badSig, SECRET));

        // Flip 1 bit in body
        byte[] badBody = payload.clone();
        badBody[badBody.length - 1] ^= 0x01;
        assertThrows(ForwardingException.class, () ->
                VelocityForwardingProtocol.parseForwardingData(badBody, SECRET));
    }

    @Test
    void rejectsUnsupportedVersionAndMalformedData() {
        UUID uuid = UUID.randomUUID();
        byte[] v5 = buildSignedPayload(
                SECRET, 5, "127.0.0.1", uuid, "Player1",
                Collections.<ProfileProperty>emptyList(), null, null, null, null);
        assertThrows(ForwardingException.class, () ->
                VelocityForwardingProtocol.parseForwardingData(v5, SECRET));

        byte[] badIp = buildSignedPayload(
                SECRET, 4, "not-an-ip.example.com", uuid, "Player1",
                Collections.<ProfileProperty>emptyList(), null, null, null, null);
        assertThrows(ForwardingException.class, () ->
                VelocityForwardingProtocol.parseForwardingData(badIp, SECRET));

        assertThrows(ForwardingException.class, () ->
                VelocityForwardingProtocol.parseForwardingData(new byte[16], SECRET));
    }

    static byte[] buildSignedPayload(
            byte[] secret,
            int version,
            String address,
            UUID uuid,
            String username,
            List<ProfileProperty> properties,
            Long expiresAt,
            byte[] publicKey,
            byte[] keySig,
            UUID signerUuid
    ) {
        ByteBuf body = Unpooled.buffer();
        try {
            writeVarInt(body, version);
            writeString(body, address);
            body.writeLong(uuid.getMostSignificantBits());
            body.writeLong(uuid.getLeastSignificantBits());
            writeString(body, username);
            writeVarInt(body, properties.size());
            for (ProfileProperty p : properties) {
                writeString(body, p.getName());
                writeString(body, p.getValue());
                if (p.getSignature() != null) {
                    body.writeBoolean(true);
                    writeString(body, p.getSignature());
                } else {
                    body.writeBoolean(false);
                }
            }
            if (version == 2 || version == 3) {
                body.writeLong(expiresAt != null ? expiresAt.longValue() : 0L);
                writeByteArray(body, publicKey != null ? publicKey : new byte[0]);
                writeByteArray(body, keySig != null ? keySig : new byte[0]);
                if (version == 3) {
                    if (signerUuid != null) {
                        body.writeBoolean(true);
                        body.writeLong(signerUuid.getMostSignificantBits());
                        body.writeLong(signerUuid.getLeastSignificantBits());
                    } else {
                        body.writeBoolean(false);
                    }
                }
            }

            byte[] bodyBytes = new byte[body.readableBytes()];
            body.readBytes(bodyBytes);
            byte[] sig = VelocityForwardingProtocol.computeHmac(bodyBytes, 0, bodyBytes.length, secret);
            byte[] full = new byte[sig.length + bodyBytes.length];
            System.arraycopy(sig, 0, full, 0, sig.length);
            System.arraycopy(bodyBytes, 0, full, sig.length, bodyBytes.length);
            return full;
        } finally {
            body.release();
        }
    }

    private static void writeVarInt(ByteBuf buf, int value) {
        int v = value;
        while ((v & ~0x7F) != 0) {
            buf.writeByte((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        buf.writeByte(v);
    }

    private static void writeString(ByteBuf buf, String str) {
        byte[] bytes = str.getBytes(StandardCharsets.UTF_8);
        writeVarInt(buf, bytes.length);
        buf.writeBytes(bytes);
    }

    private static void writeByteArray(ByteBuf buf, byte[] bytes) {
        writeVarInt(buf, bytes.length);
        buf.writeBytes(bytes);
    }
}
