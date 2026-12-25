package dev.fabricmodernforwarding.mixin;

import org.spongepowered.asm.mixin.Mixin;

/**
 * Marker mixin targeting {@code ServerLoginNetworkHandler} in intermediary-mapped Minecraft
 * versions (1.14.4 through 1.21.11). Actual hooks are injected in {@link ForwardingMixinPlugin#postApply}.
 */
@Mixin(targets = "net.minecraft.class_3248", priority = 2000)
public abstract class IntermediaryLoginHandlerMixin {
}
