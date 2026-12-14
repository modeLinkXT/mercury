**Mercury** is a client-side performance mod that makes the game run much faster on macOS, and gets shader packs working like they do on Windows.

![Mercury on Apple M3 Pro: 448 FPS vs 228 FPS without shaders (2.0×), 139 FPS vs 84 FPS with Complementary shaders (1.7×)](https://raw.githubusercontent.com/pparanoiidd/mercury/main/docs/page/performance_hero.jpg)

It works by swapping Apple's OpenGL 4.1 driver (from 2010, deprecated in 2018) for OpenGL 4.6 running on top of Metal, using [WineMetalGL](https://github.com/metalsharp/WineMetalGL). One .jar covers Fabric, NeoForge and Forge, all versions since 1.18.2.

- Works with Sodium, Iris, Distant Horizons, Voxy and essentially all other mods.
- Unlocks shader features macOS normally lacks, like Complementary's coloured lighting, and fixes packs that crash Apple's driver, like Solas Shaders.
- Safe in modpacks: it does nothing on other platforms, on servers, or when Minecraft is using Vulkan.

![Complementary's coloured lighting, without and with Mercury](https://raw.githubusercontent.com/pparanoiidd/mercury/main/docs/page/shaders_colored_lighting.jpg)

## Installation

Install Mercury from your launcher, or download it manually and put the `.jar` in your instance's `mods` folder.

The same file works on every loader:

- Fabric 1.19 and newer
- NeoForge 1.21.1 and newer
- Forge 1.18.2 to 1.20.1 (Forge 47.4.12 or newer on 1.20.1)

You'll need an Apple Silicon Mac (M1 or newer) on macOS 15 or later, and Java 17 or later.

To check it's working, press **F3** and look at the GPU Driver line on the right. It should say `4.6 Mercury 0.4.0` instead of `4.1 Metal`.

> **Modrinth Sandbox:** Mercury doesn't work inside the sandbox until they fix [modrinth/code#8556](https://github.com/modrinth/code/issues/8556).

## FAQ

**Is it safe to put in a modpack?**
Yes. Mercury only switches on for Apple Silicon Macs. On Windows, Linux, Intel Macs, servers, or when Minecraft is set to Vulkan, it does nothing.

**Does it work with my other mods?**
Yes, basically all of them. The only exception is mods that swap out the graphics backend (e.g. GLA, VulkanMod or Metallum).

**F3 still says `4.1 Metal`?**
Search `logs/latest.log` for `[Mercury]`. It logs the reason it didn't start, which is usually one of these:

- **Your Java runtime blocked native libraries.** Switch the instance to Mojang's Java or Azul Zulu.
- **Another mod or JVM flag is overriding LWJGL.** Remove any `-Dorg.lwjgl.*.libname` flags or conflicting renderer mods.
- **Minecraft 26.2+ is using Vulkan.** Set Graphics API to Prefer OpenGL and restart. Vulkan is the default from 26.4.
- **Forge 1.20.1 is older than 47.4.12.** Update Forge, or set `earlyWindowControl = false` in `config/fml.toml`.

**Found a bug?**
Open an issue on [GitHub](https://github.com/pparanoiidd/mercury/issues) with your `logs/latest.log`, your macOS version and your launcher. If there's a log in `~/Library/Logs/WineMetalGL/`, attach the newest one too.

## Credits

Mercury is open source under the [LGPL-3.0](https://github.com/pparanoiidd/mercury/blob/main/LICENSE). Releases are built by GitHub Actions straight from the source code.

Mercury is built on [WineMetalGL](https://github.com/metalsharp/WineMetalGL) by [aaf2tbz](https://github.com/aaf2tbz), which does the actual OpenGL-to-Metal translation. Huge thanks to them ❤️
