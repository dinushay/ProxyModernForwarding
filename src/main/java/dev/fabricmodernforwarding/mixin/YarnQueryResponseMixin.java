package dev.fabricmodernforwarding.mixin;

import org.spongepowered.asm.mixin.Mixin;

/**
 * Marker mixin targeting {@code LoginQueryResponseC2SPacket} in Yarn-mapped development environments.
 */
@Mixin(targets = "net.minecraft.network.packet.c2s.login.LoginQueryResponseC2SPacket", priority = 2000)
public abstract class YarnQueryResponseMixin {
}
