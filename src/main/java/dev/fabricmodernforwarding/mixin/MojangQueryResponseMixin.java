package dev.fabricmodernforwarding.mixin;

import org.spongepowered.asm.mixin.Mixin;

/**
 * Marker mixin targeting {@code ServerboundCustomQueryAnswerPacket} in unobfuscated Minecraft
 * versions (26.1+) and Mojang-mapped development environments.
 */
@Mixin(targets = "net.minecraft.network.protocol.login.ServerboundCustomQueryAnswerPacket", priority = 2000)
public abstract class MojangQueryResponseMixin {
}
