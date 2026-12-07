# miuix 与 iOS 双界面规范与构建指南

HyperPods-X 提供两套原生级别的界面呈现：深度契合 HyperOS 视觉语言的 **miuix** 主题，以及基于 Glasmio 实现的精致 **iOS** 玻璃拟态主题。

---

## 1. 界面切换与状态共享

- **无缝切换**：在任一风格下的“更多设置 → 外观 → UI 风格”中均可即时切换，设置立刻生效并持久化存储，应用重启后自动保持当前偏好。
- **配置与数据集中管理**：两套主题完全解耦于具体的布局渲染，页面路由、控制项顺序、设备能力过滤等均统一在 `ui/SettingsCatalog.kt` 中维护。
- **状态无缝互通**：两套主题共用底层 `DeviceRepository` 与 `HubClient`（直连系统宿主 `HubHost`），无论通过哪个界面修改降噪、EQ 或进行空间音频校准，耳机状态均实时同步。

---

## 2. 构建依赖准备

iOS 主题引入了开源玻璃拟态库 [Glasmio](https://github.com/NEORUAA/Glasmio) 与 SF Pro 字体。Glasmio 采用 Composite Build 形式引入源码进行编译。

### 2.1 环境准备
- **编译工具**：JDK 21、Android SDK Platform 37.0、37.1 和 37.2、NDK 27.1.12297006、CMake 3.22.1
- **源码与字体**：构建默认使用同级 `../Glasmio` 工作区。在项目根目录运行以下命令，目录缺失时会克隆 Glasmio 的默认分支，并下载、校验 SF Pro 字体：
  ```bash
  python scripts/prepare-ui.py --fonts
  ```

已有工作区会保留当前分支和本地修改。CI 和发布构建都从默认分支检出源码，准备步骤会打印实际提交号。自定义路径可写入 `local.properties` 的 `glasmio.sourceDir`（Windows 建议使用正斜杠），也可分别向准备脚本传入 `--source-dir <路径>`、向 Gradle 传入 `-Pglasmio.sourceDir=<路径>`。

miuix 使用 GitHub Packages 发布的 `0.9.5-593e74a4-SNAPSHOT`。在用户级 `~/.gradle/gradle.properties` 设置 GitHub 用户名 `gpr.user` 和具有 `read:packages` 权限的个人访问令牌（classic）`gpr.key`，也可使用 `GITHUB_ACTOR` 和 `GITHUB_TOKEN` 环境变量。已在 Maven Local 准备同版本构件的开发者可直接构建。

### 2.2 字体校验说明
`--fonts` 脚本会自动从开源镜像下载并校验 SF Pro 常规与斜体字体：

| 字体文件 | SHA-256 校验和 |
| --- | --- |
| `SF-Pro.ttf` | `7270e1593be7b88597d8ab302e4d156a33084c85b8161e042ff6510cdaf10e10` |
| `SF-Pro-Italic.ttf` | `9c80b0d5ec685fc6408c40f8698f7c5f6f8115be3981a5c23e00f11726b20c5f` |

不提供 SF Pro 时，iOS 风格使用系统字体排版，Glasmio 仍通过 SFCompose 绘制图标。

### 2.3 常用构建命令
```bash
# 执行完整测试与设备预览包构建
./gradlew :app:testDebugUnitTest :core:protocol:test :app:lintDebug :app:assembleDeviceTest
```
> **Windows 环境提示**：若工作区路径包含非 ASCII 字符，CMake 可能报告路径异常。可运行 `scripts/build-windows.ps1`，脚本会自动创建临时盘符映射并执行编译。

---

## 3. 设计规范细节

- **miuix 风格**：遵循 [Miuix UI 指南](MIUIX-UI-GUIDELINES.md)。使用 HyperOS 4 玻璃顶栏、下拉菜单和对话框。关于页沿用 miuix demo 的动态渐变、滚动标题及半透明信息卡。
- **iOS 风格**：采用 Glasmio 的毛玻璃背景渲染、动态卡片组与 SF Pro 字型排版，自适应滑条支持 0～100 连续拖动微调。设置长列表滚动时显示侧边滚动条，可拖动滑块快速定位。
- **控制指令安全**：两套主题复用同一套串行命令队列、即时视觉反馈与超时自动回退机制，确保在弱网或蓝牙干扰时不出现界面状态卡死。
