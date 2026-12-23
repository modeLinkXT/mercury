# <img src="src/main/resources/assets/mercury/icon.png" width="44" height="44" align="absmiddle" alt=""> Mercury

**Mercury** is a client-side performance mod that makes the game run much faster on macOS, and gets shader packs working like they do on Windows.

![Mercury on Apple M3 Pro: 448 FPS vs 228 FPS without shaders (2.0×), 139 FPS vs 84 FPS with Complementary shaders (1.7×)](docs/page/performance_hero.jpg)

It works by swapping Apple's OpenGL 4.1 driver (from 2010, deprecated in 2018) for OpenGL 4.6 running on top of Metal, using [WineMetalGL](https://github.com/metalsharp/WineMetalGL). One .jar covers Fabric, NeoForge and Forge, all versions since 1.18.2.

- Works with Sodium, Iris, Distant Horizons, Voxy and essentially all other mods.
- Unlocks shader features macOS normally lacks, like Complementary's coloured lighting, and fixes packs that crash Apple's driver, like Solas Shaders.
- Safe in modpacks: it does nothing on other platforms, on servers, or when Minecraft is using Vulkan.

![Complementary's coloured lighting, without and with Mercury](docs/page/shaders_colored_lighting.jpg)

## Installation

Install Mercury from [CurseForge](https://www.curseforge.com/minecraft/mc-mods/mercury-mac) through your launcher, or install it manually:

1. Download the latest `.jar` from [CurseForge](https://www.curseforge.com/minecraft/mc-mods/mercury-mac) or [GitHub Releases](https://github.com/pparanoiidd/mercury/releases).
2. Put it in your instance's `mods` folder and launch the game.

To check it's working, press **F3** and look at the GPU Driver line on the right. It should say `4.6 Mercury 0.4.1` instead of `4.1 Metal`.

### Requirements

- Apple Silicon Mac (M1 or newer) on macOS 15.0 or newer
- Java 17+ (any standard JDK or launcher-bundled runtime)

| Loader       | Minecraft       | Notes                    |
| ------------ | --------------- | ------------------------ |
| **Fabric**   | 1.19 – 26.x+    | Fabric Loader 0.14.0+    |
| **NeoForge** | 1.21.1 – 26.x+  | —                        |
| **Forge**    | 1.18.2 – 1.20.1 | Forge 47.4.12+ on 1.20.1 |

> **Modrinth Sandbox:** Mercury doesn't work inside the sandbox until they fix [modrinth/code#8556](https://github.com/modrinth/code/issues/8556).

## Troubleshooting

If F3 still shows `4.1 Metal`, search `logs/latest.log` for `[Mercury]`:

| Log message                                             | Fix                                                                                                |
| ------------------------------------------------------- | -------------------------------------------------------------------------------------------------- |
| `Current Java runtime blocked loading native libraries` | Switch the instance's Java to Mojang's runtime or Azul Zulu.                                       |
| `Existing LWJGL library override detected`              | Remove any `-Dorg.lwjgl.*.libname` flags or conflicting renderer mods.                             |
| `Minecraft will render with Vulkan`                     | On 26.2+, set **Graphics API** to **Prefer OpenGL** and restart (Vulkan is the default from 26.4). |
| `Forge's early window already initialized Apple OpenGL` | Update Forge to 47.4.12+, or set `earlyWindowControl = false` in `config/fml.toml`.                |
| `Java is running as x86_64`                             | Switch the instance to an ARM64 (aarch64) Java. An Intel Java runs through Rosetta.                |
| `Could not use the shared library cache`                | Mercury still works. To fix it, delete `~/Library/Caches/Mercury` or make it writable.             |

If memory use climbs sharply from the second launch on, or the game crashes while saving its pipeline cache, set `WINEMETALGL_PIPELINE_CACHE=0` ([WineMetalGL#183](https://github.com/metalsharp/WineMetalGL/issues/183)). Pipelines then compile again on every launch, so expect more stutter at first.

To remove Mercury completely, delete its `.jar`, then `~/Library/Caches/Mercury` and, if nothing else uses WineMetalGL, `~/Library/Caches/WineMetalGL`.

Still stuck? [Open an issue](https://github.com/pparanoiidd/mercury/issues) with your `logs/latest.log`, the newest log in `~/Library/Logs/WineMetalGL/` (if any), your macOS version and your launcher.

<details>
<summary>Environment variables</summary>

| Variable                | Effect                                                                                                        |
| ----------------------- | ------------------------------------------------------------------------------------------------------------- |
| `MERCURY_DISABLE=1`     | Disable Mercury without removing it.                                                                          |
| `MERCURY_KEEP_MAC_OS=1` | Keep macOS OS reporting for shader packs (`MC_OS_MAC`) and Distant Horizons instead of overriding to Windows. |
| `WMGLHOST_CORE=<path>`  | Use a different `libwinemetalgl.dylib` (for testing).                                                         |

</details>

## Building from source

Requires an Apple Silicon Mac with:

- Xcode Command Line Tools
- JDK 17+
- `brew install cmake ninja sdl3 glfw`
- A [WineMetalGL](https://github.com/metalsharp/WineMetalGL) checkout (default: `~/Documents/Dev/WineMetalGL`)

```sh
./build.sh
```

This builds Mercury and WineMetalGL's arm64 core, and writes `build/mercury-<version>.jar`.

<details>
<summary>Build options</summary>

| Variable                           | Purpose                                                                       |
| ---------------------------------- | ----------------------------------------------------------------------------- |
| `WMGL_REPO_DIR`                    | WineMetalGL checkout path.                                                    |
| `WMGL_DYLIB_DIR`                   | Package prebuilt dylibs from this folder instead of building.                 |
| `LWJGL_GLFW_JAR` / `LWJGL_SDL_JAR` | LWJGL macOS arm64 natives (auto-detected from Prism, Official, and Modrinth). |
| `JAVA_HOME`                        | JDK to build with (auto-detected).                                            |
| `FABRIC_LOADER_JAR`                | `fabric-loader-*.jar` path (auto-detected).                                   |

</details>

Official releases are built by [GitHub Actions](.github/workflows/release.yml) on a clean `macos-26` runner, from pinned WineMetalGL commits and SHA-256-verified dependencies.

## Credits & license

Mercury is [LGPL-3.0-or-later](LICENSE). It bundles [WineMetalGL](https://github.com/metalsharp/WineMetalGL) (LGPL-3.0-or-later) and LWJGL's GLFW and SDL3 natives (BSD-3-Clause / zlib).

Huge thanks to [aaf2tbz](https://github.com/aaf2tbz) for their work on WineMetalGL ❤️
