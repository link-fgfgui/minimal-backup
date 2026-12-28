# Dedicated Server 还原与重启计划

状态：待实施。按 **P0 → P1 → P2** 分阶段实施，每个阶段单独提交、单独验收。先解决混合客户端中断还原与事务边界漏洞，再补齐同 JVM 重启的运行参数保真与库隔离，最后落地可选重启策略与确认闭环。

---

## 范围、不变量与现有行为约束

覆盖全部 8 个 Stonecutter 节点：

| MC 版本 | Fabric 节点 | Forge / NeoForge 节点 |
|---|---|---|
| 1.20.1 | `1.20.1-fabric` (Loader 0.15.11, FAPI 0.92.11) | `1.20.1-forge` (Forge 47.3.0) |
| 1.21.1 | `1.21.1-fabric` (Loader 0.16.10, FAPI 0.116.17) | `1.21.1-neoforge` (NeoForge 21.1.251) |
| 1.21.4 | `1.21.4-fabric` (Loader 0.16.14, FAPI 0.119.4) | `1.21.4-neoforge` (NeoForge 21.4.161) |
| 26.3 | `26.3-fabric` (Loader 0.20.1, FAPI 0.169.0) | `26.3-neoforge` (NeoForge 26.3.0.119) |

核心约束（各阶段均不得破坏）：

- **等待交互不变**：还原期间继续仅通过标题和聊天提示玩家（`RestoreReconnect.announceHold`），玩家可经原版 ESC 菜单主动断开。不新增等待界面、退出按钮、倒计时或强制超时。
- **状态语义不变**：区分「等待新服就绪」（`waiting=true`）与「断线后重连重试」（`armed=true`），保留现有重试节奏（`START_DELAY=40`、`READY_DELAY=10`、`RETRY_DELAY=40`、`DROP_TIMEOUT=100`、`MAX_ATTEMPTS=90`）。玩家主动退出后不得被自动拉回服务器。
- **单人与局域网隔离**：单人世界继续由客户端重新打开，保留 `26.3-neoforge` 加载前先 `disconnectWithProgressScreen()` 清理旧会话的顺序；局域网仅保活房主（`server.isSingleplayerOwner`）。`restore.restartMode` 仅作用于独立服，不参与单人与局域网路径。
- **格式与验收底线**：不修改 `.zpack`、`index.properties`、`json` 等快照格式。既有无玩家服务端测试仅证明实例替换与数据持久化，不能替代真实混合客户端联机验收。

---

## P0　混合客户端与还原事务

### 0.1 现状问题与根因定位

1. **未按连接检查协商通道（8 节点现状）**：
   - `1.21.1-neoforge` / `1.21.4-neoforge` / `26.3-neoforge`：`NetworkRegistration` 使用 `event.registrar("1").optional()` 允许无模组客户端加入，但 `MinimalBackupNeoForge` 的 `RestoreHandoff.handoff` 直接发送 `RestoreSignalPayload`，发送路径经 `NetworkRegistry.checkPacket`，对未协商通道抛出 `UnsupportedOperationException`。
   - `1.21.1-fabric` / `1.21.4-fabric` / `26.3-fabric`：`FabricNetwork` 直接调用 `ServerPlayNetworking.send`，未调用 `ServerPlayNetworking.canSend`。
   - `1.20.1-fabric`：`FabricNetwork` 仅检查 `RestoreSignalPayload.ID`，未同时检查 `RestoreReadyPayload.ID`。
   - `1.20.1-forge`：`ForgeNetwork` 使用单 `SimpleChannel`（`minimalbackup:main`，协议 `"1"`）承载全部 4 条消息，通过 `CHANNEL.isRemotePresent(player.connection.connection)` 校验，但缺少连接有效性保护与单人异常隔离。
2. **`BackupService.restore` 事务顺序与异常逃逸**：
   - 当前先调用 `runtime.prepareRestore(slot)`（写入标记并置 `restoring=true`，此时 `BackupHooks.discardWrites()` 已拦截后续写盘），再调用 `RestoreHandoff.restart(server)`（已置 `RestoreSwap.swapping=true` 并启动 supervisor 线程），最后循环给玩家发 Signal。
   - 任意一位玩家发送抛异常即跳入 `catch`，跳过剩余玩家、跳过 `RestoreHold.hold`、跳过 `server.halt(false)`；旧服继续运行并接受游戏操作，但磁盘写入被静默丢弃。
   - 独立服 `restarting=true` 时，当前 `List<ServerPlayer> held = players;` 把全体玩家（含 `signal` 返回 `false` 的无协议客户端）直接塞入 `RestoreHold.hold`，既未断开不支持者，又在后续给其发送 `RestoreReadyPayload`。
3. **`RestoreHold` 故障传播与跨轮竞争**：
   - `beat()` 未捕获单连接异常；`ScheduledExecutorService.scheduleAtFixedRate` 遇到未捕获异常会静默终止后续全部心跳，导致全员读超时掉线。
   - `hold()` 与 `ready()` 未对单连接做异常隔离；Ready 发送失败时未及时释放该连接。
   - `ready()` 的 1500ms 延迟关闭线程直接调用全局 `close()`，若 1500ms 内触发新一轮还原，会误关新一轮保活连接。
   - `close()` 与不支持玩家断连使用 `Component.translatable("minimalbackup.restore.reconnect")`，原版客户端缺少该键时会显示原始 key 字符串。
4. **`BackupRuntime.arm` 部分失败污染状态**：
   - `arm()` 在写盘前就改写了 `armedSlot`/`restoring`/计数器，写 `restore.marker` 或 `restore.rejoin` 任一失败会留下半写磁盘标记与脏内存状态；若简单调用 `disarm()`，又会误清上一轮已完成还原仍生效的会话覆盖（`armedSlot != null && !restoring`）。
5. **`RestoreReconnect` 主动离开误重连风险**：
   - `RestoreReconnect.tick()` 在 `waiting=true && remote=true` 时，只要 `client.getConnection() == null` 就转入 `armed=true`，随后仅在 `ClientScreens.current() instanceof TitleScreen` 时 `disarm()`。但原版从多人服 ESC 主动断开默认进入 `JoinMultiplayerScreen` 而非 `TitleScreen`，存在把主动退出的玩家在 40 tick 后自动拉回的风险。

### 0.2 实施任务

#### 1. 复现并锁定失败条件（先测后改）

- [x] **抽取可注入的共享恢复编排接口**：在 `src/main/java/.../server/` 为 `BackupService.restore` 的执行流程引入包内可见协作层（或 `RestoreGateway` 接口），解耦玩家遍历、能力查询、Signal 发送、断连、保活、重启调度与 `server.halt(false)`，不改变对外 `BackupService.restore(MinecraftServer, String, boolean)` 签名。
- [x] **新增故障注入与分流自动化测试**（放入 `src/test/` 或 `src/test-hooks/`，纳入 `./build.sh` / `./tests/test-hooks.sh`）：
  - 三人在线（P1 支持、P2 缺少通道、P3 支持）：验证仅 P1/P3 收到 Signal 并进入保活名单，P2 被正常断开且不中断流程，`halt(false)` 仅调用一次。
  - 三人在线（P1 支持、P2 预检通过但发送抛 `UnsupportedOperationException`/`RuntimeException`、P3 支持）：验证 P2 降级为断连且不进入保活名单，P3 仍收到 Signal 并进入保活名单，`halt(false)` 仅调用一次。
  - 零玩家 / 全员不支持 / 全员发送前已掉线：验证不启动多余保活心跳，仍完成重启调度与停服。
  - `RestoreHold` 单连接故障隔离：第 1 个连接在 `beat()` / `ready()` 抛异常时，第 2 个连接仍持续收到后续心跳和 Ready，故障连接被单独清理。
  - 延迟关闭跨轮隔离：第 1 轮 `ready()` 的延迟关闭触发时，不影响已开启的第 2 轮保活连接。
- [ ] **实机复现并记录基线**（`1.21.1-neoforge` 与 `26.3-neoforge`）：
  - 分别记录「纯原版客户端 + 装模组客户端」和「装 NeoForge 但未装本模组客户端 + 装模组客户端」的实际行为、异常堆栈与服务端日志。
  - 若环境中存在其他必装网络模组拒绝原版加入，切换为最小模组集（仅本模组）复测并注明环境。

#### 2. 按连接判定能力与逐人隔离

| 节点 | `supportsHold(server, player)` 精确适配 | 说明 |
|---|---|---|
| `1.20.1-fabric` | `ServerPlayNetworking.canSend(player, RestoreSignalPayload.ID) && ServerPlayNetworking.canSend(player, RestoreReadyPayload.ID)` | 同时校验双通道 ID |
| `1.21.1-fabric`、`1.21.4-fabric`、`26.3-fabric` | `ServerPlayNetworking.canSend(player, RestoreSignalPayload.TYPE) && ServerPlayNetworking.canSend(player, RestoreReadyPayload.TYPE)` | 按版本使用对应 `CustomPacketPayload.Type`（或对应 ID 重载） |
| `1.21.1-neoforge`、`1.21.4-neoforge`、`26.3-neoforge` | `NetworkRegistry.hasChannel(player.connection, RestoreSignalPayload.TYPE.id()) && NetworkRegistry.hasChannel(player.connection, RestoreReadyPayload.TYPE.id())` | 直接检查当前 PLAY 连接协商出的两个通道（1.21.x 为 `ResourceLocation`，26.3 为 `Identifier`）；保留 `NetworkRegistration` 的 `.optional()` |
| `1.20.1-forge` | `conn != null && conn.isConnected() && CHANNEL.isRemotePresent(conn)` | 核对 `ForgeNetwork.CHANNEL` 协议号 `"1"` 同时注册了 `RestoreSignalPayload`(id=0) 与 `RestoreReadyPayload`(id=3) |

- [x] **重构 `RestoreHandoff`**：将 `Handoff` 拆为无副作用预检 `boolean supportsHold(MinecraftServer server, ServerPlayer player)` 与实际发送 `boolean sendSignal(MinecraftServer server, ServerPlayer player, String slot)`；预检同时校验连接非空且 `isConnected()`，不按加载器推测能力；发送方法内部仍需容忍并发掉线和通道状态变化。
- [x] **在 `BackupService` 建立独立保活名单**：
  - 彻底移除 `List<ServerPlayer> held = players;` 的全员保活路径。
  - 独立服同 JVM 重启路径：逐人 `try/catch` 处理——仅当连接仍有效、`supportsHold == true`、`sendSignal == true` 且发送后连接仍有效时加入 `held`；其余在线玩家单独执行 `player.connection.disconnect(...)`。
  - 断连文案统一改为 `Component.translatableWithFallback("minimalbackup.restore.reconnect", "Minimal Backup: restoring a snapshot; please reconnect shortly.")`（同时同步中英翻译文件，确保有模组客户端本地化、无模组原版客户端可读、不出现裸翻译键）。
  - 单人与局域网路径继续仅检查并保活房主（`isSingleplayerOwner`）。
- [x] **重构 `RestoreHold` 为代际隔离（Session Batch）模型**：
  - 引入递增 `sessionId` 封装每次保活批次（`HoldBatch(sessionId, slot, entries, heartbeatExecutor)`）。
  - `hold()`：逐连接 `try/catch` 接管（`listenerSetter` + `playerList.remove`），单人失败仅清理该连接并继续；有效连接数为 0 时返回 `false` 且不创建心跳线程。
  - `beat()`：外层捕获 `Throwable` 防止调度器终止；内层逐连接 `try/catch`，断开或发送异常的连接从当前批次摘除并清理。
  - `ready()`：捕获当前 `batch` 快照，逐连接 `try/catch` 发送 Ready，失败的连接立即单独关闭释放；1500ms 延迟线程仅关闭匹配该 `batch.sessionId` 的剩余连接。
  - `close()`：统一使用 `translatableWithFallback` 断连文案，逐连接 `try/catch`。
- [ ] **核查并按需修复 `RestoreReconnect` 主动离开路径**：（代码已扩展识别 `TitleScreen` / `JoinMultiplayerScreen` / `RealmsMainScreen`，待实机复测确认）
  - 先在实机复现「等待期间按 ESC 点击断开连接回到 `JoinMultiplayerScreen`」是否被误拉回。
  - 若复现误重连，精准区分「玩家主动断开」与「服务端断开/超时断线」（例如区分 `DisconnectedScreen` 与 `JoinMultiplayerScreen`/`TitleScreen`，或在主动退服回调处调用 `RestoreReconnect.cancel()`），确保主动离开后不会自动重连，且不影响正常收到 Ready 后的重连与 `EXTERNAL` 模式的断线重试。

#### 3. 明确还原事务边界与并发防护

将 `BackupService.restore` 严格切分为三个阶段：

1. **Phase A：提交前预检（写标记之前，失败安全返回，旧服保持可写）**
   - [x] 校验 `confirm`、`restore.restoreMarker=true`、目标快照存在/非 tombstone/非 damaged、`verify(slot)` 无失败、世界目录存在且合法、以及重启策略/参数预检（P1/P2 接入点）。
   - [x] 互斥校验：通过进程级并发锁拒绝重复/并发的还原请求（如命令与 UI 同时触发、或 `RestoreSwap.swapping` 仍为 `true`）。
   - [x] 若 `restore.autoCheckpointBeforeRestore=true`，先 `server.saveEverything(true, true, true)` 并创建 `pre-restore` 快照；此阶段任何失败均不写标记、不启替换任务、不停止旧服。
2. **Phase B：标记原子生效（`BackupRuntime.arm`）**
   - [x] `BackupRuntime.arm(slot)` 在写盘前保存全部操作前内存状态（`prevArmedSlot`、`prevRestoring`、`prevJsonMaterialized`、计数器、`lastError`）以及磁盘旧标记状态；使用 `AtomicFiles` 写入 `restore.marker`（以及单机所需 `restore.rejoin`）。
   - [x] 任一标记写盘失败时，回滚清理本轮已写出的新标记（或恢复旧内容）并**恢复操作前内存状态**，禁止无条件调用 `disarm()` 抹掉上一轮已生效的快照覆盖。
   - [x] 仅在标记全部落盘成功后才提交新内存状态（`armedSlot = slot; restoring = true`）。
3. **Phase C：提交后不可逆停服（尽力通知 + 必达 `halt`）**
   - [x] 一旦 `arm()` 成功，玩家通知、非支持者断连、保活接管、重启调度均为尽力执行（全部包裹独立异常处理），**在 `finally` 中保证执行且仅执行一次 `server.halt(false)`**，绝不因通知/保活异常把旧服留在「继续运行但丢弃写入」的半死状态。
   - [x] 重启启动前检查旧服线程已退出且世界 `session.lock` 已释放，禁止在锁未释放时启动第二个实例。
   - [x] 替换启动失败时：保留已写入的 `restore.marker`、关闭全部保活连接（`RestoreHold.close()`）、重置 `RestoreSwap.swapping=false` / `afterServerExit=null` 及并发锁，并在日志中明确记录失败阶段（停服超时 / 路径校验 / 锁占用 / 世界加载 / 实例启动）与人工重启恢复方法。

**P0 验收标准**：
- 支持协议的玩家在还原后自动重连，无协议客户端（纯原版 & 装加载器无本模组）收到可读提示断开并在新服就绪后可手动重进。
- 任意连接缺失通道或发送抛异常都不会中断还原或影响其他在线玩家，心跳与 Ready 不会因单连接故障失效。
- 事务失败要么在写标记前干净中止（旧服可写），要么在写标记后必然停服并保留可恢复的 `restore.marker`，不存在旧服继续接受操作却丢弃写入的状态。

---

## P1　保留实际运行参数

### 1.1 现状缺口（全 8 节点 `*Restart.java` 与 `BackupRuntime`）

- 8 个节点的 `FabricRestart` / `ForgeRestart` / `NeoForgeRestart` 均硬编码：
  - `gameDir.resolve("server.properties")`（忽略实际配置路径）；
  - `LevelStorageSource.createDefault(gameDir)` + `validateAndCreateAccess(worldKey)`（完全忽略 `--universe` 与 `--world`，若世界不在 `<gameDir>/<worldKey>` 会静默新建空世界）；
  - `Services.create(..., gameDir.toFile())`（原版 `Main.main` 实际传入的是 `universeDir`）；
  - 未应用 `setPort` / `setDemo` / `setId` / `safeMode` / `RegionFileVersion.configure(...)`，且日志仅打印 `settings.getProperties().serverPort` 而非实际监听端口。
- `BackupRuntime` 仅用 `worldDir.getFileName()` 推导 `<gameDir>/mbackups/<worldKey>`，同一 `gameDir` 下不同 `--universe` 的同名世界会共用同一备份库与 `restore.marker`。

### 1.2 实施任务

- [x] **设计不可变 `ServerRestartContext`（共享 `server/` 包）**：在旧实例停止前（Phase A）采集并冻结以下字段，禁止重新解析操作系统进程命令行：
  - **目录与路径**：`gameDir`、`propertiesPath`（通过 Mixin Accessor 读取 `DedicatedServer.settings` → `DedicatedServerSettings.source`）、`universeDir`（从 `storageSource` 真实父目录获取）、`levelId`（`storageSource.getLevelId()`）、`actualWorldDir`（`server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize()`）、`servicesDir`（与原版 `Main` 一致对齐 `universeDir`）。
  - **网络绑定**：`configuredPort`（`server.properties` 值）、`cliPortOverride`（若有）、`actualPort`（`server.getPort()`，用于覆盖 `--port` 及 `server-port=0` 动态端口复用）、`localIp`（`server.getLocalIp()`）。
  - **持续运行标志**：`safeMode`、`demo`（`server.isDemo()`）、`serverId`（`server.getServerId()` / Accessor）、以及数据包配置策略。
- [x] **启动期仅在解析完成处捕获无法从运行实例反推的参数**：
  - 优先直接读取运行中 `DedicatedServer` 字段；仅对运行期无法直接读出的参数（如 `--safeMode`、原始 `--port` 覆盖值），在原版 `Main.main` 解析完成或 `WorldLoader.PackConfig` 初始化处用轻量 Mixin 捕获并存入只写一次的 `StartupFlags`。
  - 按版本核对 1.20.1 / 1.21.1 / 1.21.4 / 26.3 的 `Main.main` 参数清单，严格区分：
    - **持续配置（重启须保留）**：`--universe`、`--world`、`--port`、`--safeMode`、`--demo`、`--serverId`、`server.properties`（含 `regionFileCompression`、RCON/Query）。
    - **一次性操作（重启禁止重放）**：`--initSettings`、`--forceUpgrade`、`--eraseCache`、`--recreateRegionFiles`、`--bonusChest`、`--jfrProfile`、`--pidFile`、`--help`、重复 `showGui()`。
  - 禁止为保留参数而修改用户的启动脚本或向 `server.properties` 回写命令行临时覆盖值。
- [x] **世界路径强校验与禁止新建空世界**：
  - 采集 `ServerRestartContext` 时校验 `actualWorldDir` 存在且 `universeDir.resolve(levelId).normalize().equals(actualWorldDir)`，禁止仅由 `gameDir + worldKey` 推断路径。
  - 重启器打开世界前再次校验：`actualWorldDir` 仍存在、`session.lock` 未被占用、`access.getLevelDirectory().path().toAbsolutePath().normalize().equals(actualWorldDir)` 且已有世界数据（1.21.1+ `access.hasWorldData()`，1.20.1 检查 `level.dat`）；任何一项不满足立即关闭 `access` 并中止启动，绝不进入创建空世界分支。
- [x] **端口与网络绑定保真**：
  - 构造替换 `DedicatedServer` 实例时，在服务器线程启动进入 `initServer()` 之前应用 `setPort(...)`、`setDemo(...)`、`setId(...)` 及对应 `safeMode`（传给 `WorldLoader.PackConfig`）与 `RegionFileVersion.configure(...)`。
  - 核对 `--port` 覆盖 `server.properties` 以及 `server-port=0` 动态端口两种场景（动态端口下沿用旧实例实际监听端口以保证已保活客户端重连到原地址，若端口被占则清晰报错）。
  - 在 `SERVER_STARTED` 阶段记录真实监听结果（`server.getLocalIp()` + `server.getPort()`）以及 RCON/Query 状态，不再仅打印 `server.properties` 里的配置值。
- [x] **审查并加固 `BackupRuntime` 跨 `--universe` 备份库归属**：
  - 保持 `<gameDir>/mbackups/<worldKey>` 对默认路径老库的向后兼容（不改快照格式），在库内记录规范化世界归属路径（例如在 `world.state` 或独立元数据文件中写入 `worldPath=<canonicalPath>`）。
  - 同一 `gameDir` 下不同 `--universe` 存在同名世界时：
    - 非默认 `--universe` 新建库使用带路径短哈希的独立目录名（如 `<worldKey>__<hash8>`），确保两世界快照库与 `restore.marker` 完全隔离；
    - 若目标库目录已存在但记录的 `worldPath` 与当前世界不一致，或老库归属不明无法确认属于当前世界，**明确报错拒绝初始化/还原**，绝不自动迁移或静默覆盖。
- [x] **下沉共享协调逻辑，瘦身 8 节点 `*Restart` 适配层**：
  - 将参数校验、锁等待、`RestoreSwap` 生命周期管理、失败清理与日志统一收口到共享 `server/`（如 `ServerRestartCoordinator`）。
  - 各节点的 `FabricRestart`、`ForgeRestart`、`NeoForgeRestart` 仅负责版本特定的 `Services` / `WorldLoader` / `WorldStem` / `DedicatedServer` 构造调用。
  - 保留 `26.3-neoforge` 通过 `ServerRestoreMixin` 在原始服务端线程维护 FML 生命周期与动态替换 shutdown hook 的机制，并核对其他节点多轮替换后的 shutdown hook 是否正确指向最新实例（避免 `SIGTERM`/Ctrl+C 仍指向已死亡的旧实例）。

**P1 验收标准**：
- 使用与 `server.properties` 不同的 `--port`、自定义 `--universe` 根目录、同名对照世界（另一 `--universe` 下同名目录）以及含空格路径，连续执行两次还原。
- 还原后原地址仍可连接，加载的是原世界且对照目录零改动；RCON 可正常重连，`/stop` 正常停服并退出 JVM，冷启动后数据完整且 `armed=no`。

---

## P2　可选的独立服重启策略

### 2.1 共享配置定义与策略语义

在 `ConfigSchema` 中新增枚举选项支持（`ConfigSchema.Type.ENUM` 或受控枚举定义，配套更新 `ConfigValues` 校验/非法值回退），在 `restore` 分组加入 `restore.restartMode`（`Side.SERVER`，默认 `AUTO`）：

| 模式 | 预检行为 | 确认与执行行为 |
|---|---|---|
| `AUTO`（默认） | 预检支持同 JVM 替换 → 选定 `IN_PROCESS`；任一安全前提不满足 → 降级选定 `EXTERNAL` 并记录原因 | 确认提示中写明实际采用方式（以及降级时需外部/人工重启和原因），按确认结果执行 |
| `IN_PROCESS` | 强制要求同 JVM 替换；无法保证世界路径、启动参数或平台支持时预检失败 | 在写标记之前（Phase A）直接拒绝并说明原因，旧服保持可写 |
| `EXTERNAL` | 跳过同 JVM 替换校验，仅校验目标快照、世界路径与标记写入条件 | 写入 `restore.marker` 并正常 `server.halt(false)` 停服，由外部脚本、systemd/Docker/面板或管理员拉起；模组不自行派生新 JVM |

### 2.2 实施任务

- [x] **配置 Schema 与 8 节点同步**：
  - 在 `ConfigSchema`、`ConfigValues` 增加枚举选项支持并注册 `restore.restartMode`（默认 `AUTO`）。
  - 同步全部 8 个节点的 `ForgeConfig.java` / `NeoForgeConfig.java`（使用 `defineEnum`，确保 `tests/test-config-parity.sh` 继续零硬编码键通过）。
  - 同步更新 `src/test/java/.../config/TestConfigSchema.java`（更新 restore 键数量断言、覆盖默认值与非法值回退）、`en_us.json`、`zh_cn.json`、`UiText.java` 与 `README.md`。
- [x] **统一确认提示与策略变更重确认（命令 + 时间树双入口）**：
  - 在共享 `server/` 定义 `RestorePlan`（包含 `slot`、`effectiveMode`、`requiresManualStart`、`fallbackReason`、`planToken`）。
  - **命令入口**：`/backup restore <slot>` 返回包含实际重启方式、是否需人工启动及降级原因的确认提示并登记待确认计划；`/backup restore <slot> confirm` 执行前重算 `RestorePlan`，若实际策略相对确认时发生变化（例如配置被热重载或运行条件变更），拒绝执行并输出最新提示要求重新确认。
  - **时间树 GUI 入口**（同步 `src/main/java/.../TimeTreeScreen.java` 与 `versions/26.3-*/.../TimeTreeScreen.java` 两套实现）：点击「恢复」先向服务端请求预览计划（`RESTORE(confirm=false)`），在 `ConfirmDialog` 中展示服务端返回的实际重启方式与是否需人工启动；点击确认时携带策略标记提交 `RESTORE(confirm=true)`，若服务端检测到策略已变化（如返回 `plan-changed`），客户端重新弹窗要求再次确认。
- [x] **实现 `EXTERNAL` 模式的断线与客户端重连衔接**：
  - 独立服处于 `EXTERNAL` 决策时：不调度同 JVM 重启，不设置 `RestoreSwap.swapping`，不调用 `RestoreHold.hold`（严禁跨进程保活）。
  - 对支持协议的玩家（按 P0 连接能力判定）：先尽力发送 `RestoreSignalPayload` 再正常 `server.halt(false)` 断开连接；客户端收到 Signal 进入等待后，随连接关闭自然转入既有重试路径（`armed=true, countdown=START_DELAY`，按既有 `RETRY_DELAY`/`MAX_ATTEMPTS` 重试），无需等待旧 JVM 发送 `RestoreReadyPayload`，且不修改现有网络包协议。
  - 对不支持协议的玩家：使用 `translatableWithFallback` 正常断开，提示稍后手动重进。
  - 命令回执、GUI 状态和文档中明确说明：服务器以正常退出结束，是否自动重启取决于外部进程管理器或启动脚本策略（例如 `Restart=on-failure` 不会在正常退出时自动拉起）。
- [x] **静态评估：复用原版世界加载与实例创建流程（实机第三方模组验证待测）**：
  - **不可重入阶段（禁止重放）**：`SharedConstants.tryDetectVersion()`、`Eula`、`pidFile`、`CrashReport.preload()`、`JvmProfiler`、`Bootstrap.bootStrap()/validate()`、`Util.startTimerHackThread()`、NeoForge `ServerModLoader.load()`、`gametest` 分支、以及 `Main.main` 末尾的 `LogManager.shutdown()` / 重复 `showGui()` / 重复注册 `Server Shutdown Thread`。
  - **可重入阶段（已由薄适配层复用）**：`DedicatedServerSettings` 加载、`RegionFileVersion.configure(...)`、`LevelStorageSource.validateAndCreateAccess`、`ServerPacksSource.createPackRepository`、`WorldLoader.load`、`DedicatedServer` 构造、`ctx.applyTo(...)`（`setPort`/`setDemo`/`setId`/`setLocalIp`）与 `MinecraftServer.spin`。
  - **差异与结论**：1.21.1 与 26.3 的 `Main.main` 均把一次性初始化与世界加载耦合在同一个方法体内，且 26.3 NeoForge 在 `Main.main` 中加入了 `LogManager.shutdown()`、FML 仍会 join 原始服务端线程。**建议保留现有共享 `ServerRestartCoordinator` + 8 节点薄 `*Restart` 适配层**，无需强行拆分/反射重入 `Main.main`；第三方模组静态状态与数据包重载生命周期留待实机回归验证。

---

## 回归矩阵与交付规范

### 1. 自动化检查清单（每阶段提交前必跑）

```bash
./build.sh                       # 纯 Java 引擎 + ConfigSchema + 共享恢复单测 + test-node-parity.sh
./tests/test-config-parity.sh    # 8 节点配置构建器一致性
./tests/test-hooks.sh            # MC Artifact Hook 层 + BackupService/RestoreHold/arm 故障注入用例
# 8 节点编译打包（使用 SDKMAN 环境 Gradle）
./tests/test-package.sh          # 产物 Jar 校验（refmap、loader 版本下限、mixin 配置）
```

### 2. 分节点实机回归矩阵

| 范围 | 必测场景 | 通过条件 |
|---|---|---|
| 全部 8 节点 | 编译、打包、配置一致性、Hook 与故障注入单测 | 既有套件全部通过，新增能力分流、事务回滚与故障注入用例全部通过 |
| `1.21.1-neoforge`、`1.21.4-neoforge`、`26.3-neoforge` | 装模组 + 纯原版 + 装加载器无本模组客户端混合在线；交换加入顺序与触发还原者 | 无 `NetworkRegistry.checkPacket` 未协商通道异常；支持者自动重连，其余收到可读提示并可手动重进 |
| 全部 Fabric（4 节点）+ `1.20.1-forge` | 混合在线、全员无协议、无人在线 | 仅双通道均支持的连接收到自定义消息并进入保活，所有场景均能正常停服并完成还原 |
| 26.3 两端优先，其余节点逐版回归 | 单人、局域网（房主+访客）、独立服、等待期间主动离开（ESC 回到多人列表）、连续两次还原 | 不强弹等待界面，主动离开不被自动拉回，单人重开无注册表/标签错误，连续还原无延迟关闭串扰 |
| 独立服专项（P1 + P2） | 命令行 `--port` 覆盖、动态端口 `0`、自定义 `--universe` + 同名对照世界、含空格路径、`--safeMode`、`--demo`、`--serverId`、启动失败降级、`EXTERNAL` 模式、RCON、`/stop` 冷启动 | 原地址与原世界一致，对照目录无改动，标记生命周期正确，JVM 正常退出无残留线程/实例 |

### 3. 实机验证步骤与报告规范

- **隔离环境**：所有实机回归仅使用隔离测试世界，不触碰日常存档。
- **数据与冷启动复查**：每次还原后核对玩家背包、位置、方块状态与记分板，再执行 `/stop` 等待 JVM 完全退出，冷启动新 JVM 确认 `backup status` 显示 `armed=no` 且上述数据依然保持还原结果。
- **记录要素**：每次实机记录 MC 版本、加载器与版本号、完整启动参数、在线玩家客户端类型与能力、实际连接结果（重连/手动重进/主动退出）、以及关键服务端日志片段。
- **交付报告分栏**：测试报告必须明确区分三类结果——① 静态检查与单元测试、② 无玩家自动化测试、③ 真实客户端联机实测；任何未实际执行的场景明确标记为 **待测**。
