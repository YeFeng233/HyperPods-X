# 第三方应用接入

在 HyperPods-X 的「更多设置 → 系统集成 → 第三方应用接入」开启访问。此开关默认关闭。调用方需声明 `android.permission.BLUETOOTH_CONNECT` 并取得用户的「附近设备」授权。

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <uses-permission android:name="android.permission.BLUETOOTH_CONNECT" />
    <queries>
        <provider android:authorities="com.hyper.podsrx.bridge" />
    </queries>
</manifest>
```

通过 `ContentResolver.call()` 在工作线程请求 `content://com.hyper.podsrx.bridge`。响应是 `Bundle`，包含 `api_version`（`Int`，当前为 `1`）和 `status`（`String`）。权限不足时 Android 抛出 `SecurityException`。开关关闭时返回 `disabled`。

## 读取设备状态

调用 `get_state`，将 `arg` 和 `extras` 设为 `null`。`status` 为 `ok` 时，响应包含以下字段。

| 字段 | 类型 | 含义 |
| --- | --- | --- |
| `device_bound` | `Boolean` | HyperPods-X 已绑定设备 |
| `control_connected` | `Boolean` | 当前设备的 AACP 控制通道已连接 |
| `batteries` | `Bundle` | `left`、`right`、`case` 分别对应左右耳与充电盒，只包含有可用读数的部件 |
| `noise_mode` | `Int` | 耳机上报的聆听模式，未知时为 `0` |
| `available_noise_modes` | `IntArray` | 可请求的模式。设备尚未上报模式时为空 |
| `noise_busy` | `Boolean` | 正在处理降噪指令或读取耳机设置 |

每个电量部件的 `Bundle` 包含 `level`（`Int`，`0` 至 `100`）、`charging`（`Boolean`）和 `precise`（`Boolean`）。`precise=false` 表示估算值。耳机服务停止时，桥会尝试读取小米蓝牙宿主状态中心持有的同一设备电量。读数由模块的电量合并与过期策略维护。

## 切换聆听模式

调用 `set_noise_mode`，将模式编号以字符串放入 `arg`，`extras` 设为 `null`。

| `arg` | 模式 |
| --- | --- |
| `"1"` | 关闭 |
| `"2"` | 降噪 |
| `"3"` | 通透 |
| `"4"` | 自适应 |

| `status` | 含义 |
| --- | --- |
| `queued` | 请求已进入 AACP 指令队列。再次读取 `get_state` 以确认 `noise_mode` |
| `already_set` | 耳机上报的模式已是目标值 |
| `busy` | 降噪指令或状态回读正在进行，等待后重试 |
| `disconnected` | AACP 控制通道未连接 |
| `unavailable` | 耳机尚未上报模式，或目标模式当前不可选 |
| `invalid_mode` | 模式参数缺失或超出范围 |
| `disabled` | 用户尚未开启第三方应用接入 |

未定义的方法返回 `unknown_method`。

## Kotlin 调用示例

```kotlin
val bridge = Uri.parse("content://com.hyper.podsrx.bridge")
val resolver = context.contentResolver

val state = resolver.call(bridge, "get_state", null, null)
val leftLevel = state?.getBundle("batteries")?.getBundle("left")?.getInt("level")

val request = resolver.call(bridge, "set_noise_mode", "2", null)
val status = request?.getString("status")
```
