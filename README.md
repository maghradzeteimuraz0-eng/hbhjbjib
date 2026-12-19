# Ghast Hunter

Client-side Fabric mod for **Minecraft 1.21.11** that hunts ghasts for you. Press **G** to toggle.

- Finds the nearest ghast within 100 blocks and flies to it, sprinting on long stretches
- Paths *around* blocks and only attacks with a clear line to the ghast (never through walls)
- Only ever hits the ghast itself, never fireballs, so nothing gets reflected into your magma blocks
- Eats a golden apple at 6 hearts or less, or at 50% hunger or less
- Re-places magma blocks that ghasts blow up (normal placement against a neighbouring block, no air place)
- Picks up tear/gunpowder drops, then runs `/ec` and shift-clicks them into your ender chest
- Smooth, slightly uneven turning and timing so it looks less robotic

## Requirements
- Minecraft 1.21.11, Fabric Loader 0.18+, Fabric API, Java 21
- You must be able to fly (creative or a server fly ability)
- A sword, golden apples and magma blocks somewhere in your inventory

## Build
```
gradle wrapper --gradle-version 9.2.1   # once, then commit the wrapper
./gradlew build
```
You do not have to build locally: `.github/workflows/build.yml` builds the jar on every push to `main` and publishes it under **Releases**. Download the `.jar` from there.

## Settings
Constants at the top of `GhastHunter.java` (range, eat thresholds, sprint speed, deposit amount, ...).

## Warning
Automation like this is against the rules on many servers. Use it only where it is allowed.
