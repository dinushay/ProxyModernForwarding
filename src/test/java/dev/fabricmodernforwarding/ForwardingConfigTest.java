package dev.fabricmodernforwarding;

import dev.fabricmodernforwarding.config.ForwardingConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ForwardingConfigTest {
    @Test
    void createsDefaultConfigWhenMissing(@TempDir Path tempDir) {
        Path configDir = tempDir.resolve("config");
        ForwardingConfig cfg = ForwardingConfig.load(configDir, null);

        assertTrue(Files.exists(configDir.resolve(ForwardingConfig.CONFIG_FILE_NAME)));
        assertTrue(cfg.isEnabled());
        assertFalse(cfg.hasSecret());
        assertEquals(4, cfg.getRequestedForwardingVersion());
        assertEquals(ForwardingConfig.DEFAULT_DISCONNECT_MESSAGE, cfg.getDisconnectMessage());
    }

    @Test
    void loadsInlineSecretAndCustomSettings(@TempDir Path tempDir) throws Exception {
        Path configDir = tempDir.resolve("config");
        Files.createDirectories(configDir);
        String toml =
                "# Comment line\n"
                + "enabled = true # inline comment\n"
                + "secret = \"my-inline-secret#withHash\"\n"
                + "disconnect-message = \"Use the proxy!\"\n"
                + "invalid-secret-message = \"Bad signature!\"\n"
                + "forwarding-version = \"1\"\n"
                + "debug-logging = true\n";
        Files.write(configDir.resolve(ForwardingConfig.CONFIG_FILE_NAME), toml.getBytes(StandardCharsets.UTF_8));

        ForwardingConfig cfg = ForwardingConfig.load(configDir, null);
        assertTrue(cfg.hasSecret());
        assertEquals("my-inline-secret#withHash", new String(cfg.getSecretBytes(), StandardCharsets.UTF_8));
        assertEquals("Use the proxy!", cfg.getDisconnectMessage());
        assertEquals("Bad signature!", cfg.getInvalidSecretMessage());
        assertEquals(1, cfg.getRequestedForwardingVersion());
        assertTrue(cfg.isDebugLogging());
    }

    @Test
    void prioritizesEnvVarOverInlineSecret(@TempDir Path tempDir) throws Exception {
        Path configDir = tempDir.resolve("config");
        Files.createDirectories(configDir);

        String toml =
                "enabled = true\n"
                + "secret = \"inline-secret-value\"\n";
        Files.write(configDir.resolve(ForwardingConfig.CONFIG_FILE_NAME), toml.getBytes(StandardCharsets.UTF_8));

        ForwardingConfig fromConfig = ForwardingConfig.load(configDir, null);
        assertEquals("inline-secret-value", new String(fromConfig.getSecretBytes(), StandardCharsets.UTF_8));

        // Environment variable wins over inline secret
        ForwardingConfig fromEnv = ForwardingConfig.load(configDir, "  env-secret-value  ");
        assertEquals("env-secret-value", new String(fromEnv.getSecretBytes(), StandardCharsets.UTF_8));
    }
}
