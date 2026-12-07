# 全寄生主控架构迁移计划

状态：已完成 Phase 0 ~ Phase 4 架构迁移 · 分支：`main`

本文档定义将 HyperPods-X 核心控制逻辑从 App 前台服务（`PodsService`）整体迁移至系统蓝牙宿主（`com.xiaomi.bluetooth` / `com.android.bluetooth`）的架构设计与分阶段实施计划。

---

## 1. 目标与已定决策

### 1.1 架构目标
- **彻底脱离 App 进程存活约束**：强杀 App 或重启手机且不启动 App 时，AACP 会话、原生控制面板操作、入耳检测暂停/恢复、对话感知降音、Smart Routing 智能流转与动态头部追踪均保持完整可用。
- **消除跨进程折返**：将主控状态机与 AirCore L2CAP、`ConversationAudioHost`、音频播放监听、原生弹窗/超级岛收归同一宿主进程，并建立 `com.xiaomi.bluetooth` ↔ `com.android.bluetooth` 宿主间直连 Binder，移除经 App 中转的多跳 IPC。
- **App 轻量化**：App 退化为纯界面遥控器与配置/校准/试听/诊断工具，不常驻后台。

### 1.2 已确认的设计取舍
1. **彻底移除 `PodsService`**：不保留无 LSPosed 环境的前台服务兜底，移除 `PodsService`、`BootReceiver`、常驻前台通知及相关权限（`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_CONNECTED_DEVICE`、`RECEIVE_BOOT_COMPLETED`）。
2. **彻底删除非原生悬浮窗**：移除 `PopupController` 与 `SYSTEM_ALERT_WINDOW` 权限及相关界面引导；弹窗与超级岛统一由 `com.xiaomi.bluetooth` 原生触发，仅保留宿主代理发出的低/满电提醒与锁屏通知兜底。
3. **分阶段上机验证**：按 Phase 0 → Phase 4 顺序推进，每阶段完成单元测试与真机联调验收后再进入下一阶段。

---

## 2. 现状盘点

### 2.1 已寄生组件（App 被杀后仍存活）
- **`com.xiaomi.bluetooth`（`HubHost`，UID 1002）**：BLE 扫描与广播解析（`ScanEngine` / `AdvertisementParser` / `KeyVault`）、开合盖状态机与原生弹窗/超级岛（`LidController` / `PopupDriver` / `LidRelayHost`）、电量账本与小组件/电量提醒（`BatteryLedger` / `WidgetDriver` / `BatteryNotifier`）、原生融合面板数据注入（`NativeControlHost`）、AirCore AACP Socket 旁路（`NativeAacpHost`）、对话感知音轨包络执行器（`ConversationAudioHost`）、宿主音频播放/通话模式监听、Smart Routing 超级岛（`SmartRoutingIsland`）。
- **`com.android.bluetooth`（`SpatialHost`，UID 1002）**：空间音频渲染器与 AAC-ELD 编码注入、Apple VendorID 伪装（`BluetoothAudioNative`）、头追姿态消费、A2DP/HFP 连接门控（`AudioGateMode`）与路由切换、AVRCP 绝对音量同步、HFP `+XAPL` 兼容处理。
- **`com.milink.service` / `com.android.settings` / `com.android.systemui` / `com.miui.securitycenter` / `com.miui.misound`**：UI 适配与状态展示层，通过 `HubReader` 拉取 `HubHost` 快照。

### 2.2 仍滞留 `PodsService` 的核心逻辑与痛点
- `ControlSession` + `ClassicTransport`：AACP 会话与命令队列。App 被杀后 `HubHost.appDied()` 调用 `loseControl()`，原生卡片降噪/空间音频经 `PendingIntent` 回调 `NativeControlReceiver` 失效。
- `EarDetectionController`：入耳检测自动暂停/恢复，App 被杀后中断。
- `ConversationController`：存在同进程绕远折返（`com.xiaomi.bluetooth` → App → `com.xiaomi.bluetooth`）。
- `SmartRoutingController`：存在跨三进程折返（`com.xiaomi.bluetooth` 音频监听 → App 决策 → `com.android.bluetooth` 切路由/门控 → `com.xiaomi.bluetooth` 写 AACP/弹超级岛）。
- `SpatialAudio`：头部追踪高频四元数经 App 中转后再通过 Binder 推往 `com.android.bluetooth`，增加延迟且 App 被杀即中断。

---

## 3. 目标架构

### 3.1 进程与模块边界

```mermaid
flowchart LR
    subgraph XBT["com.xiaomi.bluetooth (UID 1002 · 主控中心)"]
        Hub["HubHost (唯一状态权威)"]
        Ctrl["HostControlSession / NativeAacpHost"]
        SR["HostSmartRouting"]
        Ear["HostEarDetection"]
        Conv["HostConversation -> ConversationAudioHost"]
        SpTrack["HostSpatialTracker"]
        NativeUI["NativeControlHost / PopupDriver / SmartRoutingIsland"]
        Hub --- Ctrl
        Hub --- SR
        Hub --- Ear
        Hub --- Conv
        Hub --- SpTrack
        Hub --- NativeUI
    end

    subgraph ABT["com.android.bluetooth (UID 1002 · 音频执行器)"]
        SpHost["SpatialHost (Codec / HRTF / AudioGate / A2DP & HFP 路由)"]
    end

    subgraph OtherHosts["其余系统宿主 (MiLink / Settings / SystemUI / SecurityCenter / MiSound)"]
        Reader["HubReader (ContentProvider 快照 + HUB_CHANGED)"]
    end

    subgraph App["com.hyper.podsrx (按需打开 · 无常驻服务)"]
        UI["Miuix / iOS UI & 校准向导 & AudioTrack 试听"]
        Bridge["DeviceBridgeProvider (薄代理)"]
    end

    XBT <-->|"宿主间 Binder (SpatialWire)"| ABT
    XBT -->|"只读快照"| OtherHosts
    App <-->|"HubWire v2 (按需订阅 + 下发操作)"| XBT
```

- **主控宿主选择 `com.xiaomi.bluetooth`**：AirCore L2CAP、原生数据 Provider、弹窗/超级岛与 `ConversationAudioHost` 均位于该进程，且支持 libxposed API 102 热重载（`com.android.bluetooth` 持有 native 编码器钩子，禁止热重载）。
- **代码分层边界**：
  - `core:protocol`（纯 Kotlin，无 Android 依赖，强制单测覆盖）：承接全部协议编解码、控制白名单/值校验、重连与看门狗决策、入耳/对话/智能流转/姿态解算状态机。
  - `core:wire`：维护 `HubWire v2`、`HubBundles`、`SpatialWire`、`DeviceBridgeWire` 契约定义。
  - `hook`（Java 胶水层）：负责宿主回调注册、线程/Socket 管理、`ReloadLifecycle` 资源回收与系统 API 调用，不引入 `kotlinx-coroutines` 依赖。
  - `app`：纯设置与状态展示界面、校准引导与 `AudioTrack` 试听、日志导出、宿主热重载/重启及 `DeviceBridgeProvider` 薄代理。

### 3.2 宿主自治配置与持久化
重启后用户不打开 App 时，宿主必须独立获取全部运行配置：
- **用户开关与设备信息**：通过 `XposedService.getRemotePreferences("device_state")` 持久化并推送给宿主实时生效，补齐目前遗漏的 `ear_automation`、`conversation_off_requested`、已绑定设备 `model`/`name`/`firmware` 缓存等键。
- **敏感与高频状态**：保留 `KeyVault`（`com.xiaomi.bluetooth` Device-Protected Storage + AndroidKeyStore）存放 IRK/ENC；在宿主 Device-Protected Storage 新增轻量配置存放 3x3 空间音频校准矩阵、最近缓存的 ANC/允许关闭状态（用于 Smart Routing 休眠态展示）。

### 3.3 线程模型与稳定性约束
- **主线程零阻塞**：AACP 阻塞读循环、L2CAP 建连、写后重连与宿主间同步 Binder 调用均在独立 `HandlerThread` / 专属 I/O 线程执行，禁止占用 `com.xiaomi.bluetooth` 主线程。
- **异常隔离**：所有 Hook 回调、BroadcastReceiver、AudioManager 回调及工作线程入口做顶层异常捕获并写入 `DiagnosticLog`，防止拖垮系统蓝牙配套服务。
- **热重载安全（`ReloadLifecycle`）**：
  - 所有新建线程、Socket、Receiver、`AudioPlaybackCallback`、`AudioDeviceCallback`、Binder `DeathRecipient` 必须注册清理句柄。
  - 写配置回读、对话降音活跃、动态头追活跃期间通过 `ReloadLifecycle.rejectWhile(...)` 拒绝热重载，避免残留双连接或失控 `VolumeShaper`。
- **宿主间通道自恢复**：`com.xiaomi.bluetooth` ↔ `com.android.bluetooth` 任一侧重启或热重载后，监听 `BluetoothAudioWire.READY` / `Binder.DeathRecipient` 自动重连并恢复门控状态。

---

## 4. 关键协议变更

### 4.1 宿主间 `SpatialWire` 通道
- `SpatialHost` 的广播握手（`SpatialWire.ACTION`）与 `onTransact` 校验除原有 `appUid`（过渡期）外，放行 `Process.BLUETOOTH_UID`（同 UID 校验 + 发送包名 `com.xiaomi.bluetooth` 校验）；Phase 4 完成后收紧为仅允许 `Process.BLUETOOTH_UID`（校准试听仅在 App 播放本地 `AudioTrack`，空间开关与头追控制统一走 `HubWire v2`）。
- 在 `hook` 新增 `SpatialBridgeClient`，供 `HubHost` 内 `HostControlSession`、`HostSmartRouting`、`HostSpatialTracker` 共享调用 `QUERY`、`FIXED`、`START`、`POSE`、`STOP`、`AUDIO_ROUTE`、`AUDIO_GATE`。

### 4.2 `HubWire v2`（反转主从契约）
- **状态权威反转**：
  - 移除 `PUSH_CONTROL`、`AACP_ROUTE`、`WRITE_AACP`、`RESTART_AACP`、`RETIRE_STANDBY`、`WAKE_FOR_CONTROL`、`SMART_ROUTING_ISLAND` 以及 `ON_AACP` / `ON_AUDIO_ACTIVITY` / `ON_SMART_ROUTING_REVERSE` / `ON_WAKE_REQUEST`。
  - `HubBundles.State` 扩展为完整运行时快照：包含连接态、设备信息、全量 `controls` 映射、EQ、`pending` 集合、佩戴态、对话感知诊断态、Smart Routing 快照与本地蓝牙 MAC、空间音频与头追诊断态。
  - `HubBundles.State.controlAlive()` 改为仅依赖 `control.connected`，`HubReader` 的 `smart_routing_awake` 摘除 `appAlive` 门禁。
- **App → Hub 控制指令**：
  - `HELLO`（订阅实时状态流，不再传递 `controlTarget`）
  - `SET_CONTROL` / `SET_EQUALIZER` / `SET_CALL_CONTROL` / `RECONNECT`
  - `SMART_ROUTING_TAKEOVER` / `STEALTH_WAKE` / `PREVIEW_SMART_ROUTING_ISLAND`
  - `SPATIAL_SELECT_MODE` / `SPATIAL_CALIBRATION_CMD`（开始/采样/完成/取消/回中/自检）/ `SPATIAL_REFRESH`
  - `SYNC_CONFIG`（配置变更即时通知宿主刷新）
  - `REQUEST_POPUP`（预览弹窗/超级岛）、`SET_ALIAS`、`GET_DIAGNOSTICS`、`GET_STATE`、`UNBIND_DEVICE`
- **Hub → App 单向推送**：`ON_STATE`（全量快照）、`ON_MESSAGE`（结构化事件码/错误码，由 App 侧按语言资源渲染，禁止宿主下发硬编码 UI 文案）。

### 4.3 清理清单（随各阶段退役）
- **删除类**：`PodsService`、`BootReceiver`、`NativeControlReceiver`、`PopupController`、`ClassicTransport`（App 侧）、`ControlSession`（App 侧）、`EarDetectionController`（App 侧）、`ConversationController`（App 侧）、`ConversationBridge`、`ConversationWire`、`SmartRoutingController`（App 侧）、`SpatialAudio`（App 侧头追核心部分拆分为轻量试听/校准代理）。
- **删除 Manifest 权限**：`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_CONNECTED_DEVICE`、`SYSTEM_ALERT_WINDOW`、`RECEIVE_BOOT_COMPLETED`。
- **依赖复核**：Phase 4 完成后确认 App 侧是否仍需 `HiddenApiBypass`，无引用则移除。

---

## 5. 分阶段实施路线

每个阶段均须通过仓库质量门禁：
`./gradlew :app:testDebugUnitTest :core:protocol:test :core:wire:testDebugUnitTest`

### Phase 0：底座搭建与真机取证
- **任务**：
  1. `SpatialHost` 放行 `Process.BLUETOOTH_UID`，在 `hook` 实现 `SpatialBridgeClient` 并接入 `ReloadLifecycle`。
  2. 真机取证：验证 `com.xiaomi.bluetooth`（UID 1002）下发起 BR/EDR L2CAP `PSM 0x1001` 直连的两种方案（调用 AirCore `a2.b.connectDevice` vs 反射 `BluetoothSocket` 隐藏构造器），确定稳定且不触发冗余系统弹窗的实现。
  3. 将 `Controls` 校验规则（`allowed`、`valuesForWrite`）及 AACP 连接/回读状态辅助下沉至 `core:protocol` 并补全单测。
  4. 补全 `FrameworkBridge` 与宿主侧配置持久化字段；定义 `HubWire v2` 与 `HubBundles` 新字段（保持单测覆盖）。
- **真机验收**：
  - `com.xiaomi.bluetooth` 到 `com.android.bluetooth` 的 `QUERY` / `AUDIO_GATE` / `AUDIO_ROUTE` 调通，且蓝牙重启后可自动重连。
  - 验证宿主直连 `PSM 0x1001` 建连、收发与回收正常。

### Phase 1：AACP 控制会话迁入 `HubHost`
- **任务**：
  1. 在 `hook` 实现 `HostControlSession`（消费 `NativeAacpHost` 与 Phase 0 确定的直连传输），在 `HubHost` 内接管握手、看门狗、命令队列、写后回读、秘钥直写 `KeyVault` 与连接事件。
  2. `NativeControlHost` 改直调同进程 `HubHost` 控制接口；移除 `NativeControlReceiver` 与 `controlTarget` `PendingIntent`。
  3. `HubBundles.State.controlAlive()` 摘除 `appAlive` 门禁。
  4. App 改为经 `HubWire v2` 读取控制状态并下发 `SET_CONTROL` / `SET_EQUALIZER` / `RECONNECT`；移除 App 侧 `ControlSession` 与 `ClassicTransport`。
- **真机验收**：
  - 强杀 App 后，设备中心与控制中心可正常切换四档聆听模式且回读准确。
  - 重启手机不打开 App，开盖或连接耳机后自动接入 AACP，型号、电量与设置同步正常。

### Phase 2：入耳检测与对话感知迁入 `HubHost`
- **任务**：
  1. 在 `hook` 实现 `HostEarDetection`（复用 `EarPlaybackPolicy`），在宿主内监听音频播放/输出路由并派发媒体键。
  2. 在 `hook` 实现 `HostConversation`（复用 `ConversationPolicy`），直接同进程调用 `ConversationAudioHost`。
  3. 移除 `ConversationBridge`、`ConversationWire` 及 App 侧 `EarDetectionController`、`ConversationController`。
- **真机验收**：
  - 强杀 App 后，摘下一只耳机自动暂停、戴回自动恢复；手动暂停的音乐不会被误恢复。
  - 强杀 App 后，说话触发独立音轨压低、结束平滑恢复；断开或摘下后无残留 `VolumeShaper`。

### Phase 3：Smart Routing 智能流转迁入 `HubHost`
- **任务**：
  1. 在 `hook` 实现 `HostSmartRouting`（复用 `SmartRoutingPolicy`、`OnDemandRoutingPolicy`、`SmartRoutingYieldBanner`）。
  2. 宿主内直接订阅 ACL / A2DP / HFP / `ACTIVE_DEVICE_CHANGED` / `SCREEN_ON` / `SCREEN_OFF` 广播，直连 `HubHost` 音频监听、`SmartRoutingIsland` 与 `SpatialBridgeClient`。
  3. `HubReader` 的 `smart_routing_awake` 摘除 `appAlive` 门禁；移除 App 侧 `SmartRoutingController`。
- **真机验收**：
  - 强杀 App 后，休眠潜行唤醒（面板切降噪、亮屏预热）、多设备自动抢占/让权、超级岛撤销按钮、12 秒无播放空闲释放、灭屏释放、防外放临时静音全链路正常。

### Phase 4：头部追踪迁入与退役 `PodsService`
- **任务**：
  1. 在 `hook` 实现 `HostSpatialTracker`（复用 `MotionCodec`、`MotionCalibration`、`Quaternion`），在宿主内订阅耳机 `0x17` 姿态流并直推 `SpatialBridgeClient`，校准矩阵持久化至宿主 Device-Protected Storage。
  2. App 侧保留校准向导界面与本地 `AudioTrack` 试听，通过 `HubWire v2` 驱动宿主开启采样、提交校准矩阵、回中与自检。
  3. `DeviceBridgeProvider` 改为直接查询/转发 `HubHost`（支持 App 冷启动无服务态响应外部调用）。
  4. 删除 `PodsService`、`BootReceiver`、`PopupController`，移除悬浮窗与前台服务权限及对应 UI 开关，更新 `README.md` 与 `docs/`。
- **真机验收**：
  - 强杀 App 后，动态头部追踪持续稳定且端到端延迟不劣化，摘下耳机自动释放追踪。
  - 系统设置、融合设备中心、MiSound 与 App 空间音频开关四端状态一致。
  - App 无常驻后台进程、无常驻前台通知；`dumpsys` 确认 App 不持有任何 L2CAP 通道；多次覆盖安装触发热重载无线程或监听器泄漏。

---

## 6. 已知限制与风险点
- **宿主热重载边界**：`com.android.bluetooth` 因持有 native A2DP 编码器钩子禁用热重载，涉及 `SpatialHost` 改动时需重启蓝牙进程生效；`com.xiaomi.bluetooth` 正常支持热重载。
- **直连 L2CAP 系统差异**：HyperOS 不同版本的 `com.xiaomi.bluetooth` 权限或 AirCore 混淆符号可能变化，Phase 0 取证需记录当前基线结果并保留失败降级日志。
- **对外桥接兼容**：`DeviceBridgeProvider` 仍托管于 App 包名下的 ContentProvider 供第三方应用调用，外部调用时会短暂拉起 App 进程执行一次 Binder 转发给 `HubHost`，调用结束后由系统自然回收。
