# AetherLoader (Minecraft 1.21.11 Fabric)

Standalone client-side Fabric runtime mod injection engine, in-game Modrinth store with automatic required dependency resolution, standard `/mods` manager, inline config editor, and dark-glassmorphic diagnostics GUI — built from scratch with zero third-party hot-swap dependencies.

## Target Compatibility
- **Minecraft:** `1.21.11` (Fabric)
- **Java:** `21`
- **Fabric Loom:** `net.fabricmc.fabric-loom-remap` `1.14-SNAPSHOT` (Gradle `9.2.1`)
- **Yarn Mappings:** `1.21.11+build.6`
- **Fabric Loader:** `>=0.16.10` (`0.18.4`)
- **Fabric API:** `0.141.4+1.21.11`

## Building the Remapped `.jar`

### Option 1: Build Locally (Java 21 + Gradle 9.2.1)
```bash
gradle build
```
The compiled, remapped mod JAR will be output to:
```text
build/libs/aetherloader-1.0.0.jar
```
Drop `aetherloader-1.0.0.jar` into `.minecraft/mods/`.

### Option 2: Automated GitHub Actions Build
Push this directory to any GitHub repository. The included `.github/workflows/build.yml` workflow automatically sets up Java 21 + Gradle 9.2.1, compiles the remapped JAR, and publishes `aetherloader-1.0.0.jar` as a downloadable build artifact.

## In-Game Usage
- Press **Right Shift** (rebindable in **Controls -> Key Binds** or inside **Settings & Logs**) or run `/aetherloader` in chat.
- Drag and drop `.jar` files directly onto the AetherLoader window to import them into `/hotmods` or `/mods`.
