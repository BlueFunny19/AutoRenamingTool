<!-- Modified for NeoForge 26.3 by BlueFunny and OpenAI Codex on 2026-12-29. -->
# AutoRenamingTool

English | [中文](README.zh.md)

> [!WARNING]
> OpenAI Codex wrote almost all code added or changed in this fork. The maintainer provides ideas, designs requirements and manages the AI-assisted engineering process, but cannot review all of the code. If you are uncomfortable with this, do not use this fork.

AutoRenamingTool (ART) remaps classes, methods and fields in Java archives, including JVM fields that share a name but have different descriptors. This branch is used by [Connector for NeoForge 26.3](https://github.com/XiaoNetwork-Astral/Connector/tree/neoforge/26.3). **It is not a Minecraft mod.**

## Build

Use a full Git clone: Spotless compares against a historical commit that a shallow clone or source ZIP may lack. Run Gradle with JDK 21. Compilation uses a Java 8 toolchain, which Gradle can download.

On Linux and macOS, run:

```sh
./gradlew clean build publishToMavenLocal "-Dmaven.repo.local=$PWD/build/local-maven"
```

On Windows, run this in **Git Bash**, not Command Prompt or PowerShell. `pwd -W` gives Gradle a Windows path.

```bash
./gradlew clean build publishToMavenLocal "-Dmaven.repo.local=$(pwd -W)/build/local-maven"
```

Use `org.sinytra:AutoRenamingTool:2.0.23-bf.2` from that isolated Maven repository, with Maven Central and `https://maven.neoforged.net/releases` for dependencies. For Connector development, check out this branch as `auto-renaming-tool` next to `connector` and use the same Maven repository for both builds.

## Command line

Use the `all` jar in `build/libs`. **Always specify `--output` to keep the original file.** Omitting it overwrites the input.

```sh
java -jar build/libs/AutoRenamingTool-2.0.23-bf.2-all.jar --input input.jar --output output.jar --map mappings.tsrg
```

- Repeat `--map` to merge mapping files in order; `--reverse` swaps source and target names. `--lib` adds a jar for inheritance lookup.
- `--threads` sets the worker count. `--log` writes the log to a file.
- `--ann-fix`, `--record-fix`, `--ids-fix`, `--src-fix` and `--unfinal-params` repair annotations, records, identifiers, source filenames and parameter flags respectively.
- `--ff-line-numbers` reads line mappings from a decompiled source jar. `--disable-abstract-param` disables the extra abstract parameter names file.

## Credits and license

Based on [Sinytra/AutoRenamingTool](https://github.com/Sinytra/AutoRenamingTool), [NeoForged/AutoRenamingTool](https://github.com/neoforged/AutoRenamingTool) and [ForgeAutoRenamingTool](https://github.com/MinecraftForge/ForgeAutoRenamingTool). The 26.3 branch is maintained by [BlueFunny](https://github.com/BlueFunny19) with OpenAI Codex. The same-name field fix was inspired by panda's Zoompack 5 port and [Sinytra Connector discussion #2329](https://github.com/Sinytra/Connector/discussions/2329). [LGPL 2.1](LICENSE).

See [NOTICE](NOTICE) for bundled dependencies. The `-all.jar` carries their licenses and attributions under `META-INF/licenses/ART-dependencies/`.
