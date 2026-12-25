package dev.fabricmodernforwarding.patch;

import dev.fabricmodernforwarding.ForwardingRuntime;
import dev.fabricmodernforwarding.config.ForwardingConfig;
import dev.fabricmodernforwarding.util.ModLogger;
import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Dynamic Mixin configuration plugin that automatically detects the runtime Minecraft mapping
 * namespace (Intermediary for MC 1.14 - 1.21.11, Unobfuscated/Mojang for MC 26.1+, or Yarn in
 * development) and attaches version-agnostic ASM login hooks.
 */
public final class ForwardingMixinPlugin implements IMixinConfigPlugin {
    public enum MappingNamespace {
        MOJANG,
        INTERMEDIARY,
        YARN,
        UNKNOWN
    }

    private MappingNamespace detectedNamespace = MappingNamespace.UNKNOWN;

    @Override
    public void onLoad(String mixinPackage) {
        try {
            Path configDir = FabricLoader.getInstance().getConfigDir();
            ForwardingConfig loaded = ForwardingConfig.load(configDir);
            ForwardingRuntime.setConfig(loaded);
        } catch (Throwable t) {
            ModLogger.error("Failed to initialize FabricModernForwarding configuration during Mixin load", t);
        }

        ClassLoader cl = ForwardingMixinPlugin.class.getClassLoader();
        this.detectedNamespace = detectNamespace(cl);
        ModLogger.info("Fabric Modern Forwarding detected runtime mapping namespace: " + detectedNamespace);
    }

    static MappingNamespace detectNamespace(ClassLoader cl) {
        if (cl.getResource("net/minecraft/server/network/ServerLoginPacketListenerImpl.class") != null) {
            return MappingNamespace.MOJANG;
        }
        if (cl.getResource("net/minecraft/class_3248.class") != null) {
            return MappingNamespace.INTERMEDIARY;
        }
        if (cl.getResource("net/minecraft/server/network/ServerLoginNetworkHandler.class") != null) {
            return MappingNamespace.YARN;
        }
        return MappingNamespace.UNKNOWN;
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        List<String> mixins = new ArrayList<String>(2);
        ClassLoader cl = ForwardingMixinPlugin.class.getClassLoader();

        switch (detectedNamespace) {
            case MOJANG:
                mixins.add("MojangLoginHandlerMixin");
                if (cl.getResource("net/minecraft/network/protocol/login/ServerboundCustomQueryAnswerPacket.class") != null) {
                    mixins.add("MojangQueryResponseMixin");
                }
                break;
            case INTERMEDIARY:
                mixins.add("IntermediaryLoginHandlerMixin");
                if (cl.getResource("net/minecraft/class_2913.class") != null) {
                    mixins.add("IntermediaryQueryResponseMixin");
                }
                break;
            case YARN:
                mixins.add("YarnLoginHandlerMixin");
                if (cl.getResource("net/minecraft/network/packet/c2s/login/LoginQueryResponseC2SPacket.class") != null) {
                    mixins.add("YarnQueryResponseMixin");
                }
                break;
            default:
                ModLogger.error("Could not detect Minecraft login handler class! Velocity forwarding will not be active.");
                break;
        }
        return mixins;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        if (mixinClassName.endsWith("LoginHandlerMixin")) {
            int patched = LoginBytecodePatcher.patchLoginHandler(targetClass);
            if (patched < 2) {
                ModLogger.warn("Expected to patch 2 login handler methods on " + targetClassName
                        + ", but patched " + patched + ".");
            }
        } else if (mixinClassName.endsWith("QueryResponseMixin")) {
            LoginBytecodePatcher.patchQueryResponsePacket(targetClass);
        }
    }
}
