package dev.fabricmodernforwarding.mixin;

import org.spongepowered.asm.mixin.Mixin;

/**
 * Marker mixin targeting {@code ServerLoginNetworkHandler} in Yarn-mapped development environments.
 */
@Mixin(targets = "net.minecraft.server.network.ServerLoginNetworkHandler", priority = 2000)
public abstract class YarnLoginHandlerMixin {
}
