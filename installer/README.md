# 3D 打印监控 · 安装包

用 [Inno Setup](https://jrsoftware.org/isinfo.php) 把自包含发布目录打包成单文件安装程序 `3D打印监控-Setup-<版本>.exe`。

## 构建

环境要求：

- .NET 8 SDK
- Inno Setup 6.3+ 或 7.x（官方安装包自带 `Languages\ChineseSimplified.isl`；`ISCC.exe` 在 PATH 或默认安装目录）
- 目标运行时 `win-x64`（自包含，安装后无需另装 .NET）

```powershell
# 在仓库根目录执行
powershell -ExecutionPolicy Bypass -File installer\build.ps1 -Version 1.0.1
```

可选参数：

- `-Version 1.0.1`：安装包版本号（默认 `1.0.0`，同时写入 exe 版本信息和文件名）
- `-Iscc "C:\路径\ISCC.exe"`：手动指定 Inno Setup 编译器
- `-SkipPublish`：跳过 `dotnet publish`，复用 `dist\publish`，只重打安装包

产物：

- `dist\publish\`：自包含发布目录（安装包的内容来源）
- `dist\3D打印监控-Setup-<版本>.exe`：最终安装包

> 版本号目前有两处：`src\PrintMonitor.App\PrintMonitor.App.csproj` 的 `<Version>`（程序内「关于」显示）
> 与上面的 `-Version`（安装包）。发版时建议一起改。

## 安装行为

- **按当前用户安装**：不弹 UAC，默认装到 `%LOCALAPPDATA%\Programs\3D 打印监控`，可在向导里改目录。
- **系统要求**：Windows 10 1607（build 14393）及以上，64 位。安装包内嵌 .NET 8 运行时，不需要预装 .NET。
- **快捷方式**：
  - 桌面：`3D打印监控`（沿用旧名，装完会替换掉之前手动部署的快捷方式）
  - 开始菜单：`3D 打印监控` 文件夹（含 `卸载 3D 打印监控`）
- **可选任务**（向导「选择附加任务」页）：
  - 创建桌面快捷方式（默认勾选）
  - 创建开始菜单快捷方式（默认勾选）
  - 开机自动启动（默认不勾选；写 `HKCU\Software\Microsoft\Windows\CurrentVersion\Run\PrintMonitor = "<exe>" --minimized`，与程序设置里的开关是同一个值）
    - 如果旧版（手动部署或旧安装）已经开着开机自启，交互安装时这一项会**自动勾上**，不会悄悄丢掉；
      取消勾选则会在安装完成后删掉旧的自启项。
    - 静默安装（不指定 `/TASKS`）在干净机器上不会开启自启；若检测到旧版已开自启，会把旧值改到新安装目录（保留设置）。
- **安装/升级前**：会结束正在运行的 `PrintMonitor.App.exe`（程序点关闭只是最小化到托盘，普通关闭关不掉），然后覆盖安装；同一 `AppId`，设置、任务历史、异常已读状态保留。
  - 从旧的手动部署版升级时，桌面快捷方式（同名 `3D打印监控`）会被替换为指向安装目录；旧的 `HKCU\...\Run\PrintMonitor` 也会改到新安装目录（或按任务选择删除）。
  - 旧的手动部署目录（如 `%LOCALAPPDATA%\PrintMonitor\app`）不会被自动删除，确认新版运行正常后可自行删除。
- **卸载**：结束进程 → 删除快捷方式、开机自启、卸载项与安装目录 → 询问是否同时删除用户数据：
  - `%APPDATA%\PrintMonitor`（设置、设备数据、任务历史、运行日志）
  - `%LOCALAPPDATA%\PrintMonitor`（提示音缓存、旧版备份）
  - 静默卸载（`/VERYSILENT`）默认**保留**用户数据；重新安装后继续使用。

## 静默安装（批量部署用）

```powershell
# 安装（默认任务：桌面 + 开始菜单，不开机自启）
3D打印监控-Setup-1.0.0.exe /VERYSILENT /SUPPRESSMSGBOXES /NORESTART

# 指定任务（桌面 + 开始菜单 + 开机自启）
3D打印监控-Setup-1.0.0.exe /VERYSILENT /SUPPRESSMSGBOXES /NORESTART /TASKS="desktopicon,startmenu,autostart"

# 静默卸载（保留用户数据）
& "$env:LOCALAPPDATA\Programs\3D 打印监控\unins000.exe" /VERYSILENT /SUPPRESSMSGBOXES /NORESTART
```

## 目录说明

```
installer/
  PrintMonitor.iss   Inno Setup 脚本（安装/卸载逻辑、快捷方式、注册表、用户数据清理询问）
  build.ps1          发布 + 编译安装包
  README.md          本文件
```

## Windows 10 兼容性说明

- 程序是 .NET 8 自包含 `win-x64` 发布；.NET 8 支持 Windows 10 1607 及以上，安装包 `MinVersion=10.0.14393` 与此一致。
- 界面在 Windows 11 上用到的 DWM 效果（Mica 背板、原生标题栏配色、窗口圆角）只在支持的系统上启用：
  - Mica 仅 Win11 22H2（build 22621）以上尝试；
  - 其余 DWM 调用失败会被静默忽略（不影响启动与使用），Win10 1809+ 仍可跟随深色标题栏，更老的 Win10 标题栏保持系统默认色。
- 目前只在 Windows 11（26100）上实测安装/升级/卸载与界面；Windows 10 未实机验证，如遇到问题请带上 `%APPDATA%\PrintMonitor\runtime.log` 反馈。
