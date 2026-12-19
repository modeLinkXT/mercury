package dev.mercury.mixin;

import org.spongepowered.asm.mixin.Mixin;

/**
 * Same as {@link DhGenericObjectRendererMixin} for Distant Horizons 2.x package layout.
 */
@Mixin(targets = "com.seibel.distanthorizons.core.render.renderer.generic.GenericObjectRenderer", remap = false)
public abstract class LegacyDhGenericObjectRendererMixin {
}
