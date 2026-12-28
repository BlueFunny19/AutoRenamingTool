# AutoRenamingTool

[English](README.md) | 中文

> [!WARNING]
> 本 Fork 新增和修改的代码几乎全部由 OpenAI Codex 编写。维护者只提供思路、设计需求并以工程化方式使用 AI，无法完整审查所有代码。介意者请勿使用。

AutoRenamingTool（ART）用于对 Java 归档中的类、方法和字段进行名称映射。本分支供 [NeoForge 1.21.1 版 Connector](https://github.com/BlueFunny19/Connector/tree/neoforge/1.21.1) 使用。**它不是 Minecraft 模组。**

## 构建

请完整克隆 Git 仓库，浅克隆或源码 ZIP 可能缺少 Spotless 检查所需的历史提交。使用 JDK 21 运行 Gradle。编译需要 Java 8 工具链，Gradle 可以自动下载。Windows 下将 `./gradlew` 换成 `gradlew.bat`。

```sh
./gradlew clean build publishToMavenLocal
```

作为库使用时，从本地 Maven 仓库引用 `org.sinytra:AutoRenamingTool:2.0.23-bf.1`，从 Maven Central 和 `https://maven.neoforged.net/releases` 解析依赖。开发 Connector 时，把本分支检出到与 `connector` 平级的 `auto-renaming-tool` 目录。

## 命令行

使用 `build/libs` 下的 `all` 包。**务必指定 `--output` 以保留原文件。** 省略时将覆盖输入文件。

```sh
java -jar build/libs/AutoRenamingTool-2.0.23-bf.1-all.jar --input input.jar --output output.jar --map mappings.tsrg
```

- 重复指定 `--map` 可按顺序合并多个映射文件。`--reverse` 反转映射方向，`--lib` 添加供查询继承关系使用的库。
- `--threads` 设置工作线程数，`--log` 将日志写入文件。
- `--ann-fix`、`--record-fix`、`--ids-fix`、`--src-fix` 和 `--unfinal-params` 分别处理注解、记录类、标识符、源文件名和参数修饰符。
- `--ff-line-numbers` 从反编译源码包读取行号映射，`--disable-abstract-param` 禁止额外输出抽象方法参数名文件。

## 归属与许可

基于 [Sinytra/AutoRenamingTool](https://github.com/Sinytra/AutoRenamingTool)、[NeoForged/AutoRenamingTool](https://github.com/neoforged/AutoRenamingTool) 和 [ForgeAutoRenamingTool](https://github.com/MinecraftForge/ForgeAutoRenamingTool)。采用 [LGPL 2.1 许可](LICENSE)。
