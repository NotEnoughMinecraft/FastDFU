# FastDFU

面向 Minecraft Java Edition `26.4.1`（`world_version: 5141`）的高性能、与原版语义一致的存档升级引擎与验证工具链。

> **重要声明**：本仓库**不包含、不提交、不推送**任何 Minecraft 官方 jar、游戏资源、NBT 数据或存档文件。所有原版服务端 jar、测试存档、运行输出及构建产物均仅存于被 `.gitignore` 严格忽略的本地目录（`.local/`、`build/`），通过 `scripts/` 下的脚本可完全复现。

## 核心特性与加速设计

- **完整 `26.4.1` 升级管线**：实现 `FileFixerUpper`（`1493` / `4772` / `4773` / `4899`）、`WorldUpgrader`（`entities` → `poi` → `region`）、`--eraseCache`、`--recreateRegionFiles`、外部超大区块 `c.<cx>.<cz>.mcc` 与压缩格式 `1`（GZip）/ `2`（Zlib）/ `3`（Uncompressed）/ `4`（LZ4Block），并发现并修复了原版 `26.4.1` 的两个持久化 bug（见下）。
- **零 DFU 单遍直通升级器（Tier 3A）**：
  - `FastPath1_21_11`（`4671 → 5141`）：不加载 `DataFixers` / `SharedConstants` / `Log4j2`，单遍原地修改 `FastCompoundTag`（覆盖全部 23 个 `CHUNK`、16 个 `ENTITY_CHUNK`、6 个 `LEVEL` 与 `PLAYER` 修复；`POI_CHUNK` 在 `1.20.4+` 为 0 修复，采用 4 字节 `DataVersion` 二进制原地补丁）。
  - `FastPath1_20_6`（`3839 → 4671 → 5141`）：串联 `FastPath1_21_11`，零拷贝预扫描并支持安全回退至 DFU（真实 `1.20.6` 世界 `0` 次回退）。
- **通用 DFU 运行时加速（Tier 3B，覆盖 `1.9 → 26.4.1` 全部版本）**：
  - `DfuPatchAgent`：通过 Java 25 内置 `java.lang.classfile` 在内存中给 `Fold`、`Comp`、`Apply` 注入实例级缓存（不修改磁盘上的任何 jar），消除原版 DFU 高达 90–100% 的 `ConcurrentHashMap` 锁竞争。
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

完整基准数据、消融实验与 10 个边缘样本报告见 [docs/benchmark-and-verification.md](docs/benchmark-and-verification.md)。

## 环境要求

- Linux x86_64（已在 Ubuntu 24.04 验证）
- OpenJDK 25（编译/运行 FastDFU 及 `26.4.1`）；OpenJDK 21（仅用于生成 `1.12.2`–`1.21.11` 原版测试存档）
- `libdeflate`（如 Ubuntu 包 `libdeflate-dev`；不可用时自动回退至 JDK `Deflater`/`Inflater`）
- Python 3.12（标准库零依赖，用于校验与边缘样本脚本）

## 快速复现与使用

```bash
# 1. 下载并 SHA1 校验官方服务端 jar 到本地 gitignored 目录 .local/mc/
./scripts/fetch-vanilla.sh

# 2. 编译 FastDFU，运行全部 Java 单测，并生成 Java 25 AOT 缓存
./scripts/build.sh --test --aot

# 3. 运行 FastDFU 升级存档（输出到独立目录，不修改源存档）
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

# 4. 生成真实原版测试存档、边缘样本、原版基准并运行完整 E2E 验证套件
./scripts/gen_vanilla_worlds.sh
./scripts/gen_edge_cases.py
./scripts/run_vanilla_upgrade.sh --recreate-region-files 1.21.11
./scripts/run_e2e_suite.sh --boot-check
```

## 文档索引

- [docs/vanilla-26.4.1-upgrade-spec.md](docs/vanilla-26.4.1-upgrade-spec.md)：原版 `26.4.1` 升级行为与 `FileFixerUpper` / `WorldUpgrader` 干净室规范
- [docs/performance-analysis.md](docs/performance-analysis.md)：`datafixerupper:11.0.22` 瓶颈分析、`libdeflate` Panama FFM 基准与分层架构蓝图
- [docs/fastpath-1.21.11-spec.md](docs/fastpath-1.21.11-spec.md)：`1.21.11 (4671) → 26.4.1 (5141)` 直通修复规范
- [docs/fastpath-1.20.6-spec.md](docs/fastpath-1.20.6-spec.md)：`1.20.6 (3839) → 1.21.11 (4671)` 直通修复规范
- [docs/benchmark-and-verification.md](docs/benchmark-and-verification.md)：最终静默 VM 基准、确定性、10 类边缘样本、原版 bug 与服务端启动验证报告

## 脚本说明

- `scripts/fetch-vanilla.sh`：拉取并校验官方服务端 jar 到 `.local/mc/`
- `scripts/build.sh`：编译打包未签名 `build/fastdfu.jar`，支持 `--clean` / `--test` / `--aot`
- `scripts/gen_vanilla_worlds.sh`：用真实原版服务端生成 `1.12.2`–`26.4.1`（及 `1.21.11-large`）确定性测试存档
- `scripts/gen_edge_cases.py`：生成 10 类边缘样本存档（全编码、`.mcc` 超大区块、混合 `DataVersion`、POI 缺失版本、稀疏/损坏头、NBT 边界、`FileFixerUpper` 压力、清缓存、自定义维度）
- `scripts/run_vanilla_upgrade.sh`：执行原版 `26.4.1 --forceUpgrade` 基准并记录阶段耗时
- `scripts/verify_diff.py` & `scripts/test_verify_diff.py`：零依赖 Python 严格逐标签 / 逐 IEEE-754 bit / 逐字节 diff 校验器及其单测
- `scripts/run_e2e_suite.sh`：一键复现完整 E2E 一致性、性能基准、确定性及原版服务端启动检查

## License

[MIT](LICENSE)