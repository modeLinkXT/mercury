package dev.mercury.mixin;

import org.spongepowered.asm.mixin.Mixin;

/**
 * Marker mixin for Distant Horizons 3.x {@code GlGenericObjectRenderer}.
 * Actual {@code EPlatform.MACOS -> WINDOWS} rewrite is performed in {@link MercuryMixinPlugin#preApply}
 * when WineMetalGL is active, so DH creates its cloud/beacon shaders instead of disabling generic rendering.
 */
@Mixin(targets = "com.seibel.distanthorizons.common.render.openGl.generic.GlGenericObjectRenderer", remap = false)
public abstract class DhGenericObjectRendererMixin {
}
