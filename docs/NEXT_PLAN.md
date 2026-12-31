# Minimal Backup · 还原与额外文件验收

2026-12-30 · `main` · 已完成 M1 架构简化（固定基线 `7889bd6` 后移除独立服同 JVM 重启与保活代码，独立服统一改为外部重启 + 库内 `restore.marker`；保留单机/局域网本地世界重载；修复 4 个 Fabric 节点 `fabric-api` 依赖对齐与 NeoForge 26.3 `iconFile` 警告）。

## 证据与边界

- **独立服还原（M1 简化后）：** 独立服严格依赖外部重启与库内 `restore.marker`：校验目标 → 可选 `pre-restore` 检查点 → 写入 `restore.marker` → 以可读提示（本地化 + 英文回退，兼容原版客户端）断开全部玩家 → 正常 `server.halt(false)` 退出；下次外部进程启动前由 `resumeMarker` 自动武装并应用覆盖读、强制刷盘并清理 `restore.marker`。已删除 `restore.restartMode` 配置键（旧 TOML 中的残留键自动静默忽略）。
- **单机 / 局域网：** 保留整合服本地重载（局域网房主本地重开世界，访客收到可读断线提示）。待 Phase 2 GUI 实机回归验证单机重载与 F9 时间树。
- **M1 自动化与无头独立服实机验证（2026-12-30）：** `build.sh`、`test-config-parity.sh`、`test-node-parity.sh`、8 节点 `gradle build buildAndCollect`、`test-package.sh`、`test-hooks.sh` 全通过；`26.3-neoforge`、`1.21.1-neoforge`、`26.3-fabric` 在隔离 `/tmp/mb-test-<node>` 完成 JVM #1（建点/预览/确认/干净退出 + `restore.marker`）→ JVM #2（外部重启还原方块与计分板 + 清理 `restore.marker`）→ JVM #3（冷启动持久化 + `armed=no`）实机闭环，同时验证了 `26.3-neoforge` 无 `logoFile` 警告、`26.3-fabric` 运行时加载 `fabric-api 0.169.0+26.3`、以及旧 TOML 含 `restartMode = "AUTO"` 时正常静默忽略。
- **额外文件备份（M2 P0–P4 工程与无头实机验证已完成，默认仍 `backup.copyJson=false`）：**
  - **P0/P1：** 新增 `ConfigMigration` 在加载器补默认值前检测缺失键 / 显式旧 `copyJson=true`（不自动扩大到 SNBT）/ 显式 `false`；冷启动遇到非法规则自动停用额外捕获并报告错误，热重载遇到非法规则拒绝并保留上次有效策略；每次建点冻结单份不可变 `ExtraFileConfig`。
  - **P2：** 新增 `ExtraFileTransaction`（`extra/restore.tx` 带 SHA-256 校验）持久化世界身份、槽位、操作清单与进度；写回前复核指纹，中途写入/删除失败时保留现场并受 GC 保护，下次启动于世界打开前幂等续做；损坏日志拒绝打开半恢复世界；8 节点早加载在 `LevelStorageSourceMixin` 读取 `level.dat` 时触发（并可在 `ModConfig.Type.SERVER` 加载前直接读取磁盘规则），早于玩家/进度与 FTB 模组读取。
  - **P3：** 新增 `ExtraFileTracker`（`WatchService` + 纳秒级 stat/ctime/2s racy-clean 缓存 + 不可变父清单缓存）及可复现基准 `bench/extra-file-bench.sh`（2,000 × 4 KiB 文件，120 轮无变化保存：`copyJson=true` p50=2.607 ms / p95=3.817 ms，相对真 `OFF` 基准主线程增量 **p95=3.502 ms < 5 ms**，0 新对象；同时间戳同大小改写、监听漏报/溢出回退、500 文件批量删除与 502 文件事务恢复全通过）。
  - **P4：** 已在隔离 `/tmp/mb-ftb-run` 上以真实 `1.21.1-neoforge` 独立服 + `FTB Library 2101.1.41` + `FTB Teams 2101.1.12` + `FTB Quests 2101.1.42` + `FTB Chunks 2101.1.25` + `Architectury 13.0.12` 完成 6-JVM 实机闭环（`S1` Alpha+Beta → `S2` +Gamma → 还原 `S1` 并验证 FTB 加载前物化与 `serverconfig/` 未被覆盖 → 分支 `S3` +Delta → 冷启动 GC 与 `verify S1/S2/S3` 全 0 失败 → 还原 `S2` → 还原 `S3` → 最终冷启动 `armed=no`）。待后续补真实双人 GUI 客户端领奖/领地联机验收后再评估默认开启。

## 执行顺序

1. [x] **M1 固定基线、架构简化与依赖修复。** 固定基线提交（`7889bd6`）；移除独立服同 JVM 重启/保活/`restore.restartMode` 并保留单机本地重载；对齐 4 个 Fabric 节点 `deps.fabric_api`；NeoForge 26.3 改用 `iconFile` 消除 `logoFile` 弃用警告；全部自动化套件与 8 节点构建/包检查通过。
2. [x] **M1 无头独立服外部重启与冷启动实机验证。** 在隔离 `/tmp/mb-test-<node>` 完成 `26.3-neoforge`、`1.21.1-neoforge`、`26.3-fabric` 完整三 JVM（还原退出 → 外部重启 → 冷启动）方块/计分板/`restore.marker`/`armed=no` 闭环验证。（Phase 2 补单机 GUI 重载与 F9 时间树实机验证。）
3. [x] **M2 补额外文件 P0/P1。** 实现加载器补默认值前的 TOML 迁移识别（区分缺键/旧 `true`/`false`，旧 `true` 不自动增加 SNBT）、冷启动非法规则停用捕获、热重载保留上次有效规则与单点冻结规则，并补齐单测。
4. [x] **M2 完成 P2 持久化事务与破坏性回归。** 实现 `extra/restore.tx` 持久化事务与幂等续做，完成写/删中断注入、指纹变化拒绝、GC 保护未完成事务对象、损坏日志拒绝半恢复世界打开、在线与 CLI 一致性及 8 节点早加载时序审计与验证。
5. [x] **M2 P3 增量扫描基准与 P4 无头 FTB 实机验证。** 2,000 × 4 KiB 基准达成主线程增量 p95 < 5 ms 且 0 新对象；`1.21.1-neoforge` 真实 FTB 独立服完成 S1/S2/S3 分支、GC、冷启动与 `serverconfig/` 保护 6-JVM 闭环。（剩余：Phase 2 单机/双人 GUI 实机回归，通过后再单独评估默认开启 `backup.copyJson`。）

## 额外文件的实现约束与验收预算

- 配置迁移必须区分缺键与显式选择，旧 true 不自动增加 SNBT。冷启动规则无效时停止额外捕获并报告，热重载失败保留上次有效规则。每个快照冻结一份规则。
- 仅处理世界内普通文件，跳过链接。按目标清单与当前许可范围的交集还原。OFF、缺失清单或旧库缺项均不能作为删除依据。旧库按目标祖先链读取。清单与对象先于时间线索引发布。
- 写回前持久化世界身份、槽位、操作清单和进度。确认后影响变化须重新预览。保留未完成事务所需对象，重启先恢复事务，再允许世界加载。失败时保留现场，使用升级前配套的世界和库副本回退。
- 以 2,000 个约 4 KiB 文件预热后测至少 100 次无变化保存，对比关闭功能时的主线程增量，目标 p95 小于 5 ms 且无新增内容对象。另测同时间戳改写、批量删除、磁盘不足、监听漏报。记录冷启动、队列峰值与端到端耗时。
- 双人 FTB 在领奖前建 S1，领奖换队后建 S2，回到 S1 再建 S3。GC 和冷启动后分别还原 S2/S3，核对奖励、队伍、领地和进度，确保 serverconfig 未被覆盖。

## 实机测试与验收

> 适用范围：当前源码/内置 jar `0.1.0`，8 个 Stonecutter 节点（见第 2 节）。
> 目标：覆盖存储引擎、捕获、快照管理、保留/GC、JSON 归档、全量基线、命令与权限、时间树 UI、单机/局域网/独立服还原、重启策略与参数保真、库归属校验、离线 CLI、Codec API 与全部限制项。

## 1. 文档约定

- 结果：`PASS` / `FAIL` / `BLOCKED` / `NA`；失败必须带服务端/客户端日志片段、截图、命令输出。
- 优先级：`P0` 发布阻断；`P1` 重要功能/配置；`P2` 边界/异常/兼容。
- 所有实机测试必须使用**隔离测试世界与隔离 `gameDir`**，不得使用日常存档；跨版本还原是明确非目标，同一存档不要用不同 MC 版本互相还原。
- 除非用例说明，操作均在「原始/还原目标」两个已保存快照之间进行；用固定坐标方块 + 计分板 + 玩家背包/位置作为数据核对四件套。

**与 README 旧描述不一致处以当前源码为准：** 时间树 UI 只有 新建/恢复/改名/校验/删除/刷新/完成/设置，**没有 GC/Baseline/Disarm 按钮**（这些仅命令行提供）；设置页只有 `ui.showTombstones`，不含按键或动画选项（按键在 `选项 → 控制` 改绑）；封面缩略图仅整合服务端同 JVM（单人/局域网房主）生成，专用服务端无封面。

**当前工作树的额外文件实现（2026-12-29 核对）：** 当前运行时仍使用 `backup.copyJson` 作为开关（默认 `false`），没有 `copyExtraFiles` 键；开关打开时按 `backup.extraFileExtensions` 递归扫描普通文件，默认后缀为 JSON，默认排除 `datapacks/**`、`serverconfig/**`、`generated/**`。新快照写 `FULL`/`OFF` 清单和 SHA-256 内容寻址的压缩对象；旧 JSON 版本保持只读兼容。`BackupRuntime`、`BackupService` 和离线 CLI 已接入新存储；恢复预览统计新增/替换/删除/未变/跳过文件，删除或部分覆盖需要二次确认，确认指纹会在还原前复核。**仍未完成的部分：** 旧配置键迁移、恢复中断后的持久化多文件事务/继续恢复，以及各加载器的早期加载时序和真实客户端验收；因此 `copyJson` 默认仍关闭。`JSON-*` 用例按此工作树实现执行，不再按旧版一层 JSON 路径或 `.json/<slot>.zst` 目录判断。

## 本轮执行报告（2026-12-29）

| 阶段 | 结果 | 证据 / 限制 |
| --- | --- | --- |
| 纯 Java 引擎与配置测试 | PASS | `build.sh`：E1–E17、H0–H3 全通过；包含新 `ExtraFilePolicy` / `ExtraFileStore` 用例。JDK 25.0.3-Graal。 |
| 八节点静态一致性 | PASS | `test-config-parity.sh`、`build.sh` 内的 node parity 均通过。 |
| 当前包结构检查 | PASS | 本轮 Gradle build 后再次运行 `test-package.sh`，八节点均通过。 |
| Minecraft artifact 钩子测试 | PASS | `test-hooks.sh` 对现存 NeoForge/Forge artifacts（26.3、1.21.4、1.21.1、1.20.1 Forge）逐节点编译并通过 H3–H9、恢复交易/重启策略用例；属无玩家自动化。 |
| Gradle 全量构建 | PASS | Gradle 9.8.0 / Java 25，`./gradlew build --no-daemon` 成功；8 个节点产物构建，98 个任务中 22 执行、76 up-to-date。Stonecutter 的 test tasks 显示 `SKIPPED`；另行运行的 `build.sh`、`test-config-parity.sh`、`test-package.sh`、`test-hooks.sh` 结果见上。 |
| CUA / 游戏内实测 | 8 节点启动冒烟全覆盖；功能计划部分完成 | 8 个 Stonecutter 节点均分别通过 Gradle `runClient` 到主菜单，并由 CUA 核验；26.3 NeoForge 另完成配置页、时间树、`/backup status`、手动 S6 与 verify。还原/专用服矩阵仍待测。 |

本轮 8 个节点均完成客户端主菜单启动冒烟；只有 26.3 NeoForge 继续进入世界验证配置、UI 与快照命令，深度世界内/还原用例尚未覆盖各节点。实机运行于开发目录 `minimal-backup/run`；`New World` 是本轮测试世界，但该 `gameDir` 并非全新隔离目录（此前已有 `fa` 世界），因此记为环境偏差，不能按完全隔离环境覆盖退出标准。各节点集成服/专用服务端与完整还原矩阵待测。

### 实机执行进度

| 用例 | 结果 | 本轮观察 / 证据 |
| --- | --- | --- |
| CORE-01（26.3 NeoForge） | PASS（客户端 + 集成服启动） | `:26.3-neoforge:runClient` 到客户端主菜单并进入新建 `New World`；加载 Minimal Backup 0.1.0、NeoForge 26.3.0.119、UILib 22.1.0。世界进入后日志 `backup runtime ready: world=New World snapshots=0 ...`。 |
| CORE-02（26.3 NeoForge） | PASS | `run/config/minimalbackup-server.toml` 含 backup/restore/debug 全部配置；`minimalbackup-client.toml` 的 `ui.showTombstones=false`。 |
| UI-01 / CORE-08（26.3 NeoForge + UILib） | PASS（基础界面） | F9 打开时间树；配置按钮打开只含 `Show deleted: off` 的设置页，切换为 on 后 `minimalbackup-client.toml` 即写成 `showTombstones = true`。截图 `/tmp/minimal-f9.png`、`/tmp/minimal-config-screen.png`、`/tmp/minimal-config-toggled.png`。 |
| 自动触发观察 | PASS（观察） | 初始世界加载缓冲达到 67,118,436 logical bytes 后自动创建 `S1`（displayName `change-set limit`，entries=2564）；日志 `created S1 gen=1 ...`，库在 `run/mbackups/New World/minimalbackup_snapshots`。这是阈值自动点，不算手动 `SNAP-01` 通过。 |
| `/backup status`（26.3 NeoForge） | PASS | CUA 通过斜杠键打开命令输入并注入文本；回执显示 `world=New World snapshots=5 head=S5 ... armed=no`。截图 `/tmp/minimal-status-result.png`。 |
| 手动快照（26.3 NeoForge） | PASS | 执行 `/backup create cua-manual-20261229`，回执 `Created S6 entries=594 logical=19659790 physical=79411`；S6 在时间树滚动到底后显示名称、Generation 6、594 files、创建者 Dev。截图 `/tmp/minimal-create-result.png`、`/tmp/minimal-tree-s6.png`。 |
| `/backup verify S6`（26.3 NeoForge） | PASS（保留缺项计数） | 回执 `Verified S6: targets=1793 present=1764 absent=29 passThrough=0 failures=0`；`BackupService.verify` 以 `failures==0` 返回成功，故将 absent 原样记录为单独计数而非损坏。轮转日志 `run/logs/2026-12-29-5.log.gz`，截图 `/tmp/minimal-verify-result.png`。 |
| `runClient` 复跑收尾 | PASS | 默认 Java 21 的一次启动在 Loom 配置阶段因要求 Java 25 而失败；切换到 JDK 25.0.3-Graal 后，客户端进入世界并用 Save and Quit 退出，Gradle `BUILD SUCCESSFUL`（18 tasks，4 executed，14 up-to-date）。 |
| CORE-01（26.3 Fabric） | PASS（主菜单冒烟） | `:26.3-fabric:runClient` 正常到主菜单；Fabric Loader 0.20.1，加载 56 mods（含 Minimal Backup、UILib、ForgeConfigAPIPort）。截图 `/tmp/minimal-263-fabric.png`。 |
| CORE-01（1.21.4 NeoForge） | PASS（主菜单冒烟） | `:1.21.4-neoforge:runClient` 正常到主菜单；NeoForge 21.4.161，Mod List 含 Minimal Backup，3 mods。截图 `/tmp/minimal-1214-neoforge.png`。 |
| CORE-01（1.21.4 Fabric） | PASS（主菜单冒烟） | `:1.21.4-fabric:runClient` 正常到主菜单；Fabric Loader 0.16.14，加载 54 mods，含 Minimal Backup；该节点没有 UILib，符合计划。启动日志有 resource-pack compatibility 提示。截图 `/tmp/minimal-1214-fabric.png`。 |
| CORE-01（1.21.1 NeoForge） | PASS（主菜单冒烟） | `:1.21.1-neoforge:runClient` 正常到主菜单；NeoForge 21.1.251，Mod List 含 Minimal Backup、UILib 9.0.0、Architectury，5 mods。截图 `/tmp/minimal-1211-neoforge2.png`。 |
| CORE-01（1.21.1 Fabric） | PASS（主菜单冒烟） | `:1.21.1-fabric:runClient` 正常到主菜单；Fabric Loader 0.16.14，加载 58 mods（含 Minimal Backup、UILib、ForgeConfigAPIPort）。截图 `/tmp/minimal-1211-fabric.png`。 |
| CORE-01（1.20.1 Fabric） | PASS（主菜单冒烟） | `:1.20.1-fabric:runClient` 正常到主菜单；Fabric Loader 0.15.11，加载 50 mods（含 Minimal Backup、UILib、ForgeConfigAPIPort、Architectury）。截图 `/tmp/minimal-1201-fabric.png`。 |
| CORE-01（1.20.1 Forge） | PASS（主菜单冒烟） | `:1.20.1-forge:runClient` 正常到主菜单；Forge 47.3.0 / Java 17，屏幕显示 5 mods loaded，含 Minimal Backup。截图 `/tmp/minimal-1201-forge.png`。 |
| Fabric API 运行时版本观察 | WARN（依赖版本需复核） | Fabric 各节点启动日志显示 aggregate `fabric-api` 版本为 1.20.1 `0.83.0+1.20.1`、1.21.1 `0.116.3+1.21.1`、1.21.4 `0.110.5+1.21.4`、26.3 `0.161.0+26.3`，低于 `stonecutter.properties.toml` 中声明的 `0.92.11`/`0.116.17`/`0.119.4`/`0.169.0`。26.3 `runtimeClasspath` 图显示 ForgeConfigAPIPort 带入 `fabric-api:0.161.0+26.3`，而 API modules 另行解析；启动冒烟通过，但依赖版本对齐应单独复核。 |
| 启动提示 | WARN | NeoForge 提示 `minimalbackup` 使用已弃用的 `logoFile` 元数据键；客户端仍可继续进入主菜单与世界。另出现 NeoForge 自动修复 `minimalbackup-local.toml` 的提示。 |

代码基线：`a9e1629`，运行时包含本地未提交改动；自动化脚本编译/检查了当前工作树源码。`test-package.sh` 检查的是仓库中已有的 8 个 jar，不能证明这些 jar 包含本轮未提交改动。

## 2. 版本矩阵、依赖与构建产物

| 节点 | MC | 加载器版本 | Java | 运行依赖 | 时间树 UI |
| --- | --- | --- | --- | --- | --- |
| `1.20.1-fabric` | 1.20.1 | Fabric Loader `0.15.11+`、Fabric API `0.92.11+1.20.1` | 17 | ForgeConfigAPIPort `8.x`（必需） | 可选：UILib `0.3.6+`（旧版 UILib 可能另需 Architectury） |
| `1.20.1-forge` | 1.20.1 | Forge `47.3.0+`（范围 `[47,)`） | 17 | Forge 内置配置 | 可选：UILib `0.3.6+` |
| `1.21.1-fabric` | 1.21 / 1.21.1 | Fabric Loader `0.16.10+`、Fabric API `0.116.17+1.21.1` | 21 | ForgeConfigAPIPort `21.1.6`（必需） | 可选：UILib `9.0.0+` |
| `1.21.1-neoforge` | 1.21 / 1.21.1 | NeoForge `21.1.251+`（范围 `[21.1,)`） | 21 | NeoForge 内置配置 | 可选：UILib `9.0.0+`（NeoForge 分类器） |
| `1.21.4-fabric` | 1.21.4 | Fabric Loader `0.16.14+`、Fabric API `0.119.4+1.21.4` | 21 | ForgeConfigAPIPort `21.4.3`（必需） | **无**：UILib 无 1.21.4 版本，命令/聊天 only（按 F9 仅显示安装提示） |
| `1.21.4-neoforge` | 1.21.4 | NeoForge `21.4.161+`（范围 `[21.4,)`） | 21 | NeoForge 内置配置 | **无**（同上） |
| `26.3-fabric` | 26.3 | Fabric Loader `0.20.1+`、Fabric API `0.169.0+26.3` | 25 | ForgeConfigAPIPort `26.3.1`（必需） | 可选：UILib `22.1.0+` |
| `26.3-neoforge` | 26.3 | NeoForge `26.3.0.119+`（范围 `[26.3,)`） | 25 | NeoForge 内置配置 | 可选：UILib `22.1.0+` |

产物：`build/libs/0.1.0/minimalbackup-<loader>-0.1.0+<mc>.jar`，共 8 个节点（Fabric/NeoForge 各 4，Forge 仅 1.20.1）；`zstd-jni` 已内嵌；UILib 不内嵌、可选；ForgeConfigAPIPort 不内嵌、Fabric 节点必需。

**自动化前置检查（实机前先跑并归档）：**

```bash
./build.sh                       # 纯 Java 引擎 + ConfigSchema + 共享恢复单测 + node parity
./tests/test-node-parity.sh      # 8 节点捕获 Mixin 钩子一致
./tests/test-config-parity.sh    # 8 节点配置构建器均来自 ConfigSchema
./tests/test-hooks.sh            # MC Artifact 钩子层 + 恢复/权限注入
./tests/test-package.sh          # 已构建 jar：Forge refmap、Fabric loader 下限、Mixin 配置
```

- 说明：`test-package.sh` 需要 8 个 jar 已生成；`test-hooks.sh` 需要先执行 `:1.21.1-neoforge:createMinecraftArtifacts` 并有 Gradle 缓存。构建环境按项目说明使用 JDK 25 + Gradle 9.8.0。其它细节见 `tests/README.md`。
- 所有自动化结果需在实机报告首页记录（区分：① 静态/单元测试、② 无玩家自动化、③ 真实客户端联机实测）。

## 3. 通用基础：加载、配置、权限、按键与入口（CORE/CFG/PERM/UI）

### 3.1 加载与配置

| ID | 优先级 | 步骤 | 预期结果 |
| --- | --- | --- | --- |
| CORE-01 | P0 | 对 8 个节点分别安装到对应隔离环境，启动客户端与专用服务端（单人/服务端各至少一次） | 正常启动到标题/控制台；模组列表显示 `Minimal Backup`；日志 `backup runtime ready: ...`（首次开服在 `SERVER_STARTED` 后）；无 Mixin/类加载/缺少依赖错误；Fabric 未装 ForgeConfigAPIPort 时应给出明确依赖缺失（反向确认依赖声明有效） |
| CORE-02 | P0 | 首次启动后检查配置目录 | 生成 `config/minimalbackup-server.toml` 与 `config/minimalbackup-client.toml`（Fabric 通过 ForgeConfigAPIPort 同样生成）；server 文件含 `backup.*`、`restore.*`、`debug.*` 全部键；client 文件含 `ui.showTombstones`；默认值与 `ConfigSchema` 一致（见下） |
| CORE-03 | P1 | 修改数值越界（如 `intervalMinutes=0`、`zstdLevel=99`、`retentionKeep=0`、`maxChangeSetKeys=1`）后重启或 `/backup reload` | 数值被钳制到合法范围（interval 1..1440、zstd 1..22、retention 1..1000000、maxChangeSetKeys 100..10000000 等）并日志 `config ... out of range; clamped to ...`；不崩溃 |
| CORE-04 | P1 | 将 `restore.restartMode` 写为非法值（如 `BOGUS`）或小写 `external` 后重启 | 非法值警告并回退 `AUTO`；小写 `external` 规范化接受为 `EXTERNAL`（`ConfigValues.coerceEnum`）；`/backup reload` 输出实际 `restartMode` |
| CORE-05 | P1 | 修改 server 配置（如 `triggerOnInterval`、`restartMode`、`enabled`）后执行 `/backup reload` | 聊天回执 `Reloaded server config: enabled=... captureOnRead=... restartMode=...`（实际读取验证）；无需重启服务器即可影响后续自动快照/还原预检与命令行为 |
| CORE-06 | P1 | 无 UILib 客户端：进入游戏按 `F9`（`打开时间树`） | 聊天提示 `安装 UILib 后可使用时间树；/backup 指令仍然可用。`（英文 `Install UILib to use the time tree; /backup commands still work.`）；无崩溃；1.21.4 两节点同样始终显示该提示 |
| CORE-07 | P1 | 检查控制设置 | `Minimal Backup` 分类下有 `打开时间树`（默认 F9）与 `创建备份`（默认未绑定）；把打开时间树改绑到其他键后仅新键生效；改绑在重启后保留 |
| CORE-08 | P1 | 配置屏幕/客户端配置文件：仅有 UILib 的节点从时间树 Config 按钮打开设置（见 UI-10）；直接编辑 `minimalbackup-client.toml` 的 `ui.showTombstones` | 配置屏幕仅显示 `显示已删除：开/关`（无按键设置项、无动画项）；切换立即写回 client toml 并在下次列表刷新/打开时影响墓碑显示；手改文件后 `/backup reload` 或重启同步到 ConfigHolder |

**server 配置默认值（`ConfigSchema`，界面注释以生成文件为准）：**

| 键 | 默认 | 范围/说明 |
| --- | --- | --- |
| `backup.enabled` | true | 自动写捕获与自动快照总开关；`/backup create` 由 `triggerOnManual` 单独控制 |
| `backup.intervalMinutes` | 30 | 1..1440；间隔快照周期 |
| `backup.triggerOnUnload` | true | 世界保存/卸载时建点（有缓冲变化时） |
| `backup.triggerOnInterval` | false | 定时建点 |
| `backup.triggerOnManual` | true | 允许 `/backup create` |
| `backup.maxChangeSetKeys` | 200000 | 100..10000000；缓冲键数超限自动建点 |
| `backup.maxChangeSetBytes` | 67108864 (64 MiB) | 1048576..4294967296；缓冲字节超限自动建点 |
| `backup.fullBaseline` | false | 首次空库自动全量基线导入 |
| `backup.copyJson` | false | 兼容保留的正式开关名；打开后启用递归额外文件归档，不只限 JSON |
| `backup.extraFileExtensions` | `["json"]` | 字符串列表；按文件名最后一段后缀（大小写不敏感）递归收集；规范化去重/去前导点/转小写；默认不包含 SNBT |
| `backup.extraFileExcludes` | `["datapacks/**", "serverconfig/**", "generated/**"]` | 字符串列表；世界相对路径 glob（`*` 单段、`**` 零或多段）；整组替换默认规则，追加时须保留默认三项；只扫描普通文件且跳过链接 |
| `backup.captureOnRead` | true | 首次读取目标时捕获基线 |
| `backup.retentionKeep` | 1000 | 1..1000000；至少保留快照数 |
| `backup.retentionMaxBytes` | 0 | 0 禁用；超出后删除最旧快照（墓碑） |
| `backup.zstdLevel` | 9 | 1..22 |
| `backup.zstdLong` | false | 差分启用长距离匹配 |
| `backup.keyframeInterval` | -1 | -1 不建关键帧；N≥1 每 N 个版本存一个 FULL |
| `backup.verifyAfterWrite` | true | 写入后回读哈希校验 |
| `restore.autoCheckpointBeforeRestore` | true | 还原前若有缓冲变化则先建 `pre-restore` 快照 |
| `restore.forceDirty` | true | 还原后立即强制保存落盘 |
| `restore.restoreMarker` | true | 写 `restore.marker`（置 false 时所有还原被拒绝） |
| `restore.restartMode` | AUTO | `AUTO` / `IN_PROCESS` / `EXTERNAL`（仅独立服生效） |
| `ui.showTombstones` | false | 客户端：时间树是否显示已删除快照 |
| `debug.verboseLogging` | false | 记录每次捕获决策 |
| `debug.dumpKeyCoverage` | false | 停服时记录解析器 key 覆盖 |
| `debug.logEveryCow` | false | 每次 COW 都 WARN（默认每个目标仅首次） |

### 3.2 权限、按键与协议

| ID | 优先级 | 步骤 | 预期结果 |
| --- | --- | --- | --- |
| PERM-01 | P0 | 专用服务端：OP 等级 2+ 玩家执行 `/backup list`、`/backup status`、`/backup create test`；控制台执行同样命令 | 命令全部可用；玩家创建的快照 `by=uuid\|name`（`createdBy`），控制台创建无 `by`；控制台拥有全部权限 |
| PERM-02 | P0 | 非 OP（权限等级 <2）玩家输入 `/backup ...` 任意子命令 | 命令不可用/权限不足（Brigadier 拒绝，`/backup` 根节点 requires 权限 2）；不能创建/查询/还原 |
| PERM-03 | P0 | 非 OP 玩家按 F9 打开时间树（有 UILib 的节点） | 界面正常打开并**只读**：可查看快照树/状态/列表；`新建`、`恢复`、`改名`、`校验`、`删除` 均为禁用态（灰）；`刷新`/`完成`可用；无报错 |
| PERM-04 | P0 | 非 OP 玩家绑定「创建备份」键并按下（无界面时） | 仅客户端本地聊天提示 `Minimal Backup: permission level 2 required`；不发送请求、不创建快照 |
| PERM-05 | P1 | 测试服务端拒绝越权数据包（可用测试客户端/调试工具直接发送 CREATE/DELETE/RESTORE 等请求，非 OP 身份） | 服务端日志 `minimalbackup: denied <ACTION> for <player> (<uuid>)`；连接被断开并显示 `Minimal Backup: permission level 2 required`；世界/快照无变化；LIST/STATUS 只读请求对非 OP 允许 |
| PERM-06 | P1 | OP 在线时 `/op`/`/deop` 改变权限后重新打开或刷新时间树 | 时间树按钮启用状态随同步的权限等级变化（OP 后新建/恢复/改名/校验/删除可用；DEOP 后变灰）；服务端始终二次校验 |
| PERM-07 | P1 | 非 OP 玩家在服务端尝试使用绑定键（客户端若被篡改绕过本地权限判断发送 CREATE） | 服务端 `isAllowed` 拒绝并断开；不创建快照（服务端为准） |

## 4. 快照捕获、存储与稀疏性（SNAP）

| ID | 优先级 | 步骤 | 预期结果 |
| --- | --- | --- | --- |
| SNAP-01 | P0 | 新建隔离世界/服务端，确认无旧 `mbackups/<world>`；启动后放置方块、设置计分板、移动玩家；执行 `/backup create S1` | 快照库位于 `<gameDir>/mbackups/<world>/minimalbackup_snapshots/`（**世界目录外**）；存在 `index.properties`、`vault.owner`（内容 `worldDir=<规范化绝对路径>`）、各目标 `.zpack`；首次快照后若世界有 `icon.png` 则库根出现原样复制的 `icon.png`；`index.properties` 含 `slot.S1` 元数据、`head=S1`、`codec=zstd/1`、`canon=nbt1` 等 |
| SNAP-02 | P0 | 检查快照内容与磁盘占用：只探索少量区块的小世界，不访问的区域/未改动的实体/POI 不产生块；对比整个世界目录大小 | 稀疏存储：只对实际纳入缓冲的目标建立/追加块（例如仅经过的区块、`level.dat`、玩家数据、发生变化的 `data/*.dat` 等）；未接触区块无块；快照 `logical` 为原始字节、`physical` 为压缩块字节，物理大小显著小于完整世界复制（记录数值） |
| SNAP-03 | P0 | 捕获读基线（`captureOnRead=true` 默认）：进入新区域生成区块但不修改其中方块；执行 `/backup create R1`；再保持不动立即执行第二次 `/backup create R2` | 第一次成功（访问区块的读取基线已进缓冲，`entries>0`）；紧接着无实际变化再次建点：若强制保存未产生写入则失败 `Create failed: no changes captured since the last snapshot`；若产生了 no-op 写入则可能新建快照但 `entries=0`/物理字节不增加（日志 `skipped N no-op block(s)`），不得新增有效数据块；两种结果下 `verify R1` 均通过，记录实际行为 |
| SNAP-04 | P1 | 捕获写基线（`captureOnRead=false` 重启，`debug.logEveryCow=true` 可观察）：进入世界并修改某区块/玩家物品/level.dat；`/backup create W1` | 首次写入触发 COW 读取旧值（日志 `copy-on-write captured the old value of ...` 或 `COW failed` 不出现）；快照包含「旧基线 + 最新值」；`verify W1` 通过；读取基线被禁用时仅读取不写入不会产生可快照变化 |
| SNAP-05 | P0 | 写入捕获与增量：建点 S1 后修改同一区块内方块、玩家背包/位置/经验、世界时间/天气、计分板（SavedData）、箱子内容；`/backup create S2`；检查 `S2` 父节点与物理大小 | 仅改动目标产生新块：后续块是相对前一版本的 Zstd 字典差分（物理字节通常远小于逻辑字节）；`S2` parent=S1、gen 递增、head=S2；未改动目标不产生新块（无 no-op 写入）；`entries` 反映本次变化条目数 |
| SNAP-06 | P0 | 手动创建时的保存顺序：玩家刚移动/改了背包/放下方块，**不等自动保存**立即 `/backup create`，随后检查快照包含最新状态 | `create` 先调用 `server.saveEverything(true,true,true)` 刷盘再建点，因此快照包含命令执行时的最新玩家数据/世界状态（可还原验证）；不会只保存到旧自动保存点 |
| SNAP-07 | P0 | 覆盖多维度：主世界、下界、末地各放标记方块并制造另一个状态；`/backup create`；全部改掉再建第二个快照；分别还原核对 | 三个维度的区块、实体/POI、玩家数据均纳入捕获；两个快照按各自状态还原，维度间互不串扰；自定义维度（需模组/测试数据）同样使用各自 region 路径被捕获 |
| SNAP-08 | P1 | 分别以 `backup.copyJson=false/true` 核对范围：修改 `datapacks/`、`serverconfig/`、`generated/`、世界内非 JSON 普通文件和根目录 `custom.json`；建点并还原 | 关闭时额外文件都不归档；打开时默认排除三类目录，默认 JSON 后缀会捕获 `custom.json`，其他后缀仍不捕获。当前清单规则与还原规则交集之外的文件保持原样；不得损坏 NBT 目标 |
| SNAP-09 | P1 | 玩家数据：在线玩家与离线玩家（OP 在白名单/曾进入过的玩家）背包/位置/末影箱/经验在快照间变化并还原（配合 `save-all flush`） | 玩家数据 `playerdata/<uuid>.dat` 被捕获与还原：在线/离线玩家状态一致恢复；还原后重新登录角色位置/背包/经验符合目标快照（若存在在线玩家，还原前正常处理连接与重新登录） |
| SNAP-10 | P1 | 快照无变化边界：缓冲为空时执行 `/backup create`；再设 `backup.copyJson=true`，仅修改一个受管额外文件建点；最后保持文件集/内容不变再次建点 | NBT 与额外文件都无变化时拒绝空快照（考虑 `saveEverything` 自身写入并记录）；仅 FULL 清单变化时允许建点，NBT entries 可为 0；相同 FULL 清单不会重复建点；无崩溃 |
| SNAP-11 | P1 | 重复相同写入（no-op writes）：建点 S1，打开箱子又关掉/保存不变内容或仅触发一次保存，建点 S2；对比 S1/S2 的 `entries`/`physical` 与块文件大小 | 缓冲为空且无 JSON 变化时失败 `no changes captured`；若出现 no-op 条目，checkpoint 跳过追加块（日志 `skipped N no-op block(s)`，debug 级别），不产生空块/不改变可见值；S2 的 `physical` 与 `.zpack` 文件大小不因 no-op 增长（记录实际 `entries`，可能为 0） |
| SNAP-12 | P2 | 捕获异常容错：COW 读旧值失败（可通过只读/损坏的目标文件或夹具模拟） | 日志 `COW failed for ...`；该目标计入 `damaged`，快照元数据 `damaged=true`；之后还原该快照应被拒绝（`snapshot is damaged`）；其他目标仍可正常捕获/建点；不崩溃 |
| SNAP-13 | P2 | 数据库路径：删除世界存档目录（保留 `mbackups`） | 快照库仍保留在 `mbackups/<world>`（删除世界不删备份）；重新创建同名世界时注意 `vault.owner` 的归属校验（见第 11 节）：原库指向已删除旧路径时会被拒绝自动复用，需要按第 11 节处理 |

## 5. 触发方式、全量基线、JSON 归档与保留策略（TRIG/BASE/JSON/RET）

### 5.1 手动 / 定时 / 卸载 / 变更集溢出（TRIG）

| ID | 优先级 | 步骤 | 预期结果 |
| --- | --- | --- | --- |
| TRIG-01 | P0 | `/backup create`（无名称）建点；`/backup create My Backup 01`（带空格名称）建点 | 无名称：`name=` 不显示（空显示名，UI 用 `第 N 代` 作为标题）；带空格的名称完整保留（greedy string）；回执 `Created Sx entries=.. logical=.. physical=..`；`list` 显示对应 `name=...` |
| TRIG-02 | P1 | `backup.triggerOnManual=false` + `/backup reload`：分别执行 `/backup create`、时间树「新建」、绑定键快速创建 | 命令/UI/快速键均失败并提示 `Manual snapshots are disabled (backup.triggerOnManual=false)`（UI 显示 `操作没有完成`/失败行或聊天失败信息）；不产生快照；自动触发（若开启）仍按各自开关工作 |
| TRIG-03 | P1 | `backup.enabled=false` + `/backup reload`（先让缓冲为空，如刚建点后）：制造世界变化，执行手动 create、等待 interval（若触发开）、停服（若 unload 开） | 自动写捕获关闭：日志 `enabled=false`；interval/unload 不产生快照；手动 `create` 因缓冲为空失败 `Create failed: no changes captured since the last snapshot`（手动建点本身只受 `triggerOnManual` 控制，不因 `enabled=false` 单独提示 manual-disabled）；重启后行为一致 |
| TRIG-04 | P0 | `backup.triggerOnUnload=true`（默认）：制造变化（未手动建点）后正常 `/stop` 或退出单人世界；重新启动/进入后检查快照 | 停服时若缓冲非空创建快照，`source=unload`、displayName 为空；快照包含停服保存后的状态；若缓冲为空则不停服建点；关闭 `triggerOnUnload=false` 后同样步骤不产生 unload 快照（log 无 unload 建点） |
| TRIG-05 | P0 | `backup.triggerOnInterval=true`、`intervalMinutes=1` 后 `/backup reload`：保持有缓冲变化，等待 ≥60 秒；再测试缓冲空时等待 60 秒 | 到时间且缓冲非空时创建 `source=interval` 快照（名称空）；无变化时跳过（不建空快照）；手动/其它类型快照后计时重置（以上次任意快照时间为起点），不会紧接着重复触发 interval；默认 `triggerOnInterval=false` 时永不自动定时建点 |
| TRIG-06 | P1 | 变更集缓冲溢出：`maxChangeSetBytes=1048576`（或 `maxChangeSetKeys=100`）后 reload，快速制造超过限制的目标变化（大量方块/区块/文件写入） | 超过限制时自动建点（`source=auto`、displayName `change-set limit`）；建点后缓冲清空，继续游戏并再次超限可再建点；日志记录自动建点失败时不会丢已捕获缓冲直到下次尝试；不崩溃 |
| TRIG-07 | P1 | 多触发交错：先手动建点，再在 unload 前有变化并停服；重启后 `list` 检查 parent 链与 source | 快照按创建顺序串联父节点（新快照 parent=上一 head）；source 正确（manual/interval/unload/auto/pre-restore）；任意单次操作只建一个对应快照，不重复建点 |

### 5.2 全量基线（BASE）

| ID | 优先级 | 步骤 | 预期结果 |
| --- | --- | --- | --- |
| BASE-01 | P0 | 准备已有较远探索/建筑的世界（已生成大量区块与 `data`、`playerdata`）；`backup.fullBaseline=true`，确保 vault 为空/无 `full-baseline.done`；启动服务端等待完成 | 启动日志 `starting optional full baseline; the server may stall while region reads run` 与 `full baseline: regions=... chunksRead=...`；库内出现 `full-baseline.done`；`/backup create FB1` 生成的快照包含所有已有区块/数据（即使玩家未靠近的远区块也可被还原出来）；服务端启动期间可卡顿（预期） |
| BASE-02 | P1 | 完成 BASE-01 后重启同一世界 | 不再重复全量扫描（timeline 非空且/或 marker 存在）；启动明显更快；无第二次 full baseline 日志 |
| BASE-03 | P1 | 基线失败/无内容保护：在基线扫描失败（可模拟：无读权限/损坏 region 或使用自动化测试）或世界尚未落盘（chunksPresent=0 且 filesCaptured=0）时启动 | 失败时不写 `full-baseline.done`（日志 `full baseline incomplete, skipping completion marker` 或 `captured nothing ...`）；下次启动会重试；已扫描到的合法基线仍保留在缓冲中（随后可建点）；失败不会标记完成 |
| BASE-04 | P1 | `backup.fullBaseline=true` 但库中已有快照（timeline.size()>0）：启动 | 不自动运行全量基线（仅空库首次）；已有快照库启动不触发大扫描 |
| BASE-05 | P0 | 手动基线命令：`/backup baseline` 预览 → `/backup baseline confirm`；在有既有块的目标上再次 confirm | 预览只提示全量扫描可能卡顿、不做修改；confirm 返回 `Full baseline: regions=.. chunksRead=.. chunksPresent=.. filesRead=.. filesCaptured=.. failures=..`；仅对「尚无任何块」的目标写入基线（不覆盖已有链）；失败数 >0 返回失败状态与报告；重复运行 filesCaptured 只统计新增/0；`/backup baseline confirm` 不依赖 `fullBaseline` 配置开关 |
| BASE-06 | P1 | 基线覆盖范围：检查实体/POI region、`level.dat`、`playerdata`、`data`（各维度存档数据）与自定义维度 | 区块（各 ServerLevel 的 region 目录下 `*.mca`）通过 ChunkMap 读取导入，`level.dat`、玩家数据目录 `.dat`、各维度/全局 SavedData 目录 `.dat` 通过文件导入被捕获；实体/POI region 不由全量导入器主动扫描（按正常读取/写入钩子捕获，预期基线不包含未接触的 entities/poi）；多命名空间 SavedData 保留 |

### 5.3 JSON 归档与小图标（JSON）

| ID | 优先级 | 步骤 | 预期结果 |
| --- | --- | --- | --- |
| JSON-01 | P0 | 默认 `backup.copyJson=false`：修改玩家进度/统计（`advancements/*.json`、`stats/*.json`），在确有 NBT 改动时建点并还原该 `OFF` 快照 | 新槽位的额外文件覆盖为 `OFF`；不会扫描/归档玩家 JSON，恢复该槽位也不改额外文件。另用已开启时创建的旧 `FULL` 快照确认关闭开关不会把历史文件版本改写成 `OFF` |
| JSON-02 | P0 | `backup.copyJson=true`：设定 JSON 后缀与默认排除，确保统计/进度落盘，建 S1；再改变文件并建 S2；预览后确认还原 S1 | 库中 `extra/manifests/S*.manifest` 清单记录完整范围，`extra/objects/<hash>.zst` 保存内容寻址对象；S2 复用未变化对象。还原在读取 `level.dat` 时物化文件，早于玩家/进度数据读取；预览数字与实际写回一致，重启后进度/统计回到 S1，verify 通过 |
| JSON-03 | P1 | 文件新增/删除：S1 捕获文件 A；在 S2 删除 A 并新增 B；分别预览并确认还原 S1、S2 | 每个启用槽位保存完整清单；S1 恢复 A 并按确认预览删除 B，S2 删除 A 并恢复 B。删除由 FULL 清单缺项表达，不写旧式 `.absent`；未在目标覆盖范围且无法证明的文件不据此删除 |
| JSON-04 | P1 | 范围边界：放置根目录 `foo.json`、`stats/sub/a.json`、`data/mod/nested/a.JSON`、SNBT、`datapacks/...`、`serverconfig/...`、`generated/...`，再建启用快照 | 默认 JSON 后缀递归捕获根目录与任意深度的匹配文件（扩展名大小写不敏感）；SNBT 默认不捕获；默认排除三类目录；自定义后缀/排除按快照清单冻结。还原只写入目标清单与当前规则的交集 |
| JSON-05 | P1 | `copyJson=true` 且仅额外文件变化（NBT 无缓冲变化）时 `/backup create`；执行 verify、删除快照与 GC | 仅文件清单有变化也能建点；verify 校验 manifest 与每个压缩对象的长度/哈希；GC 后存活快照仍可恢复，未引用对象清理并记录 `extraObjectsRemoved`。同时测试连续相同文件集时不产生无意义新快照 |
| JSON-06 | P1 | 首快照世界图标：世界目录有 `icon.png`（单人存档常见），清空 vault 后建第一个快照；之后修改/删除世界 icon 再建快照/还原 | 第一个快照成功后 `icon.png` 被原样复制到 snapshotRoot 根；已存在时不覆盖；不压缩、不进入回滚/verify 目标（修改/删除 icon 不产生 JSON 目标、不影响还原） |
| JSON-07 | P1 | `copyJson=true` 建 S1（FULL），关闭后建 S2（OFF），再分别还原 S1 与 S2 | S1 按 FULL 清单恢复受管文件；S2 的 OFF 覆盖不改动额外文件。旧式 JSONStore 历史槽位仍通过祖先链只读解析；verify/GC 分别核对新对象和旧格式兼容行为；关闭捕获不会删除历史对象 |

### 5.4 保留、删除与压缩（RET/GC）

| ID | 优先级 | 步骤 | 预期结果 |
| --- | --- | --- | --- |
| RET-01 | P0 | `backup.retentionKeep=2` + reload；在持续变化下建 4 个快照 S1..S4；`/backup list` 查看 | 超出保留数的**最旧**存活快照被标记 `tombstone=true`（按算法跳过 head/armed/restoreTarget 后从最旧开始），最新 head 永不被保留策略删除；保留数满足 ≥2（含 head）；列表仍列出墓碑条目（`tombstone=true`），时间树默认隐藏 |
| RET-02 | P0 | `backup.retentionMaxBytes` 设为较小正数（如能容纳约 1~2 个快照的字节数）+ `retentionKeep=1`：连续建点直到总物理字节超过阈值 | 从最旧存活快照开始逐个墓碑化直到总物理字节 ≤阈值或只剩 head；head/当前还原目标/武装槽不被删除；不因阈值极小导致异常/删掉 head |
| RET-03 | P1 | 被墓碑化的快照：`/backup verify <old-tombstone>`、`/backup restore <old-tombstone>`、`/backup delete <old-tombstone>`、`/backup rename <old-tombstone>`；检查后续快照 | verify/restore 拒绝（`snapshot is deleted`）；后续存活快照仍可 verify/restore（墓碑保留代次号与父链，不破坏后续快照）；`delete` 幂等（已是墓碑可再次标记）或按实际返回成功；rename 对墓碑可改显示名（记录实际） |
| RET-04 | P0 | `/backup delete S_mid` 删除中间快照（非 head）：`list`、`verify` 旧/新快照、还原 S_before 与 S_after | 返回 `Deleted S_mid (tombstone kept so later snapshots stay valid)`；`list` 显示 `tombstone=true`；后续快照 verify 通过且可还原；旧快照仍可还原；被删快照不可还原；GC 前物理占用可能未下降 |
| RET-05 | P1 | `/backup gc` 预览与确认：先删除多个中间/旧快照，记录 `vaultBytes`/目录大小；执行 `/backup gc`（预览）→ `/backup gc confirm` → 再确认一次 | 预览回执 `Vault holds X files, Y bytes; run gc confirm to compact` 且不修改文件；confirm 回执 `GC files=.. compacted=.. deleted=.. blocksKept=.. blocksDropped=..`；不可达块被删除/文件压实，磁盘/vaultBytes 下降；所有存活快照仍 `verify` 通过且可还原；再次 gc dropped=0（幂等）；GC 无需创建快照 |
| RET-06 | P1 | 还原武装期间（刚确认还原前/不可用窗口可用自动化；或外部模式重启前 marker 存在时）尝试 `/backup gc confirm` 或 `/backup delete <armed slot>` | `gc` 拒绝：`cannot compact while a restore is armed: <slot>`；`delete armed` 拒绝：`cannot delete the armed snapshot: <slot>`；不修改库；`/backup disarm` 后可执行 |
| RET-07 | P2 | 压测保留/GC：建 20+ 快照（保留数 5、多种来源），执行 GC 后逐个存活快照 verify 并随机还原抽样 | 无损坏父链/块丢失；索引 cache 偏移在压实后仍正确（旧 cache 丢失可由顺序扫描恢复）；日志无异常；所有存活快照可读 |
| RET-08 | P1 | 日志/回执与 `status` 核对：建点在保留策略触发后返回信息、`status` 的 `snapshots` 是否包含墓碑 | 建点回执的 entries/logical/physical 与快照一致；`status` `snapshots=` 计数包含所有节点（含墓碑，按 `timeline.size()`）；头部 `head` 指向最新 head；记录实际口径 |

## 6. 命令全集与状态（CMD）

| ID | 优先级 | 步骤 | 预期结果 |
| --- | --- | --- | --- |
| CMD-01 | P0 | `/backup list`（含多种来源快照、删除后墓碑） | 首行 `N snapshot(s)`；之后每行含 `id gen= parent= entries= logical= physical= damaged= tombstone=`，有名称附 `name=...`、有创建者附 `by=...`；按代次升序；控制台可读 |
| CMD-02 | P0 | `/backup status`：分别在刚启动无缓冲、游戏中有缓冲、建点后、还原完成同会话、冷启动后执行 | 返回 `world=<leaf> [vault=<scopedKey>] snapshots=N head=<slot> buffered=<keys> bufferedBytes=<bytes> vaultBytes=<bytes> last=<slot>/<source>@<ts> armed=no\|<slot> coverHits=.. coverAbsent=.. pass=.. [externalSave=yes] [lastError=...]`；字段随操作变化正确；还原完成同会话可能仍显示 `armed=<slot>`（见 DED-04），冷启动全新 JVM 应为 `armed=no`；自定义 universe 时显示 `vault=<leaf>__<hash8>` |
| CMD-03 | P0 | `/backup verify <slot>`：有效新/旧格式快照、未知槽、墓碑槽、损坏 NBT 块或额外文件对象（先复制库再篡改，保留原库） | 有效：`Verified <slot>: targets=.. present=.. absent=.. passThrough=.. failures=0`，返回成功并计入额外文件；未知/墓碑返回可读失败；损坏块、manifest 或对象报告失败且非零状态；验证不修改世界/库 |
| CMD-04 | P0 | `/backup rename <slot> <带空格或中文的新名称>`；重启后 `list`/时间树查看 | 返回 `Renamed <slot> to <name>`；slot/gen/parent 不变，仅 `displayName` 变化；新名称持久化在 `index.properties`；重启后仍显示；空/超长名称记录实际限制 |
| CMD-05 | P1 | `/backup reload`：正常配置、损坏配置/IO 异常模拟 | 正常：`Reloaded server config: enabled=.. captureOnRead=.. restartMode=..`；异常：`Reload failed: <message>` 返回失败不崩溃；reload 不重启服务器、不丢失已武装 marker/快照库 |
| CMD-06 | P1 | `/backup ui`：单人世界（有/无 UILib）、专用服务端控制台、专用服务端 OP 玩家 | 单人 + UILib/整合服同 JVM：打开时间树（无 UILib 则显示安装提示）；专用服务端控制台或远程玩家：返回 `The snapshot UI is client-side; press the UI key (F9 by default) in game`（命令返回 0/失败样式，不崩溃）；不改变备份状态 |
| CMD-07 | P1 | `/backup disarm`：无武装、有武装（可在恢复后会话或外部重启前尝试，或用自动化） | 无武装：`Disarmed no slot; coverHits=..`；有武装：清除 `restore.marker`/`restore.rejoin`，`status` `armed=no`，恢复写捕获/允许 GC/删除被武装槽；日志 `restore disarmed; coverHits=...` |
| CMD-08 | P1 | 错误参数/缺参/未知子命令/未知 slot 对所有命令 | Brigadier 语法提示或服务端可读失败消息；不崩溃、不修改库/世界；slot 大小写敏感按名称精确匹配 |
| CMD-09 | P1 | `/backup delete`、`rename` 对已武装槽（可用自动化或在还原 armed 窗口内由上一条方式构造） | 删除被拒（`cannot delete the armed snapshot`）；rename 是否允许记录实际（当前源码仅校验存在）；不破坏恢复事务 |

## 7. 还原预览、确认与策略选择（REST-PLAN）

命令入口：`/backup restore <slot>` 预览，`/backup restore <slot> confirm` 确认。确认记录按「服务器实例 + 操作者（玩家 UUID 或控制台名）」隔离，有效期 5 分钟；策略变化（模式/降级原因变化）会使确认失效。

| ID | 优先级 | 步骤 | 预期结果 |
| --- | --- | --- | --- |
| RP-01 | P0 | 独立服默认 `AUTO` 且环境正常：OP 执行 `/backup restore S1`（不 confirm） | 仅返回预览提示，不写 marker、不建 pre-restore、不踢人、旧服继续可玩可写；提示包含 `Run /backup restore S1 confirm to roll back; mode=IN_PROCESS (same-JVM restart, no manual start required).` |
| RP-02 | P0 | 接 RP-01 在 5 分钟内同一玩家（或同一控制台）执行 `/backup restore S1 confirm` | 开始还原：旧服写入 marker 后停服/重启（`8`）；不是等到 5 分钟过期；确认记录用后即消耗（再次确认需重新预览） |
| RP-03 | P1 | EXTERNAL/降级 EXTERNAL 的确认严格性：A 玩家预览 `S1`，B 玩家或控制台在 5 分钟内 confirm；或超过 5 分钟后同一人 confirm；或预览 S1 后 confirm S2 | 返回失败 `External restart needs a fresh confirmation. ...` 或 `confirm-required`（跨账号/过期/槽不匹配），要求重新预览；不写 marker、不改变状态；同一操作者 5 分钟内 confirm 同一槽成功 |
| RP-04 | P1 | 非 EXTERNAL（IN_PROCESS/LOCAL_RELOAD）直接 `/backup restore S1 confirm`（未预览）；以及跨操作者直接 confirm | 按当前实现允许直接确认执行（无 pending 且 requiresManualStart=false 不拦截）；记录实际行为并建议测试按「先预览再确认」执行；若策略为 IN_PROCESS/AUTO 自动通过不受 5 分钟限制 |
| RP-05 | P0 | 策略变化重确认：先 `/backup restore S1` 预览（当前 AUTO/IN_PROCESS 或 EXTERNAL），随后修改配置并 `/backup reload` 改变有效模式/降级原因（例如改成 EXTERNAL，或删除 `server.properties` 使 AUTO 降级），再执行 `/backup restore S1 confirm` | 若新 plan token 与确认时不一致：返回失败 `Restart strategy changed since confirmation. <新提示>`（错误码 `plan-changed` 或 `confirm-required`），不写 marker、不重启；重新预览并 confirm 新计划后成功；旧服保持可写 |
| RP-06 | P0 | 预检失败安全：`restore.restoreMarker=false` + reload，执行预览/确认；`restore.restartMode=IN_PROCESS` + 删除 `server.properties`（或使预检失败的条件）后执行预览/确认 | marker disabled：预览/确认均立即失败 `Restore requires restore.restoreMarker=true: the world is reloaded`；IN_PROCESS 预检失败：预览/确认失败 `Cannot restore with restore.restartMode=IN_PROCESS: <reason>`（如 `server.properties not found: ...`），不写 marker、不建 pre-restore、不停止旧服、旧服仍正常捕获/可写；恢复 `server.properties` 后重试成功 |
| RP-07 | P0 | AUTO 降级：删除 `server.properties` 后（模拟同 JVM 预检失败），`/backup restore S1` | 返回预览 `... mode=EXTERNAL (normal shutdown; external supervisor or manual start required; auto-restart depends on your supervisor/script configuration). Fallback reason: server.properties not found: ...`；未停服/未写 marker；仅预览；恢复文件后预览恢复 IN_PROCESS |
| RP-08 | P0 | 非法目标：未知 slot / 墓碑 slot / 损坏或 verify 失败的 slot / `damaged=true` 的快照；`/backup restore ... confirm` 与预览 | 预览阶段即拒绝（`Restore failed: unknown snapshot` / `snapshot is deleted` / `snapshot is damaged` / `snapshot failed verification: N broken target(s); first: ...`）；不创建 pre-restore 快照（校验在 checkpoint 之前）、不写 marker、不踢人/不停服；旧服可写 |
| RP-09 | P0 | 并发/已武装保护：存在已武装且未完成还原（`isRestoreActive()==true`）或另一还原处于 swapping 时再次 `/backup restore S1`/`confirm`；命令与 GUI 同时触发 | 返回失败 `A restore is already armed and waiting for restart` 或 `A restore is already in progress`；不产生双重启、不重复写 marker；互斥锁与 `RestoreSwap.swapping` 保护（并发细节可结合自动化） |
| RP-10 | P0 | `restore.autoCheckpointBeforeRestore=true`（默认）：制造未建点的缓冲变化，再完成还原确认；检查库快照列表；改为 `false` 重复 | true：还原前自动创建 `source=pre-restore`、名称 `before restore <slot>` 的快照，保存当前状态可回滚；false：不创建 pre-restore 快照，直接按目标还原；缓冲为空时即使 true 也不建（无变化可建） |
| RP-11 | P1 | 目标验证耗时/提示：对有效快照执行预览（触发 verify）后检查旧服状态 | 预览只做只读验证，不阻止玩家继续操作/不写盘；大库 verify 可能短暂卡主线程（记录耗时）；confirm 时还会再次校验与建点 |
| RP-12 | P1 | 操作者身份与范围：玩家预览后重登（UUID 相同）+ confirm；单人/控制台身份；`actorKey` 为玩家 UUID 字符串或命令源名称 | 同一 UUID 重登后仍可 confirm（若未过期/策略未变）；控制台 actor 为控制台源名称（如 `Server`），与玩家互不共享确认；不同服务器实例（重启后）确认不跨实例复用 |

## 8. 独立服同进程还原与客户端重连（REST-DED）

> 默认 `restore.restartMode=AUTO` 且预检通过时生效（`IN_PROCESS` 相同但预检失败直接拒绝）。优先级：在 `26.3-fabric`、`26.3-neoforge` 做完整深度回归，其余 6 节点至少各完成一组全链路。

### 8.1 服务端同 JVM 重启核心流程

**标准回归脚本（来自 `tests/README.md`，建议作为每个节点首个 P0 用例；实际 slot 以列表为准）：**

```text
forceload add 0 0
setblock 0 90 0 diamond_block
scoreboard objectives add mbtest dummy
scoreboard players set probe mbtest 17
save-all flush
backup baseline confirm
backup create original
setblock 0 90 0 emerald_block
scoreboard players set probe mbtest 92
backup create modified
backup restore S1 confirm
# 等待服务器在同一 JVM 中重启完成，然后执行：
execute if block 0 90 0 minecraft:diamond_block
scoreboard players get probe mbtest
# 再改回 emerald/92，flush 后再次还原 original，核对两项，然后：
stop
```

| ID | 优先级 | 步骤 | 预期结果 |
| --- | --- | --- | --- |
| DED-01 | P0 | 执行上面的标准回归脚本（先记录原 JVM PID 与启动时刻）至第一次还原完成 | 进程 PID 不变、JVM 未退出；旧 `DedicatedServer` 线程停止并释放 `session.lock` 后，同 JVM 启动新实例并监听原地址/端口；日志出现 `restore restart: starting world=... on host:port (safeMode=..., demo=...)` 与 `backup runtime ready: ...`；新服启动后 `execute if block 0 90 0 minecraft:diamond_block` 成功、计分板 `probe=17`（还原到 original 状态） |
| DED-02 | P0 | 完成 DED-01 后把状态再改为 emerald/92，保存 flush，再次还原 original；核对后 `stop` 等待 JVM 完全退出；冷启动全新 JVM 同世界 | 第二次还原同样成功（无残留延迟关闭串扰）；`stop` 干净退出无残留线程/实例；冷启动后方块/计分板仍为 diamond/17（无「还原只在内存、脏标记丢失」问题）；`/backup status` 显示 `armed=no`（全新 JVM 无 marker）；`list` 中 head 为还原的 original 槽位 |
| DED-03 | P0 | 新快照分支：还原 S1 后在新世界做一次修改、建新快照 S_new | `parent=S1`（从还原点分支，而不是从被放弃的旧 head 延续）；`gen` 递增；S_new 可 verify/还原；旧快照链仍完整 |
| DED-04 | P0 | 还原后会话状态观察：在新实例执行 `/backup status`；随后执行 `/backup disarm` 再 `status` | 同会话内 `armed=<还原的 slot>`、`restoring=false`（仍然在服务该快照，直到 disarm 或下次进程重启）；`/backup disarm` 返回 `Disarmed <slot>; coverHits=N`，之后 `armed=no`，读捕获与 GC/删除武装槽限制解除；冷启动新 JVM 后自然 `armed=no` |
| DED-05 | P1 | 还原后取消/失败路径：在预览/确认前验证失败（见 RP-06/08），旧服继续运行并修改数据、建快照 | 旧服完全可写、捕获继续工作；随后建点成功，证明未误停服/未进入半写状态 |
| DED-06 | P1 | 同 JVM 重启失败清理：构造重启阶段失败（例如确认还原后阻止端口复用/在重启前制造无法打开世界条件；若可构造） | 日志明确记录失败阶段（`wait-old-server-stop` / `wait-world-lock` / `start-replacement-server` 等）；`restore.marker` 保留以便人工重启恢复；保活连接被关闭（客户端不会永久卡住）；`RestoreSwap.swapping` 复位；旧服已停，人工按日志启动后恢复完成；无第二个实例并使用未释放的 `session.lock` 启动 |

### 8.2 混合客户端、保活与自动重连

| ID | 优先级 | 步骤 | 预期结果 |
| --- | --- | --- | --- |
| DED-10 | P0 | 混合在线（NeoForge 节点优先，Fabric 同样）：3 名玩家同时在线——P1 装模组客户端、P2 纯原版客户端（或装加载器未装本模组）、P3 装模组客户端；由控制台/P1 确认还原 | P1/P3 具备 Signal+Ready 双通道：收到 Signal 进入等待界面（聊天 + 标题「正在恢复世界」/「服务器正在应用快照，稍后会自动回到游戏」）；P2 被单独以可读提示断开（`Minimal Backup: 正在恢复快照，服务器即将重启。`英文 fallback；**不出现裸 key**），P2 断线不影响 P1/P3/重启流程；新服就绪后 P1/P3 自动断开旧连接并重新登录；日志无 `NetworkRegistry.checkPacket`/未协商通道异常 |
| DED-11 | P0 | 交换加入顺序与触发者：P2（无模组）先加入、P1 后加入；由 P1 命令/GUI 触发；再由 P2 持有 OP 通过控制台触发（控制台/OP 命令） | 顺序不影响分流结果：支持者保活、非支持者收到可读断线提示；全部场景服务器正常停服并完成替换；无异常堆栈影响重启 |
| DED-12 | P0 | 全员不支持/无人在线：仅纯原版客户端在线触发还原；以及 0 人在线控制台触发还原 | 不启动多余的保活心跳/不向不支持者发送自定义包；所有不支持玩家被可读提示断开；服务器仍按计划停服并重启/还原；控制台还原（0 人）正常完成，无心跳线程泄漏（日志无 `restore hold` 或保活数为 0） |
| DED-13 | P0 | 支持协议客户端在等待/重连期间的 UI 行为：P1 触发还原，观察屏幕与聊天；用 ESC 打开暂停菜单 | 仅聊天与标题叠加层（`正在恢复世界`）；不弹出客户端自定义等待 Screen；玩家仍可按 ESC 打开原版暂停菜单/主动「断开连接」；不会被强制超时踢下线 |
| DED-14 | P0 | 主动退出不自动拉回：P1 在等待保活期间（或收到 Ready 后断线重连窗口内）按 ESC → 断开连接回到多人服务器列表（JoinMultiplayerScreen）或标题/Realms 列表；等待 >40 tick 与数个重试周期 | 客户端识别手动退出界面并 `disarm`：不会在 40 tick 后自动重连；停留在多人/标题界面；之后玩家可手动加入已恢复的服务器；服务器端还原不受影响 |
| DED-15 | P1 | 自动重连时序与重试：P1 收到 Ready 后观察：旧连接断开 → 自动连接新服；若新服启动较慢（用 EXTERNAL+延迟启动测试重试，见 MODE-05） | 正常 in-process：约 READY_DELAY=10 tick 后启动连接，期间显示重连标题，成功后回到世界，无「连接丢失」永久界面、无需手动点；重试间隔 40 tick、最多 90 次；`ConnectScreen` 存在时不重复叠加连接 |
| DED-16 | P1 | 混合 Fabric 节点（1.20.1/1.21.1/1.21.4/26.3）重复 DED-10 核心组合；1.20.1 Forge 节点测试带/不带模组客户端混合 | 双通道检查正确（1.20.1 Fabric 同时检查 Signal 与 Ready；Forge 用 `isRemotePresent`）；支持者自动重连，非支持者断开并提示可手动重进；无加载器专属异常 |
| DED-17 | P1 | 保活期间连接故障隔离（可结合自动化/断网模拟）：在 P1、P3 在线时让其中一个连接异常断开（如 P1 断网/关闭客户端），触发还原 | 正常连接 P3 仍能持续收到心跳并完成自动重连；故障连接被单独清理；不会因单连接异常终止心跳导致其他人掉线（结合 `test-hooks` 故障注入 + 实机断网） |
| DED-18 | P1 | 连续两轮还原间隔很短：还原 1 完成上线的瞬间（保活的 1500ms 延迟关闭窗口内）立刻发起还原 2 | 第一轮 Ready 后的延迟关闭只作用于第一轮 session；第二轮新保活/重连不受影响；P3 能完成第二轮自动重连；无连接被误关/跨轮串扰 |
| DED-19 | P1 | 还原完成后新实例的关服钩子：完成 2 次以上同 JVM 还原后，分别用 `/stop` 与进程信号（`SIGTERM`/Ctrl+C，若环境支持）停止服务器 | 停止的是当前最新实例；JVM 正常退出无挂起线程；若支持 SIGTERM，触发保存并退出，不指向已死亡旧实例；重启后冷启动数据正确 |
| DED-20 | P1 | 不支持客户端提示可读性：用无模组原版中文/英文客户端与 NeoForge 无本模组客户端观察断线界面 | 有翻译键的模组客户端显示本地化文本；无模组原版客户端显示英文 fallback `Minimal Backup: restoring a snapshot; please reconnect shortly.`（或对应可读译文）；绝不出现裸 `minimalbackup.restore.reconnect` key；客户端可正常手动重新加入新服 |
| DED-21 | P2 | 还原期间玩家未保存的客户端预测/在途数据包（移动/使用物品）通过保活丢弃监听被忽略 | 玩家不会看到「连接丢失」；新服登录后位置/背包以快照/服务端数据为准；无刷屏报错；结合自动化丢弃监听测试 |

## 9. 重启模式（AUTO/IN_PROCESS/EXTERNAL）与启动参数保真（MODE/ARGS）

### 9.1 三种模式语义

| ID | 优先级 | 步骤 | 预期结果 |
| --- | --- | --- | --- |
| MODE-01 | P0 | `restore.restartMode=IN_PROCESS` + reload：正常环境预览/确认；再用删除 `server.properties` 等服务端可恢复条件使预检失败，预览/确认 | 正常：预览提示 `mode=IN_PROCESS`，确认后同进程重启（`8`）；预检失败：直接拒绝并说明原因（`Cannot restore with restore.restartMode=IN_PROCESS: ...`），**不降级**，不写 marker、不停止旧服；恢复条件后成功 |
| MODE-02 | P0 | `restore.restartMode=EXTERNAL` + reload：OP 预览 `/backup restore S1` | 预览明确说明 `mode=EXTERNAL (normal shutdown; external supervisor or manual start required; auto-restart depends on your supervisor/script configuration)`；不自动启动同 JVM 替换；不依赖同进程重启预检（按代码 resolvePlan 在 EXTERNAL 直接返回，不调用 preflight） |
| MODE-03 | P0 | 接 MODE-02：同一账号 5 分钟内 `/backup restore S1 confirm`（无外部守护或关闭自动拉起）：观察服务端、客户端、进程 | 服务端向支持协议客户端发送 Signal 后断开所有玩家（支持者也收到可读断开，不走保活），旧进程**正常退出**（不派生新 JVM）；日志 `restore: armed S1 with mode=EXTERNAL; stopping normally...`；库内保留 `restore.marker`/`restore.rejoin`；有外部守护时确认：根据守护配置（如仅 `on-failure` 不会拉起正常退出）不会自动重启，需人工或配置为 always 的守护启动 |
| MODE-04 | P0 | 接 MODE-03：人工（或改为总是重启的脚本/守护）冷启动服务端，保持同一 `gameDir/world`；观察启动与客户端 | 新 JVM 启动时 `resumeMarker` 识别 `restore.marker` 并重新武装该槽（日志 `restore marker found; re-armed S1 before world load`）；加载时以快照稀疏覆盖供读；新服就绪后 `completeRestore` 强制保存、清除 marker/rejoin，日志 `restore materialized: serving S1 ...`；方块/计分板等为 S1 状态；冷启动后 `/backup status` `armed=no`；客户端可手动重进（若仍在重试窗口，支持协议客户端自动重连，见 MODE-05） |
| MODE-05 | P0 | EXTERNAL 下的客户端重连窗口：装模组客户端在 MODE-03 触发后等待服务器正常关闭，保持客户端不操作，在约 40 tick 后观察自动重试（ConnectScreen 每 40 tick 重试）；在 90 次上限内（约 3 分钟）手动启动服务器；再测试超过上限后才启动 | 客户端收到 Signal 后先进入等待（等待期间被断开后转入 armed 重试，显示重连标题「还在等待服务器，正在重试…」）；服务器在窗口内恢复时自动登录回到世界，无需手动点；超过重试上限后客户端放弃（日志 `giving up after ... attempts`），不再自动拉回，手动加入仍正常；原版/无模组客户端仅提示手动重进 |
| MODE-06 | P0 | `restore.restartMode=AUTO`（默认）：正常环境预览/确认；再制造预检失败（删除 `server.properties` 可恢复）后预览/确认 | 正常环境等同 IN_PROCESS；预检失败时预览自动降级为 EXTERNAL 并显示 `Fallback reason: <原因>`；必须使用降级后的预览在 5 分钟内确认（原确认因 token 变化失效，见 RP-05）；确认后以 EXTERNAL 方式正常停服（不调度同 JVM 重启、不保活），人工/外部启动后完成还原；恢复 `server.properties` 并 reload 后回到 IN_PROCESS |
| MODE-07 | P1 | 配置热切换：还原预览后改 `restore.restartMode` 并 `/backup reload`，再确认；EXTERNAL 确认前改回 AUTO/IN_PROCESS | 策略改变使确认失效（RP-05）；新预览按新配置生效；没有跨模式半执行 |
| MODE-08 | P1 | 单机/局域网忽略 `restore.restartMode`：设置为 `EXTERNAL` 或 `IN_PROCESS` 后分别在单机/局域网执行还原 | 单机/局域网仍走本地重载路径（预览不显示 EXTERNAL 提示；本地重开世界）；不因 `restartMode` 写正常停服/外部重启；见第 10 节 SP/LAN 用例 |

### 9.2 启动参数与路径保真（P1）

| ID | 优先级 | 步骤 | 预期结果 |
| --- | --- | --- | --- |
| ARGS-01 | P0 | `--port` 覆盖：服务端以 `--port 25570` 启动（`server.properties` 写别的端口如 25565），同 JVM 还原；验证监听端口与客户端重连；检查 `server.properties` | 新实例继续监听原实际端口 `25570`（不回到 `server.properties` 的 25565），客户端自动重连原地址成功；`server.properties` 内容未被本模组回写/修改；重启日志打印真实监听 host/port |
| ARGS-02 | P0 | 动态端口：`server.properties` 设 `server-port=0`（或 `--port 0`）启动，记录实际分配端口；执行同 JVM 还原 | 旧实例实际绑定端口被上下文捕获并复用到新实例（有效端口来自 Netty 实际绑定而非 0）；已保活客户端可重连原端口；若端口已被占用则清晰报启动失败日志并关闭保活（未占用场景应成功）；日志打印真实端口 |
| ARGS-03 | P0 | 自定义 `--universe` 与 `--world`：准备 `universeA/world` 与 `universeB/world`（同名对照世界），各自启动并建快照/修改；对 `universeB` 触发同 JVM 还原；检查 `mbackups` 目录与另一世界 | 非默认 universe 使用路径派生的库键：`<gameDir>/mbackups/world__<hash8>`（`/backup status` 显示 `vault=world__<hash8>`）；B 的库/快照/marker 与 A 完全隔离；B 还原加载的是 `universeB/world`（不创建/不读取 `saves/world` 或默认目录同名世界）；A 的文件零改动；B 重启后重复还原仍定位同一 scoped 库 |
| ARGS-04 | P0 | 带空格路径：把 `gameDir`、`--universe` 路径、世界名包含空格/Unicode 后执行启动、建点、同 JVM 还原、冷启动 | 路径解析/引号/日志/vault 目录（`mbackups/<world>/...`）与 `vault.owner` 均正常；世界路径强校验通过（`universe/levelId == actualWorldDir` 规范化比较）；还原与冷启动数据正确 |
| ARGS-05 | P1 | 持续标志保真：分别以 `--safeMode`、`--demo`、`--serverId <id>` 启动，执行同 JVM 还原；检查重启日志与可观察行为 | 重启日志 `starting world=... (safeMode=..., demo=...)` 保留原值；`--safeMode` 的新实例仍为安全模式；`--demo` 保持 demo；`--serverId` 沿用原 id（可通过行为/日志/自动化可观测项核对；若无法直接观测记录验证方式）；重启后 RCON/Query 等 `server.properties` 配置继续生效（可重连 RCON 并执行命令） |
| ARGS-06 | P1 | region 压缩格式：`server.properties` 配置 `region-file-compression`（对应属性）为支持的非默认值，启动建点/同 JVM 还原/冷启动 | 新实例启动前重新应用 `RegionFileVersion.configure(...)`；世界区块保存/读取正常、还原后区域文件可读、无区块损坏错误；实际压缩格式变更以文件头/日志/自动化核对（若难以观察记录配置与行为） |
| ARGS-07 | P1 | 一次性参数不重放：以 `--bonusChest` 首次启动生成奖励箱后建点/还原；以 `--initSettings`、`--forceUpgrade`、`--eraseCache`、`--recreateRegionFiles`、`--pidFile <path>`、`--jfrProfile` 等启动后同 JVM 还原 | 还原启动不重放一次性操作：不再次生成奖励箱/不再次清缓存/不重建区域文件/不重复写 pid 文件/不再次升级世界；`server.properties` 保持原文件；同 JVM 启动不会重复执行 `Main.main` 一次性初始化（日志无第二次对应动作）；还原后世界数据不是被重置/重建的空世界 |
| ARGS-08 | P1 | 拒绝空世界保护：正常预检要求 `actualWorldDir` 存在且有 `level.dat`/`level.dat_old` 且 `universe/levelId == actualWorldDir`；构造不满足条件（如确认前移走 `server.properties` 或自动化模拟世界数据缺失/路径不匹配） | 预检失败并在写 marker 前拒绝（`world path mismatch` / `refusing to create an empty world: no level data found ...` / `universe directory does not exist` 等）；绝不通过 `validateAndCreateAccess` 创建新的空世界；旧服保持可写 |
| ARGS-09 | P1 | 默认路径且无自定义 universe 的独立服：使用 `<gameDir>/<world>`（普通 `java -jar server.jar nogui`）执行还原 | 使用默认库 `<gameDir>/mbackups/<world>/`（不带 hash 后缀）；重启上下文 universeDir=gameDir；与原行为兼容；`status` 不显示 `vault=` 后缀 |

## 10. 单机、局域网与还原数据语义（SP/LAN/DATA）

### 10.1 单机与局域网

| ID | 优先级 | 步骤 | 预期结果 |
| --- | --- | --- | --- |
| SP-01 | P0 | 单人世界：建点 S1（钻石块/计分板 17），改为绿宝石块/92，建点 S2；`/backup restore S1` 预览 → confirm；观察重载过程 | 预览提示本地世界重载（`Run /backup restore S1 confirm to roll back; the local world reloads.`）；confirm 后不显示原版「连接丢失」界面、不崩溃；短暂标题/聊天提示后安静重载进入同一世界；方块为钻石块、计分板为 17；玩家背包/位置符合 S1 |
| SP-02 | P0 | 单人 `restore.restartMode` 设为 `EXTERNAL`/`IN_PROCESS` 后重复 SP-01；并用时间树 GUI 执行还原 | 单机始终本地重载（忽略 `restartMode`），不写外部重启提示/不弹 EXTERNAL 确认文案（GUI 显示通用覆盖提示）；GUI 还原同样安静重载并恢复数据 |
| SP-03 | P1 | 单人还原后状态与再次还原：还原完成后再次修改并建点；检查 `/backup status` 的 armed/head；退出世界重进；关闭游戏重开 | 还原后新快照以还原槽为 parent（分支）；同会话 `armed=还原槽` 或按实际记录；退出重进/重启客户端后状态正确，数据保持；`restore.rejoin` 在重载完成后被清理（不导致下次进世界重复重载）；无重复自动重开循环 |
| SP-04 | P1 | 单机快速重复还原 / 还原中玩家按 ESC / 退出世界 | 单机重载流程使用连接保活+静默关闭旧连接（`closeHeldQuietly`）；不弹连接丢失；还原窗口极短，若玩家主动退出世界则不会自动被拉回单人世界（按手动退出逻辑）；不崩溃 |
| SP-05 | P0 | 局域网（LAN）：房主开放局域网，访客（装模组 P1 与纯原版 P2）加入；房主执行还原 S1 confirm | 仅房主（`isSingleplayerOwner`）被保活并由客户端本地重载世界；访客（包括装本模组的访客）被断开并收到可读重连提示（不会跨本地重载擅自重开访客世界）；房主重载后世界为 S1；访客可手动重新加入（房主需重新开放局域网，若 LAN 端口随重载关闭）；无「连接丢失」卡死房主 |
| SP-06 | P1 | LAN + `restartMode=EXTERNAL` | 局域网忽略 `restartMode`：仍仅房主本地重载，不触发独立服正常停服/不写 EXTERNAL 语义；访客断开行为同上 |

### 10.2 稀疏覆盖、还原物化与崩溃恢复

| ID | 优先级 | 步骤 | 预期结果 |
| --- | --- | --- | --- |
| DATA-01 | P0 | 稀疏 pass-through：建点 S1（仅区块 A 有钻石块）；之后在远处新区块 B 生成并建大型结构，修改 A 为绿宝石；建点 S2；还原 S1 | 区块 A 恢复为 S1 的钻石块；**区块 B 不属于 S1 覆盖范围，按稀疏覆盖保留当前磁盘的 pass-through 状态（结构仍在）**，不被清空/误删；玩家/level.dat 等属于 S1 覆盖的目标恢复为 S1；`status` 中 passThrough/coverHits 计数随之变化；还原后 verify/list 正常 |
| DATA-02 | P1 | 快照内 ABSENT 语义：S1 中某文件/目标为不存在（例如 JSON 文件在 S1 前删除，或先有快照后目标首次被记录为 ABSENT）；S2 创建该文件；还原 S1 | S1 对该键的 ABSENT 记录使目标在还原视图中被删除/不存在（对支持缺席的目标/JSON）；新生成的 S2-only 键（S1 无任何记录）保持 pass-through（区别于 ABSENT） |
| DATA-03 | P0 | `restore.forceDirty=true` 默认：还原加载后立即强制保存（`completeRestore` 中保存前保持 marker，保存失败保留 marker）；构造保存失败（磁盘满/只读夹具/自动化）与正常场景 | 正常：还原视图被强制刷到磁盘后再清除 `restore.marker`/`restore.rejoin`；保存失败：日志 `restore force-save failed; keeping restore.marker for the next start: ...`，marker 保留，下次启动继续恢复；不会出现「已报告还原成功但磁盘未物化」 |
| DATA-04 | P1 | `restore.forceDirty=false`：执行还原后观察日志/文件/重启；再执行 `/backup disarm` 后正常保存退出 | 日志 `restore.forceDirty=false: skipped the immediate save; the restored view persists only if the world is saved normally before shutdown`；marker **未清除**（clear=false），本次会话后续正常保存/停服会落盘部分数据；由于 marker 保留，下次启动仍会 resume 还原（需要 `/backup disarm` 才停止覆盖）；记录实际行为并验证 disarm 后重启不再重复覆盖、数据持久化；不崩溃 |
| DATA-05 | P0 | 还原完整性门禁：构造还原目标服务的块数为 0（例如损坏/空覆盖导致 `coverHits==0`，可由自动化或特殊夹具模拟） | `completeRestore` 判定 `coverHits==0`：记录 `restore gate failed: <slot> served no reads; keeping the old world`，清除 restore 文件，返回 false，调用方停止服务器（保留旧磁盘世界），不错误声明还原成功；结合自动化用例 |
| DATA-06 | P1 | 还原事务 marker 生命周期：成功还原并重启后检查库目录：`restore.marker`、`restore.rejoin` 是否删除；未成功/异常路径是否保留；`/backup disarm` 是否清理 | 成功物化后两个 marker 均被删除；异常/中断/forceDirty=false 时按设计保留供 resume；disarm 删除二者并复位 armedSlot/restoring/jsonMaterialized；重启全新 JVM 无 marker 时 armed=no；无残留旧 marker 触发意外还原 |
| DATA-07 | P1 | 崩溃/中断自愈：在快照库 snapshotRoot 放 `dummy.zpack.tmp`/`foo.tmp` 临时文件后重启服务端（先备份库）；在副本库中给某 `.zpack` 追加未提交垃圾字节后重启（可选） | 启动时 `SelfHealing.heal` 被调用（index 存在时）：删除 `.tmp` 残留、日志 `self-heal: temp=.. truncated=.. orphanBlocks=.. damaged=..`（temp 至少 1）；合法快照仍可 verify/还原；未提交垃圾不进入任何快照可见链（截断/忽略，必要时标记 damaged）；若损坏已提交块则标记 damaged 并在 verify/restore 时暴露；不自动重建损坏索引 |
| DATA-08 | P1 | 索引损坏保护：复制一份库，手工截断/写坏 `index.properties`（先备份）后启动；执行 `/backup list` | `Timeline.load` 抛 IOException，BackupRuntime 初始化失败并记录错误日志（不自动重建覆盖原索引）；服务器仍能启动但不提供备份功能；`/backup` 命令返回可读失败（`List failed: ...`/`Restore failed: ...`）而非崩溃；恢复原 index 文件重启后正常；原始损坏 index 内容未被清空/覆盖 |
| DATA-09 | P1 | 外部保存检测：关闭服务器/退出单人，备份 vault；在**不加载本模组**的情况下加载世界、做修改并保存退出（或等效修改 level.dat 并保存）；重新装回模组启动；查看日志与 `status` | `world.state` 与当前 `level.dat` SHA-256 不一致时日志 WARN `level.dat changed since the last clean shutdown: the world was saved while minimal-backup was not running. Targets edited in that window keep their last captured version, so a restore may not cover them.`；`status` 显示 `externalSave=yes`（log 非空时 `lastError` 记录）；不会自动重扫整个世界修复；正常干净停服（无外部修改）后重启不再显示该警告，`world.state` 更新 |
| DATA-10 | P1 | 外部编辑/未捕获窗口的还原表现：在 DATA-09 场景下，用还原旧快照验证：已捕获键按快照回滚，外部修改但快照无记录的键按 pass-through 保留 | 外部会话中新建/修改而未进入快照的目标保持外部磁盘状态（不被回滚覆盖）；被快照覆盖的旧目标恢复快照版本；如外部修改的区块在快照中有旧记录，还原会回到旧记录（符合「last captured version」警告）；记录实际并确认无崩溃/verify 通过 |
| DATA-11 | P1 | 世界状态文件写入时机：正常停服后库内 `world.state` 更新（`levelData=<sha256>`、`savedAt`）；武装还原本轮停服时不写不覆盖 `world.state`（armedSlot != null 直接 return）；冷启动无状态文件时跳过比较 | 正常停服：`world.state` 写入/刷新；还原会话停服：不把被替换磁盘状态当见证写入；首次启动无 `world.state` 时 `checkWorldState` 直接返回不报错；之后正常停服生成，供下次比较 |

## 11. 快照库归属、Legacy 迁移与多 universe（VAULT）

| ID | 优先级 | 步骤 | 预期结果 |
| --- | --- | --- | --- |
| VAULT-01 | P0 | 默认位置新建世界首次启动：检查 `<gameDir>/mbackups/<world>/minimalbackup_snapshots/vault.owner` | 自动写入一行 `worldDir=<规范化绝对路径>`（UTF-8）；后续重启校验相同路径并复用；库文件在 `gameDir/mbackups`，不在世界文件夹内 |
| VAULT-02 | P0 | 归属不匹配：复制世界与库到另一个路径/另一世界名（保留 `vault.owner` 指向旧路径），启动并打开该世界 | 初始化/命令报错：`backup vault ... belongs to <owner>, refusing to reuse it for <world>`；禁止复用且不覆盖/不迁移；旧库文件保持不变；服务器可启动但备份运行时拒绝服务（记录日志/命令失败行为） |
| VAULT-03 | P0 | Legacy 默认库自动复用：在默认世界路径（`<gameDir>/<world>` 或 `<gameDir>/saves/<world>`）准备旧版库（无 `vault.owner`，有合法快照与 `world.state`，且 `levelData==当前 level.dat SHA-256`，无 `restore.marker`/`restore.rejoin`，不存在歧义）；启动 | 自动确认归属并补写 `vault.owner`（内容 `worldDir=<canonical>`）；旧快照正常加载/verify/还原/建新快照；原 `vault.owner` 不被覆盖（已存在合法时直接校验）；日志无拒绝 |
| VAULT-04 | P0 | Legacy 未知归属拒绝：同上但满足任一：`world.state` 缺失/指纹不匹配；存在 `restore.marker` 或 `restore.rejoin`（说明有未决还原）；或同时存在 `<gameDir>/<world>/level.dat` 与 `<gameDir>/saves/<world>/level.dat`（歧义） | 拒绝并报错 `legacy backup vault ... has unknown ownership; verify the world and pending restore before creating ...vault.owner` 或 `ambiguous legacy backup vault ...`；不自动迁移/不覆盖库/不执行未决 marker；不自动重写 `vault.owner` |
| VAULT-05 | P0 | 手工绑定恢复（按 README 流程）：停止服务器，备份世界与库；确认快照来源与 `restore.marker` 后，在库根 `minimalbackup_snapshots/vault.owner` 写入一行 `worldDir=<世界规范化绝对路径>`；重启 | 归属校验通过，旧快照可 list/verify/restore；已存在合法所有权文件不被改写；若路径写错仍会拒绝并提示实际 owner；不修改旧快照格式；验证后 `vault.owner` 内容保持手工写入值 |
| VAULT-06 | P0 | `vault.owner` 格式非法：文件存在但为空、缺 `worldDir=` 行、或值空 | 报错 `invalid vault.owner in <snapshotRoot>` 并拒绝加载；不清除/不覆盖原文件；无世界被误还原 |
| VAULT-07 | P0 | 非默认 universe 的 scoped 库：启动 `--universe /path/custom --world testworld`（默认目录没有同名库/legacy 冲突）；检查 `mbackups`；建点/还原/重启 | 库目录 `<gameDir>/mbackups/testworld__<8位十六进制 SHA-256 前4字节>`；写入 scoped `vault.owner`；`status` `world=testworld vault=testworld__<hash>`；快照/还原/marker 均限定在该 scoped 库；同 universe 重启一致；同 `--gameDir` 下另一 universe 同名世界使用不同 hash 库互不干扰 |
| VAULT-08 | P1 | 非默认 universe 的同名 legacy 库阻挡：在 `gameDir/mbackups/<leaf>` 存在旧版无 owner 但有数据的库时，用非默认 universe 打开同名世界 | 拒绝：`legacy backup vault ... has unknown ownership (missing vault.owner) while opening non-default world ...; refusing to migrate or overwrite`；不会悄悄绕过/复用/覆盖旧库；默认世界 legacy 或有 owner 的库不受此条影响（有 owner 的默认库可与 scoped 新库并存，互不干扰） |
| VAULT-09 | P1 | 非默认 universe 已有 scoped 目录但缺 owner：在 scoped 目录放快照数据并删除 `vault.owner` 后启动 | 拒绝：`backup vault <scopedRoot> has unknown ownership (missing vault.owner); refusing to reuse it for ...`；不自动补写 owner；不覆盖数据；恢复合法 owner（正确路径）后正常 |
| VAULT-10 | P1 | 重命名世界文件夹：默认世界 A 建点后退出，把世界目录 A 改名为 A2（保留旧 vault 在 `mbackups/A`）；启动 A2 | A2 使用新的库 `mbackups/A2`（全新空库/Default 无快照），不会误用 A 的旧库；旧库 `mbackups/A` 仍在磁盘（不迁移/不删除）；按 README 说明记录「重命名文件夹 = 新库」 |
| VAULT-11 | P1 | 默认位置边界判定：`<gameDir>/<world>` 与 `<gameDir>/saves/<world>` 都算默认位置（按 `isDefaultWorldLocation`）；`saves/<world>` 的 legacy 自动复用逻辑与 VAULT-03 一致 | 两种默认位置均走 leaf 库目录（无 hash 后缀）；legacy 归属校验/歧义规则一致；其他父目录（自定义 universe）走 scoped；记录实际路径 |

## 12. 时间树 GUI 与客户端交互相应（UI）

适用有 UILib 的 6 个节点（`1.20.1-fabric/forge` UILib 0.3.6+、`1.21.1-fabric/neoforge` UILib 9.0.0+、`26.3-fabric/neoforge` UILib 22.1.0+）。`1.21.4` 两个节点无 GUI，只验证 CORE-06。

| ID | 优先级 | 步骤 | 预期结果 |
| --- | --- | --- | --- |
| UI-01 | P0 | 安装 UILib 后进入世界按 F9（或改绑后的打开键）；无快照时打开 | 打开 `备份时间树` 界面（UILib 风格；26.3 使用重写组件/纵向树面板），顶部标题 + 右上 `设置` 按钮；空库显示 `还没有快照。改动后新建一个。`；底部按钮存在；无崩溃/缺纹理 |
| UI-02 | P0 | 从时间树点击 `新建`：查看输入弹窗默认名；修改/保留名称后确认；观察界面与工具提示 | 弹窗标题 `新建快照`、提示语，默认名称 `备份 <yyyy-MM-dd HH:mm>`（英文 `Backup ...`）；确认后显示 `处理中…` → 完成后刷新树并出现新节点（标题为名称）；`/backup list` 中该快照 `name=<名称>` 且 `by=uuid\|name`（网络请求走 CREATE 分支）；若缓冲为空失败显示可读失败（`操作没有完成`/聊天提示），不产生快照 |
| UI-03 | P0 | 悬停新建快照节点；检查 tooltip 内容 | 显示名称（空名称显示 `第 N 代`）、条目数（`X 个文件`）、逻辑/磁盘大小（`逻辑 ...，磁盘 ...`）、`由 <玩家名> 创建`（createdBy 中竖线后的名称）、创建时间（yyyy-MM-dd HH:mm 本地时区）、损坏/已删除红色提示（如适用）；若有封面缩略图且在底部之上有空间，显示封面图（宽≤面板、高≤64，不遮挡底部按钮）；无空间时自动省略封面 |
| UI-04 | P0 | 封面缩略图：单人/局域网房主（整合服同 JVM）在游戏中通过时间树新建快照；再在专用服务端用客户端时间树新建快照对比 | 单人/房主（渲染线程可用世界帧缓冲）：快照创建时抓取干净世界画面（在 GUI 绘制前捕获），保存 `minimalbackup_snapshots/thumbnails/<slot>.png`，下次悬停显示封面且不是 GUI 截图；专用服务端：无客户端世界可截，不生成缩略图、tooltip 无封面、不报错（ThumbnailBridge 未安装） |
| UI-05 | P0 | 绑定「创建备份」键（默认未绑定）后，在世界中无任何界面打开时按键；再在打开时间树或其它 GUI 时按键 | 无界面：不打开时间树，直接发送 CREATE（名称默认时间戳），无树打开时聊天返回服务端回执（成功 `Created Sx ...` 或失败原因）；新快照有默认时间戳名称并带封面（单人）；有任意界面打开时按键无效（不发送请求）；非 OP 仅本地权限提示（见 PERM-04） |
| UI-06 | P0 | 非 OP 只读树：见 PERM-03；补充检查点击禁用按钮/无选中时按钮状态 | Create 始终对非 OP 禁用；Restore/Rename/Verify/Delete 对非 OP 或未选中节点禁用；Refresh/Done 可用；无选中时 OP 的 Restore/Rename/Verify/Delete 也禁用；OP 在线被 deop/op 后 onTickScreen 刷新按钮状态 |
| UI-07 | P0 | 选中节点后点 `校验` | 立即发送 VERIFY，状态显示 `处理中…`；成功状态行显示 `<名称> 校验通过：X 个文件，缺失 Y 个`（来自服务端 targets/present/absent/passThrough/failures 的映射，按语言文件；失败显示 `<名称> 校验未通过`/`操作没有完成` 及问题数）；列表随后刷新；不改变选中/不崩溃 |
| UI-08 | P0 | 选中节点点 `改名`：弹窗初始值（当前名称/默认时间戳）；改名确认；取消 | 弹出 `重命名快照` 弹窗，输入框预填当前非空名称或默认时间戳；确认成功状态行 `已重命名 <slot>` 并刷新列表/节点标题；取消不发送请求；空名称/特殊字符按服务端实际处理 |
| UI-09 | P0 | 选中节点点 `删除`：弹窗内容；取消后再次确认删除 | 弹出 `删除这个快照？` + `这个快照会被标记为已删除，之后的快照仍然有效。`；取消不删除；确认后状态行 `已删除 <slot>`、刷新列表；节点默认从树中消失；开启 `显示已删除` 后重新刷新可见墓碑节点（红色/已删除 tooltip），仍不提供恢复入口 |
| UI-10 | P0 | 点击右上 `设置` 打开 ConfigScreen；切换 `显示已删除：开/关`；点 `完成` 返回 | 设置页标题 `设置`，仅显示 `显示已删除：开/关` 一行，切换立即改状态并写回 `config/minimalbackup-client.toml`（重启后保持）；提示文案说明改动立即生效并写回且按键在控制设置改绑；`完成` 返回时间树并刷新（isPauseScreen=false）；设置页打开期间收到后台响应仍路由回时间树（TreeUi.accept）不丢待处理请求 |
| UI-11 | P0 | 选中节点点 `恢复`：观察确认弹窗（分别在各模式/策略下）；取消；再次确认 | 先发 RESTORE 预览请求；`确认回滚？` 弹窗：IN_PROCESS 显示同 JVM 重启提示（`当前世界会被「%s」覆盖。模式：同 JVM 重启（无需人工启动）。`）；EXTERNAL 显示外部重启提示（或降级版 + 原因）；单机 LOCAL_RELOAD 显示通用覆盖不可撤销提示；取消不执行；确认携带 token 提交；成功后状态行显示对应 `已提交还原请求...`（本地重载 / 同进程重启 / 外部停服）并进入还原流程（`8/9/10`） |
| UI-12 | P1 | GUI 策略变化重确认：打开还原确认弹窗后，由另一控制台改 config + `/backup reload` 改变模式/降级原因，再点确定 | 服务端返回 `plan-changed`（错误码前缀）；UI 捕获后把新计划解析并弹出更新后的确认框，标题/正文包含 `重启策略已变化，请重新确认：`+ 新提示；不执行还原；再次确认新 token 后成功（或再变再弹） |
| UI-13 | P1 | UI 请求失败/无权限/空选中：断网前发送操作、服务端返回失败响应、或非 OP 构造请求 | 状态行显示 `操作没有完成`/服务端失败消息（`minimalbackup.ui.line.failed` 或具体文本）；列表刷新不崩溃；不残留 `处理中…` 永远不消失；非 OP 越权被服务端断开且无世界修改 |
| UI-14 | P1 | 树形结构/分支显示：建 S1、S2，从 S1 还原后建 S3、从 S2 还原后建 S4（或在隔离世界构造多分支）；打开时间树观察节点连线与点击选择 | 节点按 parent 形成分支树（非简单线性）；选中高亮环正确；点击节点选中后可以操作；滚动/拖拽树视图可用；刷新后结构一致；节点不重叠/不越出面板（记录 UI 缩放 1x/2x/3x 表现） |
| UI-15 | P1 | 26.3 UILib 22 专项（两个 26.3 节点）：检查时间树布局/滚动/拖拽/悬停 tooltip/设置页 | 新的 UILib 22 组件/纵向面板（TreePanel）显示所有按钮与节点、tooltip 与封面逻辑正常；不依赖旧 UILib 0.3/9 组件；无缺失纹理/类错误；操作与功能与旧版一致 |
| UI-16 | P2 | 大量快照（30+）时间树显示与操作 | 树只显示存活（+开启时含墓碑）节点；列表行数/状态行不溢出；滚动可用；刷新/校验/删除后仍可正常选中/操作；无卡死或内存泄漏（重复开关 10 次） |

## 13. 离线 CLI（CLI）

CLI 位于模组 jar 内 `engine.cli.Main`，不依赖 Minecraft/加载器。**只能在世界已停止时运行**；库键为 `mbackups` 下目录名（默认世界：叶子目录名；自定义 universe：带 `__hash8` 的 vault 名）。可先复制库副本测试。

```bash
java -cp <mod.jar> engine.cli.Main list     <gameDir> <worldKey>
java -cp <mod.jar> engine.cli.Main rollback <gameDir> <worldKey> <slot> <targetDir>
java -cp <mod.jar> engine.cli.Main compact  <gameDir> <worldKey>
java -cp <mod.jar> engine.cli.Main heal     <gameDir> <worldKey>
```

| ID | 优先级 | 步骤 | 预期结果 |
| --- | --- | --- | --- |
| CLI-01 | P0 | 对已停服库执行 `list`（默认世界与 scoped 库各一次）；检查表头/各行/末行 | 输出 tab 分隔表头 `slot gen parent savedAt damaged tombstone entries logical physical name` 及每快照一行；末行 `head=<slot> gen=<nextGen>`；与游戏内 `list`/`status` 一致；退出码 0 |
| CLI-02 | P0 | 对包含多个区块/玩家数据的快照执行 `rollback ... <slot> <targetDir>`（targetDir 为复制/新建的隔离目录）；用离线 NBT/Anvil 工具或再次开服验证还原目录 | 输出 `restored=.. deleted=.. skipped=.. regions=.. chunks=.. removed=.. preserved=.. dropped=.. external=.. warnings=..`；目标目录中 region/entities/poi 及自定义维度 `.mca` 按每区块块重建（未覆盖区块保持 targetDir 既有基底），整文件目标（level.dat/playerdata/data）被还原；文档说明「已存在 region 文件作为基底，未覆盖区块保持不变」；verify 通过/开服可读（注意版本锁定：仅同 MC 版本使用） |
| CLI-03 | P1 | `rollback` 错误场景：未知 slot（退出码 2）、tombstone（退出码 2）、damaged（退出码 4）、参数不足（退出码 2） | stderr 可读消息 `unknown snapshot: ...` / `snapshot is deleted: ...` / `snapshot is damaged, strict restore refused: ...`；不改目标/库；对应退出码精确匹配 |
| CLI-04 | P0 | 停服后删除若干快照并 `compact`；再 `list`/开服 verify；与在线 `/backup gc confirm` 效果对比 | 输出 `scanned=.. compacted=.. deleted=.. skipped=.. blocksScanned=.. blocksKept=.. blocksDropped=..`；不可达块被清理/文件压实；存活快照仍可 verify/还原；CLI compact 仅调用 Compactor，不清理 JSON 版本（记录实际）；退出码 0 |
| CLI-05 | P1 | 在库副本制造 `.tmp` 残留/未提交尾块后执行 `heal`；再制造已提交块损坏 | 输出 `tempDeleted=.. truncated=.. bytesTruncated=.. orphanBlocks=.. damaged=..`；无损坏时退出码 0；有 damaged 时列出 `damaged: <file>` 到 stderr 并退出码 3；不自动重建索引/不修改合法块 |
| CLI-06 | P1 | `help`/`--help`/无参数/未知命令 | 无参数/未知命令打印 usage 并退出码 2；help/--help/-h 打印 usage 退出码 0；stderr/stdout 行为符合 CLI 源码；不触碰任何库 |
| CLI-07 | P1 | 跨 Codec/版本边界：对 addon codec 库或损坏索引执行 CLI（若配置了测试 addon/复制库） | CLI 只注册内置 `zstd/1`（不加载加载器入口的 addon）；对非 zstd/1 库/损坏索引应报错退出（非 0）而非写出错误数据；记录实际错误信息与边界 |

## 14. 存储引擎边界、Codec API 与外部限制（LIMIT/CODEC）

| ID | 优先级 | 步骤 | 预期结果 |
| --- | --- | --- | --- |
| LIMIT-01 | P0 | 明确额外文件边界：开启捕获时，在 S1/S2 间修改默认排除目录文件、未配置后缀普通文件、符号链接和非配置后缀的数据库文件；另放一个受管 JSON 作对照；还原 S1 后核对 | 默认排除或不受管的路径保持当前磁盘状态，链接不跟随；受管 JSON 按预览确认后回到 S1。`verify`/`status` 对受管文件计数；包含 JSON 的模组目录如不希望归档，须把该目录加入 `extraFileExcludes` |
| LIMIT-02 | P1 | 本地/版本锁定：记录库的 `index.properties` 中 `minecraftVersion`/`engineVersion`；确认跨 MC 版本还原不在支持范围；不实际跨版本回滚日常数据 | 快照元数据记录 `worldName`/`minecraftVersion`/`engineVersion`（`/backup list` 不直接显示版本但 index 字段存在；记录抽查）；文档明确本地 `<gameDir>/mbackups` 且不可跨版本还原；不将跨版本失败作为缺陷（非目标） |
| LIMIT-03 | P1 | 外部工具/离线修改世界（模组关闭）后再装回：见 DATA-09/10；确认日志警告且不自动全盘重扫 | 仅 level.dat 指纹检测 + WARN，不自动重新扫描全图；`status` `externalSave=yes`；还原仍按最后捕获版本 + pass-through 工作 |
| LIMIT-04 | P1 | Codec 不匹配保护：复制库后编辑 `index.properties` 的 `codec=zstd/1` 为 `unknown/9` 或 `zstd/other`，启动服务器/执行 `list` | 启动日志/命令报错 `Backup vault codec mismatch: vault was created with '<old>', but current runtime uses 'zstd/1'. Remove the old backup directory or install/remove the codec addon.`；不读写/不损坏原快照；恢复原 index 后正常；对应 README 的「vaults never interchangeable」 |
| LIMIT-05 | P1 | Codec addon 合约（可选，用最小测试 addon 模组；无 addon 时标 BLOCKED）：实现 `CodecProvider`（`codecId/compressFull/compressDelta/decompress`，可测默认 6 参 `compressDelta` 转发），在加载器入口打开世界前 `CodecRegistry.register`，创建快照/多版本增量/verify/还原/GC；再移除 addon 启动 | 新库 `index.properties` 写入 addon `codecId`；字节精确 round-trip（decompress(compressFull(raw))==raw；decompress(compressDelta(target,dict),dict)==target；dict=null 为 FULL；subTargetType 0=文件/1=区块）；长模式提示经 6 参重载传递（若覆盖）；同一时间只允许一个非默认 id（重复注册第二个应拒绝/记录）；移除 addon 后库因 codec 不匹配拒绝加载（不损坏数据）；回滚/拷出后再卸载；离线 CLI 不加载 addon（见 CLI-07） |
| LIMIT-06 | P1 | 强制脏数据/世界保存与还原的边界：还原后（forceDirty=true）立即 `/stop` 再冷启动验证；还原后不保存直接强杀进程（kill -9，测试环境允许时）再启动 | 正常 stop：数据保持；强杀后重启：若 marker 未清（forceDirty=false 或保存失败）则根据 marker 继续 resume 还原，不丢还原事务；若 marker 已清则已强制保存的数据仍在；记录实际并确认无崩溃/无静默丢数据（配合自动化 case） |
| LIMIT-07 | P1 | 快照槽位/命名规则：检查自动生成 slot 为 `S1、S2、...`（按 `nextGen` 递增，不复用已存在名）；创建带空格/中文/超长显示名与非法 slot 参数；库文件/索引字段转义 | 自动槽名符合 `^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$`；显示名（displayName）可含空格/中文并按 `index.properties` 转义/还原无损（重启后 list/UI 一致）；命令 slot 参数仅接受合法命名；不会路径穿越（`..`、斜杠等非法 worldKey/键被拒绝，见自动化 E 系列） |
| LIMIT-08 | P1 | 关键帧/压缩参数影响：`keyframeInterval=2`（修改同一目标 4+ 版本）、`zstdLevel=1/22`、`zstdLong=true` 分别建点/verify/还原 | 参数被 ConfigValues 传入引擎（日志无错误）；每 N 个版本追加 FULL 块（可通过块大小/块表或自动化观察文件增长模式，实机以 verify/还原正确为准）；不同级别/长模式均创建成功、verify 通过、可还原；`verifyAfterWrite=true` 写入校验通过（false 时不回读但功能仍正常） |
| LIMIT-09 | P2 | 性能/空间基线（记录不强制阈值）：小/中/大型世界（可选 `bench` 夹具）下建点耗时、物理/逻辑比、还原启动耗时 | 结果记录在报告；稀疏增量存储物理占用远小于整包；Delta 后续快照显著小于首快照；无 OOM/超时；作为回归趋势参考 |

## 15. 逐节点回归矩阵与退出标准

| 范围 | 必测项 | 说明 |
| --- | --- | --- |
| 全部 8 节点 | 自动化全部通过；CORE-01～07；SNAP-01/03/05/06/07；TRIG-01/04；JSON-02；RET-01/04/05；CMD-01～04/06；RP-01/02/06/08/10；PERM-01/03；SP-01；DATA-01/03；VAULT-01/03；LIMIT-01 | 每节点至少完成一组全链路「建点→修改→建点→verify→还原→冷启动核对」与单机/命令行冒烟；1.21.4 两节点 UI 用例仅验证无 UILib 提示，其余命令/还原必须通过 |
| `26.3-fabric`、`26.3-neoforge`（最高优先级深度） | 上表全部 + DED-01～04/10～19、MODE-01～07、ARGS-01～09、SP-03～06、DATA-02～11、VAULT-02/04～11、UI-01～16、CLI-01～07、LIMIT-04/06/07 | 混合客户端（含 vanilla 与 loader 无模组客户端）、连续两次还原、同 JVM 重启、EXTERNAL/AUTO 降级、参数保真、时间树、RCON/Query、`/stop` 冷启动全量回归 |
| `1.21.1-fabric/neoforge`、`1.20.1-fabric/forge` | 全部 + DED-01～04/10～12/16、MODE-02～04、ARGS-01/03/05、UI-01～12、VAULT-01～05 | 每个节点至少跑通完整独立服同 JVM 还原 + 混合客户端分流 + 时间树核心；1.20.1 Forge 重点验证 refmap/Mixin、旧版 UILib 树与 `SimpleChannel` 能力判定；1.21.1 验证 `DimensionDataStorage` 钩子/SavedData 还原 |
| `1.21.4-fabric/neoforge` | 全部 + DED-01～04/10～12/16、MODE-02～04、CORE-06（无 GUI 提示）、LIMIT-01/03/04 | 该节点**无时间树**，只做命令/聊天；验证 `DimensionDataStorage` 1.21.4 钩子、SavedData 命名空间与还原、无 UILib 时不崩溃；UI-* 全标 NA |

**实机退出标准：**

1. 全部 P0 用例 PASS；P1 FAIL 必须有缺陷单、影响评估与明确规避；BLOCKED 必须写清缺什么环境（无 UILib、无多输出夹具、无测试插件等）。
2. 每个节点至少记录：MC/加载器/依赖版本、启动参数、客户端类型与能力（带模组/无模组/vanilla）、测试世界设置、日志关键片段；报告区分「静态/单元」「无玩家自动化」「真实客户端联机」三类结果（任何未实际执行项标「待测」，不得默认通过）。
3. 所有还原用例必须做**冷启动复查**：还原后核对方块/计分板/背包/位置（按用例覆盖），再 `/stop` 等 JVM 完全退出，冷启动新 JVM 再核对数据与 `/backup status`（`armed=no`，除非用例明确检查同会话/保留 marker 行为）。
4. 至少一个完整 `26.3` 双节点完成混合客户端（带模组/无模组/vanilla）联机还原、连续两次还原与 EXTERNAL 冷启动恢复闭环。

## 16. 测试记录模板

```text
测试轮次：        日期：        测试人：
节点/版本：        MC:        加载器:        依赖（UILib/Fabric API/ForgeConfigAPIPort）:
启动参数：
客户端组合：带模组X人 / 加载器无模组Y人 / 纯原版Z人
自动化结果：build.sh=     node-parity=     config-parity=     hooks=     package=
| 用例 ID | 结果(PASS/FAIL/BLOCKED/NA) | 实际结果摘要 | 证据（日志/截图/命令输出） | 缺陷编号 |
| --- | --- | --- | --- | --- |
| CORE-01 |  |  |  |  |
| DED-01 |  |  |  |  |
| ... |  |  |  |  |
```

**重点日志关键字**：`backup runtime ready:`、`restore marker found; re-armed`、`restore armed for`、`restore: armed .* with mode=EXTERNAL`、`restore restart: starting world=`、`restore materialized: serving`、`restore hold: session=`、`restore gate failed:`、`restore: post-arm error`、`restore: failed to halt server`、`restore force-save failed`、`self-heal:`、`legacy backup vault`、`codec mismatch`、`level.dat changed since the last clean shutdown`、`GC files=`、`Full baseline:`、`json gc:`。

## Phase 2 实机 GUI 回归记录（2026-12-31）

- **环境：** KDE Plasma KWin Wayland（`DISPLAY=:0`，`Scale: 1.5`，1920×1200）；MC 26.3 以 `SDL_VIDEODRIVER=x11`、MC 1.21.1 以 `GLFW_PLATFORM=x11` 运行；全部使用通过 Gradle init script 注入的**全新隔离 `gameDir`**（`/tmp/mb-gui-263nf`、`/tmp/mb-gui-263fab`、`/tmp/mb-gui-1211nf`），无旧存档污染；输入使用 `/dev/uinput`，截图使用 `spectacle`。
- **自动化复验（修复后）：** `./build.sh`（E1–E17、H0–H3）、`./tests/test-config-parity.sh`（8 节点）、`./tests/test-node-parity.sh`（8 节点）、`gradle :26.3-neoforge:build :26.3-fabric:build` 均通过。

| 节点 / 场景 | 用例 | 结果 | 实机观察与证据 |
| --- | --- | --- | --- |
| `26.3-neoforge` 启动与配置 | CORE-01/02 | PASS | 隔离目录 `/tmp/mb-gui-263nf` 启动正常（NeoForge 26.3.0.119，UILib 22.1.0）；启动日志 **0 条 `logoFile` 弃用警告**；生成的 `config/minimalbackup-local.toml` **不含 `restore.restartMode`**，`minimalbackup-client.toml` 含 `ui.showTombstones = false`。 |
| `26.3-neoforge` 时间树 CRUD 与设置 | UI-01/02/03/07/08/09/10/14 | PASS（修复 ARGB 后复验） | F9 打开时间树：新建 `S1`（3082 files / 56.7 MiB stored / 7.5 MiB on disk / Created by Dev / 含缩略图）、`Verify`、`Rename`（`S1-diamond`）、修改后新建 `S2-emerald`（8.2 MB → 64 KB）、`Delete` `S3 before restore S1`（墓碑）、`Config` 切换 `showTombstones` 立即写回 `minimalbackup-client.toml` 并显示墓碑。还原后 `S4` 正确从 `S1-diamond` 分支。**修复缺陷：** `26.3-neoforge`/`26.3-fabric` 的 `TimeTreeScreen.java` 与 `ConfigScreen.java` 使用 6 位 RGB（缺 `0xFF` alpha），导致标题/空状态/状态行/配置页文字全透明；改为 `0xFF...` ARGB 后实机复验（`/tmp/mb-263nf-fix-03-tree.png`、`/tmp/mb-263nf-fix-04-config.png`）全部清晰可见。 |
| `26.3-neoforge` 单机本地重载与冷启动 | UI-11 / SP-01/02/03 | PASS | 时间树点击 `Restore` 弹出简化后的 `LOCAL_RELOAD` 确认框（`"The world will be replaced with 'S1-diamond' and reload locally. This cannot be undone."`，无旧 `IN_PROCESS`/`EXTERNAL` 术语）；确认后约 2 秒安静重载且无「连接丢失」界面（`restore materialised: serving S1 for this session; coverHits=94`）；`0 90 0` 为 `diamond_block`、`probe=17`。Save & Quit 后同会话重进仍为 `diamond_block`/`17`（同会话 `armed=S1`）；`restore.marker`/`restore.rejoin` 已清除；全新 JVM 冷启动后 `armed=no`。 |
| `26.3-fabric` 版本对齐与 GUI 本地重载 | CORE-01 / UI-01/11 / SP-01 | PASS | 隔离目录 `/tmp/mb-gui-263fab`；日志确认精确加载 **`fabric-api 0.169.0+26.3`**（无 ForgeConfigAPIPort 降级）、`forgeconfigapiport 26.3.1`、`uilib 22.1.0`。新建 `S1-fab`（`diamond_block`/`17`）→ 修改（`emerald_block`/`92`）→ `S2-fab` → F9 时间树点击 `Restore` 弹出 `LOCAL_RELOAD` 确认框并本地重载（`coverHits=105`），核验 `0 90 0` 为 `diamond_block`、`probe=17`。 |
| `1.21.1-neoforge` + FTB + `copyJson=true` | UI-01/11 / JSON-02/04 / SP-01 | PASS | 隔离目录 `/tmp/mb-gui-1211nf`，载入官方 `FTB Library 2101.1.41` + `FTB Teams 2101.1.12` + `FTB Quests 2101.1.42` + `FTB Chunks 2101.1.25` + `Architectury` + `UILib 9.0.0`。`minimalbackup-server.toml` 开启 `copyJson=true`、`extraFileExtensions=["json","snbt"]` 并 `/backup reload`。新建 `S1-ftb`（`ftb-extra-probe.snbt`、`mb-extra-probe.json`、`serverconfig/mb-sentinel.txt`）→ 变异并新增 `mb-s2-only.snbt` → 新建 `S2-ftb` → F9 时间树（UILib 9.0.0 标题与计数正常）点击 `Restore` 本地重载（`restore: files for S1 restored=3 deleted=1 unchanged=5 skipped=0`、`coverHits=119`）。核验：`ftb-extra-probe.snbt` 回到 `state: s1`、`mb-extra-probe.json` 回到 `{"stage":"s1"}`、`mb-s2-only.snbt` 已删除、`serverconfig/mb-sentinel.txt` 保持 `beta-sentinel-keep` 未被覆盖。 |
| `26.3-*` 缩略图时机观察 | UI-04 | KNOWN ISSUE（低优先级） | 在 MC 26.3 上，**通过 F9 时间树弹窗打开期间创建快照**时，`ThumbnailCapture.capturePending()` 在 `extractRenderState` 触发 `Screenshot.takeScreenshot` 会截到上一帧的 GUI 按钮（`/tmp/mb-263nf-10-hover-s1.png`）；而**无界面时通过 `/backup create` 创建**（`/tmp/mb-263fab-04-f9.png` 的 `S2-fab`）缩略图为干净世界画面。待后续按 MC 26.3 渲染管线时序将截图点前移至世界渲染结束、GUI 提交前。 |
| 其他轻度观察 | UI-10 / UI-11 | NOTE | ① `26.3-*` `ConfigScreen` 底部提示行未自动换行，在长英文文案时右侧边缘截断；② 时间树 GUI 的 `LOCAL_RELOAD` 确认弹窗目前显示通用覆盖文案，不额外列出额外文件增/改/删计数（命令行 `/backup restore <slot>` 预览已包含完整计数）。③ 专用服客户端断开提示文案本轮未单独再连客户端（M1 已有无头独立服 3-JVM 闭环）。 |
