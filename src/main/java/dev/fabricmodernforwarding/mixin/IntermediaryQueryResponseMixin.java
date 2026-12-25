package dev.fabricmodernforwarding.mixin;

import org.spongepowered.asm.mixin.Mixin;

/**
 * Marker mixin targeting {@code LoginQueryResponseC2SPacket} in intermediary-mapped Minecraft
 * versions (1.14.4 through 1.21.11). On 1.20.2+, {@link ForwardingMixinPlugin#postApply} patches
 * {@code readPayload} to preserve Velocity forwarding bytes without requiring Fabric API.
 */
@Mixin(targets = "net.minecraft.class_2913", priority = 2000)
public abstract class IntermediaryQueryResponseMixin {
}
