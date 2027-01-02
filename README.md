# FastDFU

把旧版 Minecraft Java 版存档快速升级到 `26.4.1`，结果和原版一样，但快很多。

## 使用方法

先安装 **Java 25**。

1. 构建：

```bash
# Windows
.\gradlew.bat build

# Linux / macOS
./gradlew build
```

（也可以用 `python scripts/build.py` 或 `bash scripts/build.sh` 调用同一套 Gradle 构建。）

2. 升级存档（输出到新文件夹，不会改动原存档）：

```bash
java -jar build/fastdfu-standalone.jar --world 原存档路径 --out 新存档路径
```

`fastdfu-standalone.jar` 首次运行会自动把官方 `26.4.1` `server.jar` 下载并解压到系统临时目录（`temp`），校验完成后自动删掉原始 `server.jar` 再处理存档。

## 说明

- 仓库和生成的 jar 都不包含任何 Minecraft 官方文件或存档，官方文件只在本地下载使用。
- 详细说明、性能数据、全部参数、测试复现和文档目录见 [docs/overview.md](docs/overview.md)。
- 许可证：[MIT](LICENSE)