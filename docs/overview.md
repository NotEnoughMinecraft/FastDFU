# FastDFU 详细说明

面向 Minecraft Java Edition `26.4.1`（`world_version: 5141`）的高性能、与原版语义一致的存档升级引擎与验证工具链。

> **重要声明**：本仓库**不包含、不提交、不推送**任何 Minecraft 官方 jar、游戏资源、NBT 数据或存档文件。所有原版服务端 jar、测试存档、运行输出及构建产物均仅存于被 `.gitignore` 严格忽略的本地目录（`.local/`、`build/`），通过 `scripts/` 下的脚本可完全复现。

## 核心特性与加速设计

- **完整 `26.4.1` 升级管线**：实现 `FileFixerUpper`（`1493` / `4772` / `4773` / `4899`）、`WorldUpgrader`（`entities` → `poi` → `region`）、`--eraseCache`、`--recreateRegionFiles`、外部超大区块 `c.<cx>.<cz>.mcc` 与压缩格式 `1`（GZip）/ `2`（Zlib）/ `3`（Uncompressed）/ `4`（LZ4Block），并发现并修复了原版 `26.4.1` 的两个持久化 bug（见下）。
- **零 DFU 单遍直通升级器（Tier 3A）**：
  - `FastPath1_21_11`（`4671 → 5141`）：不加载 `DataFixers` / `SharedConstants` / `Log4j2`，单遍原地修改 `FastCompoundTag`（覆盖全部 23 个 `CHUNK`、16 个 `ENTITY_CHUNK`、6 个 `LEVEL` 与 `PLAYER` 修复；`POI_CHUNK` 在 `1.20.4+` 为 0 修复，采用 4 字节 `DataVersion` 二进制原地补丁）。
  - `FastPath1_20_6`（`3839 → 4671 → 5141`）：串联 `FastPath1_21_11`，零拷贝预扫描并支持安全回退至 DFU（真实 `1.20.6` 世界 `0` 次回退）。
- **通用 DFU 运行时加速（Tier 3B，覆盖 `1.9 → 26.4.1` 全部版本）**：
  - `DfuPatchAgent`：通过 Java 25 内置 `java.lang.classfile` 在内存中给 `Fold`、`Comp`、`Apply` 注入实例级缓存（不修改磁盘上的任何 jar），消除原版 DFU 高达 90–100% 的 `ConcurrentHashMap` 锁竞争。通过 `java -jar` 直接启动时，`FastDfuLauncher` 会在隔离的 `URLClassLoader` 中自动应用同一套字节码优化，无需手动传递 `-javaagent`。
  - `FastNbtOps`（`fromVersion >= 1452` 自动启用，经全量 454 个 fixer 常量池审计证明安全）。
  - 融合 `1493` `LegacyStructureFileFix` 至主区块通道（避免二次读写），省去 `CopyOnWriteFileSystem` 对未变动 `.mca` 的冗余复制。
  - 跳过 `Log4j2` 初始化、`SharedConstants.tryDetectVersion()` 与 `DataFixers.optimize()`，并支持未签名 `build/fastdfu.jar` 的 Java 25 `-XX:AOTCache`。
- **高性能 I/O、压缩与 NBT 引擎**：
  - **Panama FFM `libdeflate 1.19`**：零 C 胶水调用原生 zlib 编解码（默认 L4，支持 L1 / L6 / `-1` JDK 原生等价模式），`lz4-java` 支持压缩 ID `4`。
  - **无碎片批量 `.mca` I/O + LPT 多核调度**：单次顺序读、并行解码/升级/压缩、从 sector 2 起紧凑重排、单次临时文件原子替换（无原版 `DSYNC` 逐区块屏障）。
  - **`FastNbt` + `FastNbtIo`**：零拷贝数组切片、栈复用精确尺寸 `FastCompoundTag`（151 键缓存命中率 `1.12.2` `99.36%` / `1.21.11` `96.66%`）、线程局部 `StringValueCache`、完整 Modified UTF-8 / CESU-8 与 `StringFallbackDataOutput` 兼容。

## 实测性能与一致性（4 vCPU Xeon @ 2.30 GHz，deflate L4，AOT）

| 存档版本 | 区块数 | FastPath / 回退 | 原版 `total` / `upgrade` | FastDFU `total` / `pipeline` | 加速比（`total` / `pipe`） | 吞吐（`pipe`） | 峰值 RSS | 语义一致 |
|---|---:|---:|---:|---:|---:|---:|---:|---|
| `1.12.2` (`1343`) | 625 | `0` / `0` | 37.28 s / 20.47 s | **14.06 s / 10.68 s** | **2.7× / 1.9×** | 58.5 ch/s | 1,849 MiB | **625/625** |
| `1.16.5` (`2586`) | 1,932 | `0` / `0` | 51.83 s / 26.11 s | **10.79 s / 7.70 s** | **4.8× / 3.4×** | 250.9 ch/s | 1,769 MiB | **1,932/1,932** |
| `1.20.4` (`3700`) | 4,404 | `0` / `0` | 62.44 s / 43.36 s | **8.78 s / 5.80 s** | **7.1× / 7.5×** | 758.7 ch/s | 1,292 MiB | **4,404/4,404** |
| `1.20.6` (`3839`) | 4,120 | `4,119` / `0` (+1 POI) | 72.34 s / 47.06 s | **2.59 s / 0.80 s** | **28.0× / 58.6×** | **5,126.9 ch/s** | 388 MiB | **4,120/4,120** |
| `1.21.11` (`4671`) | 4,122 | `4,122` / `0` | 61.58 s / 44.05 s | **0.94 s / 0.78 s** | **65.4× / 56.5×** | **5,287.2 ch/s** | **264 MiB** | **4,122/4,122** |
| `1.21.11-large` (`4671`) | 9,172 | `9,135` / `0` (+37 POI) | 112.40 s / 93.33 s | **1.67 s / 1.51 s** | **67.4× / 61.9×** | **6,084.3 ch/s** | **353 MiB** | **9,172/9,172** |
| `26.4.1` (`5141`, 跳过) | 4,137 | `0` / `0` | — | **0.31 s / 0.18 s** | — | **22,561.8 ch/s** | **173 MiB** | **4,137/4,137** |

- 全部 7 个真实存档共 **28,512 / 28,512** 区块语义完全一致（`0` mismatch、`0` error）。
- 确定性验证（`--fixed-epoch-ms` + `--strict-all-meta`）：`1.20.4`（`45/45` 文件、`4,404/4,404` 区块）与 `1.21.11`（`57/57` 文件、`4,122/4,122` 区块）均达成 **100% 原始字节一致**。
- 6 个升级后存档通过真实原版 `26.4.1` 服务端启动检查（`exit=0`，`bad_lines=0`）。
- 4 个 Java 单测套（624 项断言）与 Python `test_verify_diff.py`（17 项断言）全部通过。
- 验证过程发现并规避了原版 `26.4.1` 的两个真实 bug：
  1. 未传 `--recreateRegionFiles` 时，`RegionStorageUpgrader.upgrade()` 在 `storage.close()` 前未 join `previousWriteFuture`，导致 `.mca` 最后一个区块写入被静默丢弃；
  2. 传入 `--recreateRegionFiles` 时，外部超大区块 `new_region/c.<cx>.<cz>.mcc` 未被移回 `region/` 且旧 `.mcc` 残留。

完整基准数据、消融实验与 10 个边缘样本报告见 [benchmark-and-verification.md](benchmark-and-verification.md)。

## 环境要求

- Windows / Linux / macOS（使用 Gradle Wrapper `9.9.4` 跨平台构建；基准测试环境为 Ubuntu 24.04 x86_64）
- OpenJDK 25（编译/运行 FastDFU 及 `26.4.1`）；OpenJDK 21（仅用于生成 `1.12.2`–`1.21.11` 原版测试存档）
- Python 3（可选，仅 `scripts/build.py` 包装入口及验证/边缘样本脚本需要，标准库零依赖）
- `libdeflate`（可选，如 Ubuntu 包 `libdeflate-dev` / `libdeflate0`；不可用时自动回退至 JDK `Deflater`/`Inflater`）

## 构建与使用

### 1. 使用 Gradle 构建可执行 JAR

项目使用 Gradle Wrapper `9.9.4`（Java 25 toolchain），构建时会自动按需下载并 SHA-1 校验 MC `26.4.1` `server.jar` 到 `.local/mc/26.4.1/`（离线环境可加 `--offline` 或 `-PfetchVanilla=false`）。

```bash
# Windows
.\gradlew.bat build aotCache

# Linux / macOS
./gradlew build aotCache

# 兼容入口（转发到 gradlew / gradlew.bat）
python scripts/build.py --test --aot
bash scripts/build.sh --test --aot
```

常用 Gradle 任务与属性：

- `./gradlew assemble`：编译并打包 `build/fastdfu.jar` 与 `build/fastdfu-standalone.jar`（不跑单测）
- `./gradlew test`：编译并运行全部 4 个 Java 独立单测套件（`IoCodecTest`、`FastNbtTest`、`FastPath1_21_11Test`、`FastPath1_20_6Test`）
- `./gradlew build`：`assemble` + `test`
- `./gradlew aotCache`：生成 Java 25 AOT 缓存 `build/fastdfu.aot`
- `./gradlew prepareVanilla`：单独下载并解压 `.local/mc/26.4.1/unpacked`
- `-PnoStandalone=true`：跳过 `build/fastdfu-standalone.jar`
- `-PmcDir=<dir>` / `-PmcUnpacked=<dir>`：覆盖默认 `.local/mc` 路径
- `-PfetchVanilla=false` 或 `--offline`：禁止自动下载官方 `server.jar`

构建完成后会生成两个轻量可执行 jar（均不包含任何 Mojang 官方文件，且被 `.gitignore` 忽略）：

- `build/fastdfu-standalone.jar`（带 `FastDFU-Auto-Download: true` manifest）：可复制到任意目录直接运行。若本地未发现 `.local/mc/26.4.1/` 且系统临时目录也没有缓存，首次启动会自动从 Mojang 官方清单下载 `26.4.1` `server.jar` 到系统临时目录（`java.io.tmpdir`），校验 SHA-1 并解压所需 jar 后立即删除原始 `server.jar`，再执行存档升级（不会启动原版服务端进程）。
- `build/fastdfu.jar`：纯本地模式可执行 jar；自动寻找 `.local/mc/26.4.1/`（或通过 `FASTDFU_MC_UNPACKED` / `-Dfastdfu.mcUnpacked` 指定，若存在本地 `server.jar` 会解压到系统临时目录），不主动联网下载；同时兼容 `-javaagent`、`-cp` 与 `-XX:AOTCache`。

### 2. 直接启动 JAR

```bash
# 单文件直接启动（任意平台、任意目录，缺失官方 jar 时自动下载到 temp）
java -jar build/fastdfu-standalone.jar \
  --world /path/to/input_world \
  --out /path/to/output_world \
  --threads 4 \
  --deflate-level 4

# 轻量 jar 启动（仅使用本地 .local/mc/26.4.1/，不联网）
java -jar build/fastdfu.jar --world /path/to/input_world --out /path/to/output_world
```

直接启动的 manifest 已包含 `Enable-Native-Access: ALL-UNNAMED`，且启动器会自动在隔离类加载器中应用 `DfuPatchAgent` 字节码优化并关闭 `Log4j2` 状态日志，无需附加额外 JVM 参数。若不传参数或传 `--help` 会打印完整 CLI 参数列表；如需覆盖临时缓存目录或关闭自动下载，可使用 `-Dfastdfu.cacheDir=<dir>`（或 `FASTDFU_CACHE_DIR`）与 `-Dfastdfu.autoDownload=false`（或 `FASTDFU_AUTO_DOWNLOAD=false`）。

### 3. 高级模式（`-javaagent` + `-XX:AOTCache`）

追求极限冷启动速度（用于基准测试）时，可继续使用轻量 `build/fastdfu.jar` 配合 AOT 缓存：

```bash
# Linux / macOS
MC_CP=".local/mc/26.4.1/unpacked/META-INF/versions/26.4.1/server-26.4.1.jar:$(find .local/mc/26.4.1/unpacked/META-INF/libraries -name '*.jar' | paste -sd: -)"
java --enable-native-access=ALL-UNNAMED \
  -Dlog4j2.statusLoggerLevel=OFF \
  -javaagent:build/fastdfu.jar \
  -XX:AOTCache=build/fastdfu.aot \
  -cp "build/fastdfu.jar:$MC_CP" \
  net.notenoughminecraft.fastdfu.cli.FastDfuMain \
  --world /path/to/input_world \
  --out /path/to/output_world \
  --threads 4 \
  --deflate-level 4
```

### 4. 完整验证与基准复现（Linux）

```bash
bash scripts/fetch-vanilla.sh
./gradlew build aotCache
bash scripts/gen_vanilla_worlds.sh
python3 scripts/gen_edge_cases.py
bash scripts/run_vanilla_upgrade.sh --recreate-region-files 1.21.11
bash scripts/run_e2e_suite.sh --boot-check
```

## 文档索引

- [overview.md](overview.md)：项目详细说明、构建与运行方式、文档及脚本索引（本文件）
- [vanilla-26.4.1-upgrade-spec.md](vanilla-26.4.1-upgrade-spec.md)：原版 `26.4.1` 升级行为与 `FileFixerUpper` / `WorldUpgrader` 干净室规范
- [performance-analysis.md](performance-analysis.md)：`datafixerupper:11.0.22` 瓶颈分析、`libdeflate` Panama FFM 基准与分层架构蓝图
- [fastpath-1.21.11-spec.md](fastpath-1.21.11-spec.md)：`1.21.11 (4671) → 26.4.1 (5141)` 直通修复规范
- [fastpath-1.20.6-spec.md](fastpath-1.20.6-spec.md)：`1.20.6 (3839) → 1.21.11 (4671)` 直通修复规范
- [benchmark-and-verification.md](benchmark-and-verification.md)：最终静默 VM 基准、确定性、10 类边缘样本、原版 bug 与服务端启动验证报告

## 脚本说明

- `gradlew` / `gradlew.bat`：Gradle Wrapper `9.9.4` 入口（主构建方式）
- `scripts/build.py`：`gradlew` / `gradlew.bat` 的跨平台 Python 包装脚本
- `scripts/build.sh`：`scripts/build.py` 的 shell 入口包装脚本
- `scripts/fetch-vanilla.sh`：拉取并校验多版本官方服务端 jar 到 `.local/mc/`
- `scripts/gen_vanilla_worlds.sh`：用真实原版服务端生成 `1.12.2`–`26.4.1`（及 `1.21.11-large`）确定性测试存档
- `scripts/gen_edge_cases.py`：生成 10 类边缘样本存档（全编码、`.mcc` 超大区块、混合 `DataVersion`、POI 缺失版本、稀疏/损坏头、NBT 边界、`FileFixerUpper` 压力、清缓存、自定义维度）
- `scripts/run_vanilla_upgrade.sh`：执行原版 `26.4.1 --forceUpgrade` 基准并记录阶段耗时
- `scripts/verify_diff.py` & `scripts/test_verify_diff.py`：零依赖 Python 严格逐标签 / 逐 IEEE-754 bit / 逐字节 diff 校验器及其单测
- `scripts/run_e2e_suite.sh`：一键复现完整 E2E 一致性、性能基准、确定性及原版服务端启动检查
