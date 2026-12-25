package dev.fabricmodernforwarding;

import dev.fabricmodernforwarding.config.ForwardingConfig;
import dev.fabricmodernforwarding.util.ModLogger;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.loader.api.FabricLoader;

/**
 * Dedicated server entrypoint for Fabric Modern Forwarding.
 */
public final class FabricModernForwardingMod implements DedicatedServerModInitializer {
    @Override
    public void onInitializeServer() {
        ForwardingConfig config = ForwardingRuntime.getConfig();
        if (config == null || "uninitialized".equals(config.getSecretSource())) {
            config = ForwardingConfig.load(FabricLoader.getInstance().getConfigDir());
            ForwardingRuntime.setConfig(config);
        }

        if (!config.isEnabled()) {
            ModLogger.warn("Velocity modern forwarding is DISABLED in config/" + ForwardingConfig.CONFIG_FILE_NAME + ".");
            return;
        }

        if (!config.hasSecret()) {
            ModLogger.warn("Modern forwarding is enabled, but NO forwarding secret is configured! "
                    + "Please set 'secret' in config/" + ForwardingConfig.CONFIG_FILE_NAME
                    + " (or set environment variable " + ForwardingConfig.SECRET_ENV_VAR + "). "
                    + "All player logins will be rejected until a secret is set.");
        } else {
            ModLogger.info("Velocity modern forwarding enabled (secret loaded from " + config.getSecretSource()
                    + ", requested version=" + config.getRequestedForwardingVersion() + ").");
        }
    }
}
