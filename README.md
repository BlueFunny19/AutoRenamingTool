# AutoRenamingTool

English | [中文](README.zh.md)

> [!WARNING]
> OpenAI Codex wrote almost all code added or changed in this fork. The maintainer provides ideas, designs requirements and manages the AI-assisted engineering process, but cannot review all of the code. If you are uncomfortable with this, do not use this fork.

AutoRenamingTool (ART) remaps classes, methods and fields in Java archives. This branch is used by [Connector for NeoForge 1.21.1](https://github.com/BlueFunny19/Connector/tree/neoforge/1.21.1). **It is not a Minecraft mod.**

## Build

Use a full Git clone: Spotless compares against a historical commit that a shallow clone or source ZIP may lack. Run Gradle with JDK 21. Compilation uses a Java 8 toolchain, which Gradle can download. On Windows, replace `./gradlew` with `gradlew.bat`.

```sh
./gradlew clean build publishToMavenLocal
```

Use `org.sinytra:AutoRenamingTool:2.0.23-bf.1` from your local Maven repository as a library, with Maven Central and `https://maven.neoforged.net/releases` for dependencies. For Connector development, check out this branch as `auto-renaming-tool` next to `connector`.

## Command line

Use the `all` jar in `build/libs`. **Always specify `--output` to keep the original file.** Omitting it overwrites the input.

```sh
java -jar build/libs/AutoRenamingTool-2.0.23-bf.1-all.jar --input input.jar --output output.jar --map mappings.tsrg
```

- Repeat `--map` to merge mapping files in order; `--reverse` swaps source and target names. `--lib` adds a jar for inheritance lookup.
- `--threads` sets the worker count. `--log` writes the log to a file.
- `--ann-fix`, `--record-fix`, `--ids-fix`, `--src-fix` and `--unfinal-params` repair annotations, records, identifiers, source filenames and parameter flags respectively.
- `--ff-line-numbers` reads line mappings from a decompiled source jar. `--disable-abstract-param` disables the extra abstract parameter names file.

## Credits and license

Based on [Sinytra/AutoRenamingTool](https://github.com/Sinytra/AutoRenamingTool), [NeoForged/AutoRenamingTool](https://github.com/neoforged/AutoRenamingTool) and [ForgeAutoRenamingTool](https://github.com/MinecraftForge/ForgeAutoRenamingTool). [LGPL 2.1](LICENSE).
