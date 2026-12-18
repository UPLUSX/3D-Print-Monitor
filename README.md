# 3D 打印监控（3D-Print-Monitor）

一个只读的局域网 3D 打印机监控工具：实时显示拓竹（Bambu Lab）、创想（Creality）、快造（Snapmaker）打印机的状态、进度与任务历史，异常时通过系统通知和提示音提醒。

同时提供 **Windows 桌面版（C# / WPF）** 与 **Android 版（Kotlin / Jetpack Compose / Material 3）**，并支持同局域网内 PC 与 Android 之间的同步配对：Android 可以复用 PC 已保存的访问码、同步设备与打印状态，双端已读/确认提醒实时一致；PC 不在线时 Android 自动回退为直连打印机。

> **只读承诺**：程序只订阅/查询打印机状态，绝不发送开始、暂停、取消、控温等任何控制指令。

## 功能特性

### 监控与提醒
- **三品牌协议支持**
  - 拓竹 Bambu Lab：MQTT over TLS（默认端口 8883，用户名 `bblp`，密码为打印机访问码）
  - 创想 Creality：WebSocket（默认端口 9999）+ 应用层心跳
  - 快造 Snapmaker：Moonraker WebSocket / HTTP（默认端口 7125）
- 归一化状态机：`Idle / Preparing / Printing / Paused / Finished / Failed / Cancelled / Offline`，两次确认防抖、漏报兜底、跨重启收敛（“未记录结束”）。
- **异常中心**：离线 / 打印失败 / 任务取消集中展示；点击条目即标为已读并移除，支持全部已读、已恢复标记。
- **提醒**：打印完成 / 失败 / 取消 / 离线 / 测试提醒；提示音次数可选 **1 次 / 3 次 / 无限循环**（在“知道了”或划掉通知后停止）。
- **任务历史与状态时间线**：记录每个任务的开始、结束、结果、进度；跟踪每次状态变化及上一状态停留时长。

### 设备管理
- SSDP 多播发现、局域网端口扫描、ARP/MAC 解析、厂商序列号补全，结果自动合并去重。
- 支持扫描添加与手动添加；支持改名、删除（带确认）。
- Android 10+ 多数机型无法读取 ARP 表，MAC 解析失败时可手动填写；拓竹访问码在 Android 上需手动输入（或由 PC 同步）。

### 界面
- **Windows**：WPF 自绘界面，Apple HIG 风格；标题 + 整体状态胶囊、异常列表、设备卡片与检查器（任务 / 历史 / 时间线）、底部运行日志；支持浅色 / 深色 / 跟随系统主题、动态取色、托盘运行。
- **Android**：Material 3 + 动态取色（Android 12+），底部导航（设备 / 异常 / 设置）、设备详情分段、设置页；支持浅色 / 深色 / 跟随系统；前台服务 + 系统通知；开机自启（受系统限制）。
- 模拟模式（`--sim`）可在无打印机时演示全部界面与提醒流程。

### PC ↔ Android 局域网同步
详见协议文档 [`docs/lan-sync-protocol.md`](docs/lan-sync-protocol.md)。
- 安卓端“连接电脑”输入 PC 的局域网 IP（默认端口 `8765`），PC 弹出配对确认窗，点击允许后完成配对。
- PC 同步：设备清单、打印状态、拓竹访问码、警报与已读状态。
- **双端已读**：任一端确认已读，两端移除警报并停止提示音。
- **回退直连**：PC 不可用（连续心跳失败 / 断开）时，安卓自动切回直连监控；PC 恢复后切回同步模式。
- 仅监听 / 接受私有 IPv4 网段（`10/8`、`172.16/12`、`192.168/16`），默认开启；可在 PC 设置页关闭。

## 支持的打印机与访问码

| 品牌 | 协议 | 默认端口 | 凭证 |
|---|---|---|---|
| 拓竹 Bambu Lab | MQTT（TLS） | 8883 | 打印机访问码；PC 端可自动读取 Bambu Studio 配置，Android 端手动输入或由 PC 同步 |
| 创想 Creality | WebSocket（明文，局域网） | 9999 | 无 |
| 快造 Snapmaker | Moonraker WebSocket / HTTP | 7125 | 无（默认） |

> 各品牌固件协议可能随版本变化；若发现不兼容请附上脱敏后的日志与固件版本提 issue。

## 仓库结构

```
.
├── src/                          Windows 桌面版（.NET 8）
│   ├── PrintMonitor.Contracts/   跨模块契约
│   ├── PrintMonitor.Adapters/    三品牌协议适配器与只读守卫
│   ├── PrintMonitor.Discovery/   SSDP / 端口扫描 / ARP / 配置解析
│   ├── PrintMonitor.Monitoring/  状态机、监控总控、通知聚合
│   ├── PrintMonitor.Storage/     JSON 存储与 DPAPI 凭证
│   ├── PrintMonitor.Sync/        局域网同步服务（Kestrel HTTP + WebSocket）
│   └── PrintMonitor.App/         WPF 应用与界面
├── tests/                        Windows 端单元测试
├── android/                      Android 版（Kotlin 2.0 / Compose / Material 3）
│   ├── app/src/main/java/com/printmonitor/
│   │   ├── model/                数据模型与接口契约
│   │   ├── adapters/             三品牌协议适配器
│   │   ├── discovery/            设备发现
│   │   ├── storage/              JSON 存储与 Keystore 凭证
│   │   ├── monitor/              状态机、监控服务、通知
│   │   ├── sync/                 PC 同步客户端与模式切换
│   │   └── ui/                   Compose 界面
│   └── sign-release.ps1          Android 正式签名构建脚本
├── installer/                    Windows 安装包脚本（Inno Setup）
├── docs/lan-sync-protocol.md     局域网同步协议规范 v1.1
├── tools/PrintMonitor.ProbeCli/  协议探测命令行工具
└── LICENSE                       MIT
```

## 快速开始

### 下载安装包
前往本仓库的 **[Releases](https://github.com/UPLUSX/3D-Print-Monitor/releases)** 页面下载（二进制不提交进 git）：
- Windows：`3D-Print-Monitor-Setup-<版本>.exe`（仓库本地构建产物名为 `3D打印监控-Setup-<版本>.exe`；自包含 .NET 8 运行时，Windows 10 1607+ x64，未签名）
- Android：`PrintMonitor-release-signed.apk`（Android 8.0+，`minSdk 26`，发布密钥签名）

### 从源码构建 Windows 版
需要 [.NET 8 SDK](https://dotnet.microsoft.com/download/dotnet/8.0) 与 Windows 10/11 x64。

```powershell
dotnet build PrintMonitor.sln -c Release
dotnet test  PrintMonitor.sln -c Release

# 运行（开发模式）
dotnet run --project src\PrintMonitor.App -c Release

# 生成 Windows 安装包（另需 Inno Setup 6.3+ 或 7.x）
powershell -ExecutionPolicy Bypass -File installer\build.ps1 -Version 1.0.1
# 若 ISCC.exe 不在默认路径：
powershell -ExecutionPolicy Bypass -File installer\build.ps1 -Version 1.0.1 -Iscc "C:\Program Files\Inno Setup 7\ISCC.exe"
```

产物：`dist\publish\`（自包含发布目录）与 `dist\3D打印监控-Setup-<版本>.exe`。

### 从源码构建 Android 版
需要 JDK 17+、Android SDK（`platforms;android-35`、`build-tools;35.0.0`）、Gradle 8.x（推荐直接使用最新版 Android Studio 打开 `android/` 目录）。

```powershell
cd android
$env:JAVA_HOME = "<你的 JDK 17+ 路径>"

# 调试包
gradle :app:assembleDebug
# 产物：app\build\outputs\apk\debug\app-debug.apk

# 正式签名包：先设置环境变量，再运行脚本（密码不会写入任何文件）
$env:PM_KEYSTORE_PATH     = "C:\secure\your-release.jks"
$env:PM_KEYSTORE_PASSWORD = "<keystore 密码>"
.\sign-release.ps1
# 产物：app\build\outputs\apk\release\app-release.apk
```

签名配置见 `android/app/build.gradle.kts`：仅在设置了 `PM_KEYSTORE_PATH` / `PM_KEYSTORE_PASSWORD` 时启用，alias 默认 `printmonitor`。**请妥善保管自己的 keystore 与密码**，丢失后将无法覆盖升级已安装的版本。

> 已知问题：当前工程使用 AGP 8.7.3，在较新的 Gradle / JDK 组合下 `lintVital*` 任务可能因 Lint 工具链不兼容而失败。`sign-release.ps1` 已默认对 release 构建跳过这些 Lint 任务（`-x lintVitalAnalyzeRelease -x lintVitalRelease -x lintVitalReportRelease -x lintRelease`）；升级 AGP 后建议移除这些排除项、恢复 Lint 检查。

### 运行单元测试
```powershell
# Windows / 同步服务
dotnet test PrintMonitor.sln -c Release

# Android（JVM 单元测试）
cd android
gradle :app:testDebugUnitTest
```

## 使用说明

### Windows
1. 启动 `PrintMonitor.App.exe`。首次启动可点击 **扫描添加** 自动发现局域网打印机，或手动添加（选择品牌、填写 IP、端口；拓竹需填写访问码）。
2. 设置页可配置：主题（浅色/深色/跟随系统）、提示音开关与循环次数、开机自启、局域网同步开关与端口（默认 8765）。
3. 关闭主窗口默认最小化到系统托盘继续监控。

### Android
1. 安装 APK，首次打开授予通知权限。
2. 直连模式：在“添加设备”中扫描/手动添加打印机；拓竹访问码需手动输入。
3. 同步模式：在“设置 → 局域网同步 → 连接电脑”中填写 PC 的局域网 IP 与端口（默认 8765），在 PC 端弹出的配对确认窗点击“允许”。配对成功后设备、状态、访问码与警报自动同步，无需再填写拓竹访问码。
4. **后台常驻**：首次启动会弹出引导，按步骤开启「允许通知 → 忽略电池优化 → 允许自启动/后台运行 → 保持监控服务运行」；之后可在「设置 → 后台常驻 → 查看引导」或主页顶部横幅重新打开。提示音由应用自行通过**闹钟音量**播放（不依赖通知渠道或通知权限），锁屏/静音模式下也能响铃；若仍无声，请检查系统闹钟音量与勿扰模式。
5. **PC 同步模式的任务完成提醒**：PC 端同步的警报只含离线/失败/取消/恢复；手机端根据设备状态从打印中变为 `Finished` 的边沿在本地触发“打印完成”通知与提示音（首次打开时已处于完成状态的设备不会误响）。

## 隐私与安全
- **不联网上传**：不向任何云端服务发送数据；所有设备与状态数据仅保存在本机（以及局域网内已配对的 PC ↔ Android）。
- **凭证保护**：Windows 使用 DPAPI（当前用户）加密访问码与同步令牌；Android 使用 Android Keystore 的 AES-256-GCM 加密访问码、同步令牌与配对会话。凭证不写入明文文件、日志、URL 或错误消息。
- **局域网同步**：默认仅监听与接受私有 IPv4 来源；使用配对后下发的 Bearer 令牌鉴权。协议本身为局域网明文 HTTP/WebSocket（无 TLS），请仅在可信局域网使用，不要把端口暴露到公网。
- **只读**：适配器层设有只读白名单，不会向打印机发送控制命令。
- **公开仓库数据**：仓库中的示例设备序列号、IP、MAC 均为脱敏后的合成数据；真实抓包与个人配置不包含在仓库中。

## 已知限制
- **未做真机全量端到端验证**：PC ↔ Android 同步、各品牌真实打印机与 Android 真机功能仍建议按自身环境实际验证。
- **后台提醒依赖进程存活**：Android 没有绝对可靠的后台保活；未设置后台常驻或被系统强制清理时，任务完成提醒可能延迟到下次打开 App。请完成应用内的「后台常驻」引导（通知权限、忽略电池优化、自启动/后台运行），并把提示音对应的闹钟音量调高。
- **Android 10+ ARP 限制**：多数机型无法读取 ARP 表，自动获取 MAC 可能失败，需要手动填写 MAC（不填时无法作为设备主键）。
- **Android 15 开机自启**：从 `BOOT_COMPLETED` 启动 `dataSync` 前台服务受系统限制，可能需要手动打开一次 App。
- **拓竹云模式 / 关闭局域网访问的机器**：无法通过 8883 局域网直连，发现与监控会受限。
- **Windows 安装包未做代码签名**：首次运行可能出现 SmartScreen 提示；正式分发建议购买公共代码签名证书签名。
- **Android 正式签名**：仓库不包含发布密钥；自行构建 release 包请使用自己的 keystore，或直接使用 Releases 中的签名包升级。

## 贡献
欢迎提交 issue / PR。请勿在 issue、日志或截图中附带真实访问码、序列号、MAC 或家庭局域网地址；贡献代码默认以 MIT 许可证发布。

## 许可证
本项目基于 [MIT License](LICENSE) 开源。
