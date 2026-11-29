# ModSwitcher 1.2 (Minecraft 1.21.11 Fabric)

Zero-flag runtime Fabric mod & Mixin hot-swapper, in-game Modrinth browser with automatic dependency auto-injection, singleplayer world save-and-rejoin bridge, standard `/mods` manager, inline config editor, and dark-glassmorphic diagnostics GUI.

## Highlights
- **Zero Launcher Flags Required:** Automatically attaches JVM `Instrumentation` out-of-process using an ephemeral external Java 21 helper subprocess (no `-javaagent` or `-XX:+EnableDynamicAgentLoading` flags needed).
- **Live Mixin Hot-Swapping & Toggle OFF:** Dynamically appends JARs to Fabric's `KnotClassLoader`, registers `.mixins.json` configs with SpongePowered Mixin, retransforms loaded target classes live, and restores clean unpatched bytecode when toggled OFF.
- **Automatic World Save & Rejoin:** Mods that register items, blocks, recipes, or world registries (`WORLD_RELOAD`) offer a 1-click **Save & Apply Now** flow that saves your singleplayer world, injects the mod, and rejoins automatically.
- **Auto-Dependency Injection:** Installing mods like Vein Miner or Zoomify from the built-in Modrinth store automatically resolves, downloads, and live-injects required dependencies (e.g., `fabric-language-kotlin`, `yet_another_config_lib_v3`, `cloth-config`) in dependency order.

## Building `modswitcher-1.2.0.jar`

### Option 1: GitHub Actions (Recommended)
Upload or push this project to GitHub. `.github/workflows/build.yml` runs `gradle build` with Java 21 + Gradle 9.2.1 and publishes `build/libs/modswitcher-1.2.0.jar` as a downloadable artifact.

### Option 2: Local Build (Java 21 + Gradle 9.2.1)
```bash
gradle build
```
Drop the resulting `build/libs/modswitcher-1.2.0.jar` into `.minecraft/mods/`.

## In-Game Usage
- Press **Right Shift** (rebindable in **Controls -> Key Binds** or inside **Settings & Logs**) or run `/modswitcher` (or `/aetherloader`) in chat.
- Drag and drop `.jar` files directly onto the ModSwitcher window to import and hot-swap them.
