package dev.mercury;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Loader-agnostic bootstrap that stages WineMetalGL's native arm64 macOS libraries
 * and configures LWJGL before OpenGL, GLFW, or SDL3 initialize.
 *
 * Uses only standard JDK APIs so a single JAR works cleanly across Fabric, NeoForge, and Forge.
 */
public final class MercuryBootstrap {
    private static final String LOG_PREFIX = "[Mercury] ";
    private static final int MIN_MACOS_MAJOR = 15;

    private static final String RESOURCE_BASE = "natives/macos-arm64/";
    private static final String FINGERPRINT_RESOURCE = RESOURCE_BASE + "fingerprint.txt";
    private static final String VERSION_RESOURCE = RESOURCE_BASE + "version.txt";

    private static final String LIB_CORE = "libwinemetalgl.dylib";
    private static final String LIB_HOST = "libwmglhost.dylib";
    private static final String LIB_INTEROP = "libmercury_glinterop.dylib";
    private static final String LIB_GLFW = "libglfw.dylib";
    private static final String LIB_GLFW_REAL = "libglfw-real.dylib";
    private static final String LIB_SDL3 = "libSDL3.dylib";
    private static final String LIB_SDL3_REAL = "libSDL3-real.dylib";

    private static final String PROP_OPENGL = "org.lwjgl.opengl.libname";
    private static final String PROP_GLFW = "org.lwjgl.glfw.libname";
    private static final String PROP_SDL = "org.lwjgl.sdl.libname";

    private static final Set<PosixFilePermission> EXECUTABLE_PERMS =
        PosixFilePermissions.fromString("rwxr-xr-x");

    // A running instance may load its libraries long after staging them, so keep other versions for a while.
    private static final Duration PRUNE_GRACE = Duration.ofDays(1);
    private static final Pattern MANAGED_CACHE_DIR_PATTERN =
        Pattern.compile("^(?:[0-9a-f]{16}|dev)(?:-custom-[0-9a-f]{12})?$");

    private static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);

    private MercuryBootstrap() {
    }

    public static boolean isInitialized() {
        return INITIALIZED.get();
    }

    public static boolean isSupportedHost() {
        return isSupportedPlatform() && !isDisabledByEnv();
    }

    public static boolean hasWindowingBackend() {
        return hasClasspathResource("org/lwjgl/glfw/GLFW.class")
            || hasClasspathResource("org/lwjgl/sdl/SDLVideo.class");
    }

    public static void initialize(String loaderName, Path fallbackCacheDir) {
        initialize(loaderName, fallbackCacheDir, null, null, null);
    }

    public static void initialize(String loaderName, Path fallbackCacheDir, Path gameDir, String[] launchArgs,
                                  String mcVersion) {
        if (!INITIALIZED.compareAndSet(false, true)) {
            return;
        }

        if (!isSupportedPlatform()) {
            return;
        }

        if (isDisabledByEnv()) {
            log("Disabled via environment variable; using Apple OpenGL.");
            return;
        }

        String vulkanBackend = activeVulkanBackend(gameDir, launchArgs, mcVersion);
        if (vulkanBackend != null) {
            log("Minecraft will render with Vulkan (Graphics API: " + vulkanBackend + "); Mercury is inactive."
                + " Set Graphics API to \"Prefer OpenGL\" to use Mercury.");
            return;
        }

        if (isVulkanModPresent()) {
            warn("VulkanMod detected; Mercury replaces OpenGL and cannot run alongside VulkanMod."
                + " Skipping Mercury — remove VulkanMod to use Mercury.");
            return;
        }

        if (isGlaPresent()) {
            warn("GLA detected; Mercury and GLA both replace macOS OpenGL and cannot run together."
                + " Skipping Mercury — remove GLA to use Mercury.");
            return;
        }

        String existingOverrides = existingLwjglOverrides();
        if (existingOverrides != null) {
            log("Existing LWJGL library override detected (" + existingOverrides
                + "); skipping automatic setup.");
            return;
        }

        // Minecraft windows via GLFW up to 26.2 and SDL3 from 26.3. LWJGL 3.4.1 (26.2) also ships
        // lwjgl-sdl, which vanilla never uses, while 26.3+ could still have lwjgl-glfw pulled in by a mod.
        boolean hasGlfw = hasClasspathResource("org/lwjgl/glfw/GLFW.class");
        boolean hasSdl3 = hasClasspathResource("org/lwjgl/sdl/SDLVideo.class");
        boolean preferSdl3 = isAtLeastMcVersion(mcVersion, 26, 3);
        boolean useSdl3 = hasSdl3 && (preferSdl3 || !hasGlfw);
        boolean useGlfw = hasGlfw && !useSdl3;
        if (!useGlfw && !useSdl3) {
            warn("Neither LWJGL GLFW nor LWJGL SDL3 found on classpath; skipping.");
            return;
        }

        // WineMetalGL aborts the game if this path cannot be loaded, so check it while a fallback is still possible.
        String coreOverride = System.getenv("WMGLHOST_CORE");
        if (isNonBlank(coreOverride) && !Files.isRegularFile(Path.of(coreOverride))) {
            warn("WMGLHOST_CORE points to a missing file (" + coreOverride + "); using Apple OpenGL. Unset it to enable Mercury.");
            return;
        }

        Path cacheDir;
        try {
            cacheDir = stageLibraries(useGlfw, useSdl3, fallbackCacheDir);
        } catch (IOException e) {
            warn("Failed to stage native libraries, falling back to Apple OpenGL: " + e);
            return;
        }

        Path hostLib = cacheDir.resolve(LIB_HOST).toAbsolutePath();

        // Probe libwmglhost.dylib before configuring LWJGL. It has no static initializers or
        // Metal dependencies, so this safely verifies whether the current JVM permits loading
        // ad-hoc-signed dylibs (Mojang's Java runtime or Azul Zulu).
        try {
            System.load(hostLib.toString());
        } catch (UnsatisfiedLinkError e) {
            warn("Current Java runtime blocked loading native libraries (" + e.getMessage() + ").");
            warn("Falling back to Apple OpenGL. Use Mojang's Java runtime or Azul Zulu to enable Mercury.");
            return;
        }

        try {
            applyLwjglLibrary(PROP_OPENGL, "OPENGL_LIBRARY_NAME", hostLib.toString());
            if (useGlfw) {
                applyLwjglLibrary(PROP_GLFW, "GLFW_LIBRARY_NAME", cacheDir.resolve(LIB_GLFW).toAbsolutePath().toString());
            }
            if (useSdl3) {
                applyLwjglLibrary(PROP_SDL, "SDL_LIBRARY_NAME", cacheDir.resolve(LIB_SDL3).toAbsolutePath().toString());
            }
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            // OpenGL and the windowing library must come from the same place, so undo both.
            resetLwjglLibrary(PROP_OPENGL, "OPENGL_LIBRARY_NAME");
            resetLwjglLibrary(PROP_GLFW, "GLFW_LIBRARY_NAME");
            resetLwjglLibrary(PROP_SDL, "SDL_LIBRARY_NAME");
            Throwable cause = e instanceof InvocationTargetException && e.getCause() != null ? e.getCause() : e;
            warn("Could not configure LWJGL, falling back to Apple OpenGL: " + cause);
            return;
        }

        // Redirect OpenGL.framework GOT entries in native mod dylibs (e.g. Effekseer) to libwmglhost.
        // Loaded only once LWJGL is configured, so a fallback to Apple OpenGL leaves those mods alone.
        try {
            System.load(cacheDir.resolve(LIB_INTEROP).toAbsolutePath().toString());
        } catch (UnsatisfiedLinkError e) {
            warn("Could not load OpenGL.framework interop helper: " + e.getMessage());
        }

        String backendDesc = useSdl3 ? "SDL3" : "GLFW";
        String version = readResourceLine(VERSION_RESOURCE);
        log("Mercury " + (version != null ? version : "dev") + " enabled OpenGL 4.6 over Metal via WineMetalGL (" + loaderName + ", " + backendDesc + ") from " + cacheDir);

        if (hasClasspathResource("dev/rdh/slipstream/GlPresenter.class")) {
            log("Slipstream detected; its OpenGL presentation bypass is not needed with Mercury and will fall back automatically.");
        }
    }

    private static final String OPTIONS_KEY = "preferredGraphicsBackend:";
    private static final Pattern MC_VERSION_PATTERN = Pattern.compile("^(\\d+)\\.(\\d+)(?=$|[.+\\-_])");

    /**
     * Returns "vulkan" or "default" when Minecraft 26.2+ will try Vulkan before OpenGL,
     * or {@code null} when it will use OpenGL (26.2-26.3 default to OpenGL; 26.4+ defaults to Vulkan).
     */
    private static String activeVulkanBackend(Path gameDir, String[] args, String mcVersion) {
        int[] v = parseMcVersion(mcVersion);
        if (v == null || v[0] < 26 || (v[0] == 26 && v[1] < 2)) {
            return null;
        }
        String backend = preferredGraphicsBackend(gameDir, args);
        if ("vulkan".equals(backend)) {
            return backend;
        }
        if ("default".equals(backend) && (v[0] > 26 || v[1] >= 4)) {
            return backend;
        }
        return null;
    }

    private static String preferredGraphicsBackend(Path gameDir, String[] args) {
        String rawCli = findArg(args, "--graphicsBackend");
        if (rawCli != null) {
            String cli = normalizeBackend(rawCli);
            return cli != null ? cli : "default";
        }
        if (gameDir == null) {
            return "default";
        }
        String value = null;
        try (BufferedReader reader = Files.newBufferedReader(gameDir.resolve("options.txt"), StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith(OPTIONS_KEY)) {
                    value = line.substring(OPTIONS_KEY.length()); // last line wins, like Minecraft
                }
            }
        } catch (IOException | RuntimeException ignored) {
        }
        String normalized = normalizeBackend(value);
        return normalized != null ? normalized : "default";
    }

    private static String normalizeBackend(String value) {
        if (value == null) {
            return null;
        }
        String v = value.trim();
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            v = v.substring(1, v.length() - 1).trim();
        }
        v = v.toLowerCase(Locale.ROOT);
        return ("default".equals(v) || "opengl".equals(v) || "vulkan".equals(v)) ? v : null;
    }

    private static boolean isAtLeastMcVersion(String version, int minMajor, int minMinor) {
        int[] v = parseMcVersion(version);
        return v != null && (v[0] > minMajor || (v[0] == minMajor && v[1] >= minMinor));
    }

    private static int[] parseMcVersion(String version) {
        if (version == null) {
            return null;
        }
        java.util.regex.Matcher m = MC_VERSION_PATTERN.matcher(version.trim());
        if (!m.find()) {
            return null;
        }
        try {
            return new int[]{Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String findArg(String[] args, String name) {
        if (args == null) {
            return null;
        }
        String value = null;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg == null) {
                continue;
            }
            if (arg.equals("--")) {
                break;
            }
            if (arg.equals(name)) {
                if (i + 1 < args.length && args[i + 1] != null && !args[i + 1].startsWith("-")) {
                    value = args[++i];
                }
            } else if (arg.startsWith(name + "=")) {
                value = arg.substring(name.length() + 1);
            }
        }
        return value;
    }

    private static boolean isDisabledByEnv() {
        for (String name : new String[]{"MERCURY_DISABLE", "WINEMETALGL_DISABLE"}) {
            String value = System.getenv(name);
            if ("1".equals(value) || "true".equalsIgnoreCase(value)) {
                return true;
            }
        }
        return false;
    }

    private static void applyLwjglLibrary(String propertyName, String configFieldName, String libraryPath)
        throws ReflectiveOperationException {
        System.setProperty(propertyName, libraryPath);
        setLwjglConfiguration(configFieldName, libraryPath);
    }

    private static void resetLwjglLibrary(String propertyName, String configFieldName) {
        System.clearProperty(propertyName);
        try {
            setLwjglConfiguration(configFieldName, null);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored) {
            // Best effort: the option could not be set in the first place.
        }
    }

    private static void setLwjglConfiguration(String configFieldName, String value) throws ReflectiveOperationException {
        Class<?> configClass = findClass("org.lwjgl.system.Configuration");
        if (configClass == null) {
            return;
        }
        Object option;
        try {
            option = configClass.getField(configFieldName).get(null);
        } catch (NoSuchFieldException ignored) {
            // Older LWJGL versions (e.g. 3.3.x) won't have SDL_LIBRARY_NAME; System.setProperty suffices.
            return;
        }
        if (option != null) {
            configClass.getMethod("set", Object.class).invoke(option, value);
        }
    }

    public static Class<?> findClass(String className) {
        ClassLoader[] loaders = new ClassLoader[]{
            MercuryBootstrap.class.getClassLoader(),
            Thread.currentThread().getContextClassLoader(),
            ClassLoader.getSystemClassLoader()
        };
        for (ClassLoader loader : loaders) {
            if (loader == null) {
                continue;
            }
            try {
                return Class.forName(className, true, loader);
            } catch (ClassNotFoundException ignored) {
            }
        }
        return null;
    }

    private static boolean isSupportedPlatform() {
        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!osName.contains("mac")) {
            return false;
        }

        String osArch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        if (!"aarch64".equals(osArch) && !"arm64".equals(osArch)) {
            log("Java is running as " + osArch + "; Mercury is inactive. On an Apple Silicon Mac, switch this instance"
                + " to an ARM64 (aarch64) Java. Intel Macs are not supported.");
            return false;
        }

        int macOsMajor = parseMajorVersion(System.getProperty("os.version", ""));
        if (macOsMajor > 0 && macOsMajor < MIN_MACOS_MAJOR) {
            warn("macOS " + System.getProperty("os.version") + " detected; Mercury requires macOS " + MIN_MACOS_MAJOR + "+.");
            return false;
        }

        return true;
    }

    private static int parseMajorVersion(String version) {
        if (version == null || version.isEmpty()) {
            return -1;
        }
        int dot = version.indexOf('.');
        String majorPart = dot >= 0 ? version.substring(0, dot) : version;
        try {
            return Integer.parseInt(majorPart.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static boolean isVulkanModPresent() {
        return hasClasspathResource("net/vulkanmod/vulkan/Vulkan.class")
            || hasClasspathResource("net/vulkanmod/Initializer.class")
            || hasModulePackage("net.vulkanmod.vulkan")
            || hasModulePackage("net.vulkanmod");
    }

    private static boolean isGlaPresent() {
        return hasClasspathResource("dev/rdh/gla/GlaLoader.class")
            || hasModulePackage("dev.rdh.gla")
            || isGlaLibrary(System.getProperty(PROP_OPENGL));
    }

    private static boolean hasModulePackage(String packageName) {
        ModuleLayer layer = MercuryBootstrap.class.getModule().getLayer();
        if (layer == null) {
            return false;
        }
        for (Module module : layer.modules()) {
            if (module.getPackages().contains(packageName)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isGlaLibrary(String value) {
        if (!isNonBlank(value)) {
            return false;
        }
        String trimmed = value.trim();
        int slash = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        String fileName = (slash >= 0 ? trimmed.substring(slash + 1) : trimmed).toLowerCase(Locale.ROOT);
        return fileName.startsWith("libgla")
            && fileName.endsWith(".dylib")
            && fileName.length() > 6
            && !Character.isLetter(fileName.charAt(6));
    }

    private static String existingLwjglOverrides() {
        StringBuilder overrides = new StringBuilder();
        for (String property : new String[]{PROP_OPENGL, PROP_GLFW, PROP_SDL}) {
            String value = System.getProperty(property);
            if (isNonBlank(value)) {
                if (overrides.length() > 0) {
                    overrides.append(", ");
                }
                overrides.append(property).append('=').append(value.trim());
            }
        }
        return overrides.length() > 0 ? overrides.toString() : null;
    }

    private static boolean isNonBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static boolean hasClasspathResource(String resourcePath) {
        ClassLoader[] loaders = new ClassLoader[]{
            MercuryBootstrap.class.getClassLoader(),
            Thread.currentThread().getContextClassLoader(),
            ClassLoader.getSystemClassLoader()
        };
        for (ClassLoader loader : loaders) {
            if (loader != null && loader.getResource(resourcePath) != null) {
                return true;
            }
        }
        return false;
    }

    private static Path stageLibraries(boolean useGlfw, boolean useSdl3, Path fallbackCacheDir) throws IOException {
        Path fallback = fallbackCacheDir != null ? fallbackCacheDir : Path.of(".mercury-cache");
        String userHome = System.getProperty("user.home");
        if (isNonBlank(userHome)) {
            try {
                return stageLibrariesIn(Path.of(userHome, "Library", "Caches", "Mercury"), useGlfw, useSdl3);
            } catch (IOException e) {
                warn("Could not use the shared library cache (" + e + "); using " + fallback + " instead.");
            }
        }
        return stageLibrariesIn(fallback, useGlfw, useSdl3);
    }

    private static Path stageLibrariesIn(Path cacheRoot, boolean useGlfw, boolean useSdl3) throws IOException {
        String fingerprint = readFingerprint();
        Path cacheDir = cacheRoot.resolve(fingerprint);
        Files.createDirectories(cacheDir);

        extractResource(RESOURCE_BASE + LIB_HOST, cacheDir.resolve(LIB_HOST));
        extractResource(RESOURCE_BASE + LIB_INTEROP, cacheDir.resolve(LIB_INTEROP));
        if (useGlfw) {
            extractResource(RESOURCE_BASE + LIB_GLFW_REAL, cacheDir.resolve(LIB_GLFW_REAL));
            extractResource(RESOURCE_BASE + LIB_GLFW, cacheDir.resolve(LIB_GLFW));
        }
        if (useSdl3) {
            extractResource(RESOURCE_BASE + LIB_SDL3_REAL, cacheDir.resolve(LIB_SDL3_REAL));
            extractResource(RESOURCE_BASE + LIB_SDL3, cacheDir.resolve(LIB_SDL3));
        }

        if (isNonBlank(System.getenv("WMGLHOST_CORE"))) {
            log("Using WMGLHOST_CORE override: " + System.getenv("WMGLHOST_CORE"));
        } else {
            extractResource(RESOURCE_BASE + LIB_CORE, cacheDir.resolve(LIB_CORE));
        }

        try {
            Files.setLastModifiedTime(cacheDir, FileTime.from(Instant.now()));
        } catch (IOException ignored) {
        }

        pruneOldCacheDirs(cacheRoot, fingerprint);
        return cacheDir;
    }

    private static void pruneOldCacheDirs(Path cacheRoot, String activeDirName) {
        Instant cutoff = Instant.now().minus(PRUNE_GRACE);
        List<Path> candidates;
        try (Stream<Path> entries = Files.list(cacheRoot)) {
            candidates = entries.collect(Collectors.toList());
        } catch (IOException | UncheckedIOException e) {
            return;
        }

        int pruned = 0;
        for (Path entry : candidates) {
            if (Files.isSymbolicLink(entry) || !Files.isDirectory(entry)) {
                continue;
            }
            String name = entry.getFileName().toString();
            if (name.equals(activeDirName) || !MANAGED_CACHE_DIR_PATTERN.matcher(name).matches()) {
                continue;
            }
            try {
                Instant mtime = Files.getLastModifiedTime(entry).toInstant();
                if (!mtime.isBefore(cutoff)) {
                    continue;
                }
                deleteRecursively(entry);
                pruned++;
            } catch (IOException | UncheckedIOException ignored) {
                // Best-effort cleanup; never fail startup. Files.walk reports errors as UncheckedIOException.
            }
        }
        if (pruned > 0) {
            log("Pruned " + pruned + " old native cache " + (pruned == 1 ? "directory" : "directories") + ".");
        }
    }

    private static void deleteRecursively(Path root) throws IOException {
        List<Path> paths;
        try (Stream<Path> walk = Files.walk(root)) {
            paths = walk.sorted(Comparator.reverseOrder()).collect(Collectors.toList());
        }
        for (Path p : paths) {
            Files.deleteIfExists(p);
        }
    }

    public static Path stageEmbeddedModJar(String resourcePath, String filePrefix) throws IOException {
        try (InputStream in = openResource(resourcePath)) {
            if (in == null) {
                return null;
            }
            Path metaDir = resolveMetaDir();
            Files.createDirectories(metaDir);

            Package pkg = MercuryBootstrap.class.getPackage();
            String rawVersion = pkg != null ? pkg.getImplementationVersion() : null;
            String safeVersion = isNonBlank(rawVersion)
                ? rawVersion.replaceAll("[^A-Za-z0-9._+-]", "_")
                : "dev";

            Path target = metaDir.resolve(filePrefix + "-" + safeVersion + ".jar");
            byte[] bytes = in.readAllBytes();
            if (Files.isRegularFile(target) && Files.size(target) == bytes.length
                && Arrays.equals(Files.readAllBytes(target), bytes)) {
                return target;
            }

            Path tmp = metaDir.resolve(filePrefix + "-" + safeVersion + "." + ProcessHandle.current().pid() + ".tmp");
            try {
                Files.write(tmp, bytes);
                try {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException atomicUnsupported) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
            return target;
        }
    }

    private static Path resolveMetaDir() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String home = System.getProperty("user.home", "");
        if (os.contains("mac") && !home.isEmpty()) {
            return Path.of(home, "Library", "Caches", "Mercury", "meta");
        }
        // The loader runs this JAR, so keep it out of the temp directory, which users share on Linux.
        String xdgCache = System.getenv("XDG_CACHE_HOME");
        if (os.contains("linux") && isNonBlank(xdgCache) && Path.of(xdgCache).isAbsolute()) {
            return Path.of(xdgCache, "mercury", "meta");
        }
        if (!home.isEmpty()) {
            return Path.of(home, ".cache", "mercury", "meta");
        }
        return Path.of(".mercury-cache", "meta");
    }

    private static String readFingerprint() {
        String fingerprint = readResourceLine(FINGERPRINT_RESOURCE);
        return fingerprint != null ? fingerprint : "dev";
    }

    private static String readResourceLine(String resourcePath) {
        try (InputStream in = openResource(resourcePath)) {
            if (in != null) {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String line = reader.readLine();
                    if (isNonBlank(line)) {
                        return line.trim();
                    }
                }
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    private static void extractResource(String resourcePath, Path destination) throws IOException {
        try (InputStream in = openResource(resourcePath)) {
            if (in == null) {
                throw new IOException("Missing bundled native resource: " + resourcePath);
            }
            // Compare contents: a damaged core library would otherwise abort the game on every launch.
            byte[] bytes = in.readAllBytes();
            if (Files.isRegularFile(destination) && Files.size(destination) == bytes.length
                && Arrays.equals(Files.readAllBytes(destination), bytes)) {
                return;
            }
            Path tmp = destination.resolveSibling(destination.getFileName() + "." + ProcessHandle.current().pid() + ".tmp");
            try {
                Files.write(tmp, bytes);
                setExecutable(tmp);
                try {
                    Files.move(tmp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException atomicUnsupported) {
                    Files.move(tmp, destination, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
    }

    private static void setExecutable(Path path) {
        try {
            Files.setPosixFilePermissions(path, EXECUTABLE_PERMS);
        } catch (IOException | UnsupportedOperationException ignored) {
        }
    }

    private static InputStream openResource(String resourcePath) {
        ClassLoader cl = MercuryBootstrap.class.getClassLoader();
        return cl != null ? cl.getResourceAsStream(resourcePath) : ClassLoader.getSystemResourceAsStream(resourcePath);
    }

    private static void log(String msg) {
        if (!logViaSlf4j("info", LOG_PREFIX + msg)) {
            System.out.println(LOG_PREFIX + msg);
        }
    }

    public static void warn(String msg) {
        if (!logViaSlf4j("warn", LOG_PREFIX + msg)) {
            System.err.println(LOG_PREFIX + "WARN: " + msg);
        }
    }

    private static boolean logViaSlf4j(String level, String msg) {
        try {
            Class<?> factory = findClass("org.slf4j.LoggerFactory");
            Class<?> loggerClass = findClass("org.slf4j.Logger");
            if (factory == null || loggerClass == null) {
                return false;
            }
            Object logger = factory.getMethod("getLogger", String.class).invoke(null, "Mercury");
            loggerClass.getMethod(level, String.class).invoke(logger, msg);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
