package dev.mercury.mixin;

import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.service.MixinService;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Conditionally applies Mercury's compatibility mixins only on Apple Silicon Macs
 * when their target classes are present on the classpath:
 * <ul>
 *   <li>Iris / Oculus {@code StandardMacros}: report {@code MC_OS_WINDOWS} to shader packs</li>
 *   <li>Distant Horizons {@code (Gl)GenericObjectRenderer}: treat OpenGL 4.6 as Windows instead of macOS</li>
 *   <li>Minecraft 26.3 {@code GlCommandEncoder}: remove stray {@code _glReadBuffer(0)} on depth copies</li>
 * </ul>
 */
public final class MercuryMixinPlugin implements IMixinConfigPlugin {
    private static final int OPCODE_ICONST_0 = 3;
    private static final int OPCODE_GETSTATIC = 178;
    private static final int OPCODE_INVOKESTATIC = 184;

    private static final AtomicBoolean LOGGED_IRIS = new AtomicBoolean(false);
    private static final AtomicBoolean LOGGED_DH = new AtomicBoolean(false);
    private static final AtomicBoolean LOGGED_READ_BUFFER = new AtomicBoolean(false);

    @Override
    public void onLoad(String mixinPackage) {
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (!isAppleSiliconMac() || isGloballyDisabled()) {
            return false;
        }
        if ((isIrisMixin(mixinClassName) || isDhMixin(mixinClassName)) && isKeepMacOs()) {
            return false;
        }
        try {
            return MixinService.getService().getBytecodeProvider().getClassNode(targetClassName) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        if (!isWineMetalGlActive() || isGloballyDisabled() || targetClass == null || targetClass.methods == null) {
            return;
        }
        if (isDhMixin(mixinClassName)) {
            if (!isKeepMacOs() && rewriteDhPlatformChecks(targetClass) > 0 && LOGGED_DH.compareAndSet(false, true)) {
                log("[Mercury] Enabling Distant Horizons generic rendering on macOS (OpenGL 4.6 over Metal).");
            }
        } else if (isReadBufferMixin(mixinClassName)) {
            if (removeGlReadBufferNone(targetClass) && LOGGED_READ_BUFFER.compareAndSet(false, true)) {
                log("[Mercury] Patching Minecraft 26.3 depth-copy glReadBuffer(GL_NONE) bug.");
            }
        }
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        if (isIrisMixin(mixinClassName) && isWineMetalGlActive() && !isGloballyDisabled() && !isKeepMacOs()
            && LOGGED_IRIS.compareAndSet(false, true)) {
            log("[Mercury] Reporting MC_OS_WINDOWS to shader packs (OpenGL 4.6 over Metal).");
        }
    }

    /**
     * Rewrites {@code GETSTATIC com/seibel/distanthorizons/.../EPlatform.MACOS} to {@code WINDOWS}
     * inside Distant Horizons' generic object renderer so it builds its cloud/beacon shaders under OpenGL 4.6.
     */
    static int rewriteDhPlatformChecks(ClassNode targetClass) {
        int patched = 0;
        for (MethodNode method : targetClass.methods) {
            if (method == null || method.instructions == null) {
                continue;
            }
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn.getOpcode() == OPCODE_GETSTATIC && insn instanceof FieldInsnNode) {
                    FieldInsnNode field = (FieldInsnNode) insn;
                    if (field.owner != null
                        && field.owner.startsWith("com/seibel/distanthorizons/")
                        && "MACOS".equals(field.name)
                        && field.desc != null
                        && field.desc.equals("L" + field.owner + ";")) {
                        field.name = "WINDOWS";
                        patched++;
                    }
                }
            }
        }
        return patched;
    }

    /**
     * Removes the single {@code GlStateManager._glReadBuffer(0)} ({@code ICONST_0} + {@code INVOKESTATIC})
     * call in Minecraft 26.3's {@code GlCommandEncoder}, matching Mojang's 26.4 fix.
     * Leaves the class untouched if the pattern appears 0 times (e.g. 26.4+) or more than once.
     */
    static boolean removeGlReadBufferNone(ClassNode targetClass) {
        MethodNode matchedMethod = null;
        AbstractInsnNode matchedConst = null;
        AbstractInsnNode matchedCall = null;
        int matchCount = 0;

        for (MethodNode method : targetClass.methods) {
            if (method == null || method.instructions == null) {
                continue;
            }
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn.getOpcode() == OPCODE_INVOKESTATIC && insn instanceof MethodInsnNode) {
                    MethodInsnNode call = (MethodInsnNode) insn;
                    if ("_glReadBuffer".equals(call.name) && "(I)V".equals(call.desc)) {
                        AbstractInsnNode prev = call.getPrevious();
                        if (prev != null && prev.getOpcode() == OPCODE_ICONST_0) {
                            matchedMethod = method;
                            matchedConst = prev;
                            matchedCall = call;
                            matchCount++;
                        }
                    }
                }
            }
        }

        if (matchCount != 1) {
            return false;
        }
        matchedMethod.instructions.remove(matchedConst);
        matchedMethod.instructions.remove(matchedCall);
        return true;
    }

    private static boolean isIrisMixin(String mixinClassName) {
        return mixinClassName != null && mixinClassName.endsWith("IrisStandardMacrosMixin");
    }

    private static boolean isDhMixin(String mixinClassName) {
        return mixinClassName != null && mixinClassName.endsWith("DhGenericObjectRendererMixin");
    }

    private static boolean isReadBufferMixin(String mixinClassName) {
        return mixinClassName != null && mixinClassName.endsWith("RenderPearlGlCommandEncoderMixin");
    }

    private static boolean isWineMetalGlActive() {
        String glLib = System.getProperty("org.lwjgl.opengl.libname");
        return glLib != null && glLib.endsWith("libwmglhost.dylib");
    }

    private static boolean isAppleSiliconMac() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        return os.contains("mac") && ("aarch64".equals(arch) || "arm64".equals(arch));
    }

    private static boolean isGloballyDisabled() {
        return isTruthyEnv("MERCURY_DISABLE")
            || isTruthyEnv("WINEMETALGL_DISABLE");
    }

    private static boolean isKeepMacOs() {
        return isTruthyEnv("MERCURY_KEEP_MAC_OS");
    }

    private static boolean isTruthyEnv(String name) {
        String value = System.getenv(name);
        return "1".equals(value) || "true".equalsIgnoreCase(value);
    }

    private static void log(String msg) {
        try {
            Class<?> factory = Class.forName("org.slf4j.LoggerFactory");
            Class<?> loggerClass = Class.forName("org.slf4j.Logger");
            Object logger = factory.getMethod("getLogger", String.class).invoke(null, "Mercury");
            loggerClass.getMethod("info", String.class).invoke(logger, msg);
            return;
        } catch (Throwable ignored) {
        }
        System.out.println(msg);
    }
}
