package dev.fabricmodernforwarding.config;

import dev.fabricmodernforwarding.protocol.VelocityForwardingProtocol;
import dev.fabricmodernforwarding.util.ModLogger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Self-contained TOML configuration loader and writer for Fabric Modern Forwarding.
 * Supports inline secrets and the {@code FORWARDING_SECRET} (or {@code VELOCITY_FORWARDING_SECRET})
 * environment variable.
 */
public final class ForwardingConfig {
    public static final String CONFIG_FILE_NAME = "fabric-modern-forwarding.toml";
    public static final String SECRET_ENV_VAR = "FORWARDING_SECRET";
    public static final String LEGACY_SECRET_ENV_VAR = "VELOCITY_FORWARDING_SECRET";

    public static final String DEFAULT_DISCONNECT_MESSAGE =
            "This server requires you to connect through the proxy.";
    public static final String DEFAULT_INVALID_SECRET_MESSAGE =
            "Unable to verify player details.";

    private final boolean enabled;
    private final String secret;
    private final String disconnectMessage;
    private final String invalidSecretMessage;
    private final String forwardingVersion;
    private final boolean debugLogging;
    private final byte[] resolvedSecretBytes;
    private final String secretSource;

    public ForwardingConfig(
            boolean enabled,
            String secret,
            String disconnectMessage,
            String invalidSecretMessage,
            String forwardingVersion,
            boolean debugLogging,
            byte[] resolvedSecretBytes,
            String secretSource
    ) {
        this.enabled = enabled;
        this.secret = secret == null ? "" : secret;
        this.disconnectMessage = (disconnectMessage == null || disconnectMessage.isEmpty())
                ? DEFAULT_DISCONNECT_MESSAGE : disconnectMessage;
        this.invalidSecretMessage = (invalidSecretMessage == null || invalidSecretMessage.isEmpty())
                ? DEFAULT_INVALID_SECRET_MESSAGE : invalidSecretMessage;
        this.forwardingVersion = (forwardingVersion == null || forwardingVersion.isEmpty())
                ? "auto" : forwardingVersion.trim();
        this.debugLogging = debugLogging;
        this.resolvedSecretBytes = resolvedSecretBytes == null ? new byte[0] : resolvedSecretBytes.clone();
        this.secretSource = secretSource == null ? "none" : secretSource;
    }

    public static ForwardingConfig load(Path configDir) {
        String envSecret = System.getenv(SECRET_ENV_VAR);
        if (envSecret == null || envSecret.trim().isEmpty()) {
            envSecret = System.getenv(LEGACY_SECRET_ENV_VAR);
        }
        return load(configDir, envSecret);
    }

    public static ForwardingConfig load(Path configDir, String envSecretOverride) {
        Path configFile = configDir.resolve(CONFIG_FILE_NAME);
        if (!Files.exists(configFile)) {
            writeDefaultConfig(configFile);
        }

        Map<String, String> values = new LinkedHashMap<String, String>();
        if (Files.exists(configFile)) {
            try {
                List<String> lines = Files.readAllLines(configFile, StandardCharsets.UTF_8);
                parseTomlLines(lines, values);
            } catch (IOException e) {
                ModLogger.error("Failed to read configuration file " + configFile, e);
            }
        }

        boolean enabled = parseBoolean(values.get("enabled"), true);
        String secret = values.containsKey("secret") ? values.get("secret") : "";
        String disconnectMessage = values.containsKey("disconnect-message")
                ? values.get("disconnect-message") : DEFAULT_DISCONNECT_MESSAGE;
        String invalidSecretMessage = values.containsKey("invalid-secret-message")
                ? values.get("invalid-secret-message") : DEFAULT_INVALID_SECRET_MESSAGE;
        String forwardingVersion = values.containsKey("forwarding-version")
                ? values.get("forwarding-version") : "auto";
        boolean debugLogging = parseBoolean(values.get("debug-logging"), false);

        ModLogger.setDebugEnabled(debugLogging);

        byte[] resolvedSecret = new byte[0];
        String secretSource = "none";

        if (envSecretOverride != null && !envSecretOverride.trim().isEmpty()) {
            resolvedSecret = envSecretOverride.trim().getBytes(StandardCharsets.UTF_8);
            secretSource = "environment variable " + SECRET_ENV_VAR;
        } else if (!secret.trim().isEmpty()) {
            resolvedSecret = secret.trim().getBytes(StandardCharsets.UTF_8);
            secretSource = CONFIG_FILE_NAME;
        }

        return new ForwardingConfig(
                enabled,
                secret,
                disconnectMessage,
                invalidSecretMessage,
                forwardingVersion,
                debugLogging,
                resolvedSecret,
                secretSource
        );
    }

    private static void writeDefaultConfig(Path configFile) {
        try {
            Path parent = configFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            String defaultToml =
                    "# Fabric Modern Forwarding Configuration\n"
                    + "# Documentation: See README.md for proxy setup instructions.\n"
                    + "\n"
                    + "# Enable or disable modern forwarding.\n"
                    + "enabled = true\n"
                    + "\n"
                    + "# Your proxy forwarding secret.\n"
                    + "# You can also set the FORWARDING_SECRET environment variable (takes priority).\n"
                    + "secret = \"\"\n"
                    + "\n"
                    + "# Disconnect message shown to players who try to join directly without the proxy.\n"
                    + "disconnect-message = \"This server requires you to connect through the proxy.\"\n"
                    + "\n"
                    + "# Disconnect message shown when signature verification or forwarding data fails.\n"
                    + "invalid-secret-message = \"Unable to verify player details.\"\n"
                    + "\n"
                    + "# Requested Velocity modern forwarding version: \"auto\", \"1\", \"2\", \"3\", or \"4\".\n"
                    + "# \"auto\" requests version 4 (MODERN_LAZY_SESSION), which Velocity automatically\n"
                    + "# negotiates down for older Minecraft or Velocity versions.\n"
                    + "forwarding-version = \"auto\"\n"
                    + "\n"
                    + "# Enable verbose debug logging for login handshakes.\n"
                    + "debug-logging = false\n";
            Files.write(configFile, defaultToml.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            ModLogger.error("Failed to create default configuration file at " + configFile, e);
        }
    }

    static void parseTomlLines(List<String> lines, Map<String, String> out) {
        for (String rawLine : lines) {
            String line = stripComments(rawLine).trim();
            if (line.isEmpty() || line.startsWith("[")) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = line.substring(0, eq).trim();
            String value = line.substring(eq + 1).trim();
            out.put(key, unquote(value));
        }
    }

    private static String stripComments(String line) {
        boolean inDouble = false;
        boolean inSingle = false;
        boolean escaped = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (inDouble && c == '\\') {
                escaped = true;
                continue;
            }
            if (c == '"' && !inSingle) {
                inDouble = !inDouble;
            } else if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (c == '#' && !inDouble && !inSingle) {
                return line.substring(0, i);
            }
        }
        return line;
    }

    private static String unquote(String value) {
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            String inner = value.substring(1, value.length() - 1);
            StringBuilder sb = new StringBuilder(inner.length());
            for (int i = 0; i < inner.length(); i++) {
                char c = inner.charAt(i);
                if (c == '\\' && i + 1 < inner.length()) {
                    char next = inner.charAt(++i);
                    switch (next) {
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case '\\': sb.append('\\'); break;
                        case '"': sb.append('"'); break;
                        default: sb.append('\\').append(next); break;
                    }
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }
        if (value.length() >= 2 && value.startsWith("'") && value.endsWith("'")) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static boolean parseBoolean(String value, boolean defaultValue) {
        if (value == null || value.trim().isEmpty()) {
            return defaultValue;
        }
        String lower = value.trim().toLowerCase();
        if ("true".equals(lower)) {
            return true;
        }
        if ("false".equals(lower)) {
            return false;
        }
        return defaultValue;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public String getSecret() {
        return secret;
    }

    public String getDisconnectMessage() {
        return disconnectMessage;
    }

    public String getInvalidSecretMessage() {
        return invalidSecretMessage;
    }

    public String getForwardingVersion() {
        return forwardingVersion;
    }

    public int getRequestedForwardingVersion() {
        if ("auto".equalsIgnoreCase(forwardingVersion)) {
            return VelocityForwardingProtocol.MODERN_LAZY_SESSION;
        }
        try {
            int parsed = Integer.parseInt(forwardingVersion);
            if (parsed >= VelocityForwardingProtocol.MODERN_DEFAULT
                    && parsed <= VelocityForwardingProtocol.MODERN_MAX_VERSION) {
                return parsed;
            }
        } catch (NumberFormatException ignored) {
            // Fall through to default
        }
        ModLogger.warn("Invalid forwarding-version '" + forwardingVersion + "', falling back to auto (4).");
        return VelocityForwardingProtocol.MODERN_LAZY_SESSION;
    }

    public boolean isDebugLogging() {
        return debugLogging;
    }

    public boolean hasSecret() {
        return resolvedSecretBytes.length > 0;
    }

    public byte[] getSecretBytes() {
        return resolvedSecretBytes.clone();
    }

    public String getSecretSource() {
        return secretSource;
    }
}
