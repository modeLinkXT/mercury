package dev.mercury.mixin;

import org.spongepowered.asm.mixin.Mixin;

/**
 * Marker mixin for Minecraft 26.3 {@code GlCommandEncoder}.
 * Actual removal of the stray {@code GlStateManager._glReadBuffer(0)} depth-copy call (fixed by Mojang in 26.4)
 * is performed in {@link MercuryMixinPlugin#preApply} when WineMetalGL is active.
 */
@Mixin(targets = "com.mojang.renderpearl.backend.opengl.GlCommandEncoder", remap = false)
public abstract class RenderPearlGlCommandEncoderMixin {
}
