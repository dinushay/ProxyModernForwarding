package dev.fabricmodernforwarding.mixin;

import org.spongepowered.asm.mixin.Mixin;

/**
 * Marker mixin targeting {@code ServerLoginPacketListenerImpl} in unobfuscated Minecraft
 * versions (26.1+) and Mojang-mapped development environments.
 */
@Mixin(targets = "net.minecraft.server.network.ServerLoginPacketListenerImpl", priority = 2000)
public abstract class MojangLoginHandlerMixin {
}
