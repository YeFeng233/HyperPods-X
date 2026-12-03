# AAC-ELD 与 Dolby 空间音频

HyperPods-X 在 HyperOS 4 的 `com.android.bluetooth` 进程内为已绑定的 AirPods 协商 AAC-ELD。播放链路接收 48 kHz 双声道 PCM，启用空间音频时经 Dolby Audio Effect HAL 渲染，再用系统 FDK AAC 编码为 AAC-ELD。蓝牙音轨采用每声道 480 采样点的帧，目标码率为 265 kbit/s。

## 使用

在 LSPosed 为 HyperPods-X 启用「蓝牙」(`com.android.bluetooth`) 和「小米蓝牙」(`com.xiaomi.bluetooth`) 作用域。关闭再打开系统蓝牙，连接已绑定的 AirPods，在「音频与路径 → 空间音频」切换模式。

| 模式 | 行为 |
| --- | --- |
| 关闭 | AAC-ELD 编码器直接接收 PCM，停止姿态订阅 |
| 固定 | Dolby 渲染固定声场，使用正视姿态 |
| 头部追踪 | 订阅 AACP `devmotion6`，将校准后的旋转矢量提交给 Dolby HAL |

首次启用头部追踪前，依次完成右转、抬头和右倾的三轴校准。已有校准按设备、型号和固件读取。正视手机并点击「回中」可重置声场前方。断开耳机、切换媒体输出、进入通话或姿态超时后，头部追踪结束。

## 验证

在小米 17 Pro Max、HyperOS `OS4.0.8.0.XPBCNXM` 和 AirPods 5（`A3441`）上，CodecInjector 1.0.5 的独立模块已验证 Dolby HAL 实例化、AAC-ELD 播放和固定空间化。关闭其 Dolby 渲染后，AirPods 5 的 AAC-ELD 抓包得到 23,000 个连续、可解码的音频帧。系统 Spatializer 在该 AAC-ELD 路由上的双声道测试未启用。

HyperPods-X v0.6.0 的动态头部追踪已在真机上确认正常生效。其他验收项包括蓝牙协商、关闭模式下的连续播放、固定模式处理音频帧和模式持久化。

日志标签为 `HyperPods-Audio`，可用 `aeld_encoder_init`、`dolby_started`、`first_frame` 和 `stats` 确认音频链路。App 诊断显示当前编码、渲染状态和姿态状态。

小米 15 Pro（HyperOS `OS4.0.4.0.XOBCNXM`）搭配 AirPods Pro 3 已实测 AAC-ELD 协商与播放、Dolby 空间音频。MiSound 开关和 AirCore 控制通道的结果见[真机测试记录](TEST-REPORT.md#小米-15-pro-音频与蓝牙适配)。

## 蓝牙栈兼容性

蓝牙 APEX 按 `libbluetooth_jni.so` 的 GNU Build ID 匹配。以下版本共用同一套 A2DP 私有 ABI 适配：

| 机型 | HyperOS 版本 | GNU Build ID |
| --- | --- | --- |
| 小米 17 Pro Max | `OS4.0.8.0.XPBCNXM` | `d490075ee85a305647d1f6acf70d7e40` |
| 小米 15 Pro | `OS4.0.4.0.XOBCNXM` | `a0f18600b1e888b9c2ac982ffe119d42` |

## 已知限制

- 未匹配的 Build ID 使用系统默认编码路径。
- Dolby 接收的是蓝牙编码前的双声道 PCM。原始多声道音轨已在上游混音，通话与 LE Audio 使用各自的系统路径。
- 头部追踪需要 AirPods 提供姿态数据及有效的三轴校准。试听可核对转头方向、回中和摘耳后的清理行为。
