; =====================================================================
;  3D 打印监控 · Inno Setup 安装包脚本
;  构建：installer\build.ps1（Inno Setup 6.3+ / 7，建议 7.x）
;  安装方式：按当前用户安装（无需管理员权限），默认装到
;            %LOCALAPPDATA%\Programs\3D 打印监控
;  系统要求：Windows 10 1607（build 14393）及以上，64 位
;            （.NET 8 自包含发布，不需要另装 .NET 运行时）
; =====================================================================

#ifndef MyAppVersion
  #define MyAppVersion "1.0.0"
#endif

#define MyAppName "3D 打印监控"
#define MyAppPublisher "PrintMonitor"
#define MyAppExeName "PrintMonitor.App.exe"
#define MyAppId "{{E22CC4A6-FF77-4D8B-B0DB-D212B4942343}"

[Setup]
; AppId 保持不变，后续版本即可覆盖升级（保留设置、任务历史与已读/提醒状态）。
AppId={#MyAppId}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppVerName={#MyAppName} {#MyAppVersion}
AppPublisher={#MyAppPublisher}
VersionInfoVersion={#MyAppVersion}.0
VersionInfoTextVersion={#MyAppVersion}
VersionInfoProductVersion={#MyAppVersion}
VersionInfoProductTextVersion={#MyAppVersion}
VersionInfoCompany={#MyAppPublisher}
VersionInfoDescription={#MyAppName} 安装程序
VersionInfoProductName={#MyAppName}

; 按当前用户安装：不弹 UAC，快捷方式/卸载项都写当前用户。
PrivilegesRequired=lowest
DefaultDirName={autopf}\{#MyAppName}
DefaultGroupName={#MyAppName}
DisableProgramGroupPage=yes
AllowNoIcons=no
UninstallDisplayName={#MyAppName}
UninstallDisplayIcon={app}\{#MyAppExeName}

; 仅支持 64 位；Windows 10 1607（.NET 8 支持的最低版本）及以上。
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0.14393

; 界面与图标
SetupIconFile=..\src\PrintMonitor.App\Assets\app.ico
WizardStyle=modern
SetupLogging=yes
OutputDir=..\dist
OutputBaseFilename=3D打印监控-Setup-{#MyAppVersion}
Compression=lzma2/max
SolidCompression=yes

; 升级/重装前由 [Code] 里的 KillRunningApp 结束旧进程（主窗口点关闭只是最小化到托盘，普通关闭关不掉）。
CloseApplications=no
RestartApplications=no

[Languages]
Name: "chinesesimplified"; MessagesFile: "compiler:Languages\ChineseSimplified.isl"

[Tasks]
Name: "desktopicon"; Description: "创建桌面快捷方式"; GroupDescription: "快捷方式："; Flags: checkedonce
Name: "startmenu"; Description: "创建开始菜单快捷方式（含卸载入口）"; GroupDescription: "快捷方式："; Flags: checkedonce
Name: "autostart"; Description: "开机自动启动（登录后最小化到托盘）"; GroupDescription: "启动选项："; Flags: unchecked

[Files]
Source: "..\dist\publish\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
; 桌面快捷方式沿用「3D打印监控」这个名字：装完后会替换掉旧的手动部署快捷方式。
Name: "{autodesktop}\3D打印监控"; Filename: "{app}\{#MyAppExeName}"; WorkingDir: "{app}"; IconFilename: "{app}\{#MyAppExeName}"; Comment: "{#MyAppName}"; Tasks: desktopicon
Name: "{group}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; WorkingDir: "{app}"; IconFilename: "{app}\{#MyAppExeName}"; Comment: "{#MyAppName}"; Tasks: startmenu
Name: "{group}\卸载 {#MyAppName}"; Filename: "{uninstallexe}"; Tasks: startmenu

[Registry]
; 与程序里「设置 → 开机自动启动」写的是同一个值：HKCU\...\Run\PrintMonitor = "<exe>" --minimized
Root: HKCU; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; ValueType: string; ValueName: "PrintMonitor"; ValueData: """{app}\{#MyAppExeName}"" --minimized"; Flags: uninsdeletevalue; Tasks: autostart

[Run]
Filename: "{app}\{#MyAppExeName}"; Description: "运行 {#MyAppName}"; WorkingDir: "{app}"; Flags: nowait postinstall skipifsilent

[UninstallDelete]
; 安装目录本身由卸载程序清理；用户数据（%APPDATA%\PrintMonitor、%LOCALAPPDATA%\PrintMonitor）
; 默认保留，卸载时单独询问是否删除。

[Code]
const
  RunKey = 'Software\Microsoft\Windows\CurrentVersion\Run';
  RunValueName = 'PrintMonitor';

function KillRunningApp(): Boolean;
var
  ResultCode: Integer;
begin
  // 本程序点右上角关闭只是最小化到托盘，普通关闭消息关不掉，直接结束进程。
  // 没在运行时 taskkill 返回 128，忽略即可。
  Exec(ExpandConstant('{sys}\taskkill.exe'), '/IM {#MyAppExeName} /F', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
  Sleep(500);
  Result := True;
end;

// 旧版（手动部署或旧安装）是否已经开了开机自启：HKCU Run 里有指向 PrintMonitor.App.exe 的值。
function AutostartExisting(): Boolean;
var
  Existing: String;
begin
  Result := False;
  if RegQueryStringValue(HKCU, RunKey, RunValueName, Existing) then
    Result := Pos('PrintMonitor.App.exe', Existing) > 0;
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  KillRunningApp();
  Result := '';
end;

procedure CurPageChanged(CurPageID: Integer);
var
  I: Integer;
  Found: Boolean;
begin
  if CurPageID = wpSelectTasks then
  begin
    // 任务列表里带分组标题（「快捷方式：」「启动选项：」），所以按文字找「开机自动启动」那一项，
    // 不写死索引。旧版已经开着开机自启时默认勾上，升级不丢这个设置。
    if AutostartExisting() then
    begin
      Found := False;
      for I := 0 to WizardForm.TasksList.Items.Count - 1 do
      begin
        if (not Found) and (Pos('开机自动启动', WizardForm.TasksList.Items[I]) > 0) then
        begin
          WizardForm.TasksList.Checked[I] := True;
          Found := True;
        end;
      end;
    end;
  end;
end;

procedure CurStepChanged(CurStep: TSetupStep);
var
  Existing: String;
  NewValue: String;
begin
  if CurStep = ssPostInstall then
  begin
    // 从手动部署版 / 旧安装升级：处理旧的自启项，避免下次登录还去启动旧目录里的 exe。
    if RegQueryStringValue(HKCU, RunKey, RunValueName, Existing) then
    begin
      if Pos('PrintMonitor.App.exe', Existing) > 0 then
      begin
        if WizardIsTaskSelected('autostart') then
        begin
          // 勾了开机自启：[Registry] 已写入新路径；这里只兜底静默/升级场景。
          NewValue := '"' + ExpandConstant('{app}\{#MyAppExeName}') + '" --minimized';
          if CompareText(Existing, NewValue) <> 0 then
            RegWriteStringValue(HKCU, RunKey, RunValueName, NewValue);
        end
        else
        begin
          // 没勾开机自启：删掉旧版留下的自启项（交互式默认会按旧状态勾上，取消勾选即关闭）。
          RegDeleteValue(HKCU, RunKey, RunValueName);
        end;
      end;
    end;
  end;
end;

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
begin
  if CurUninstallStep = usUninstall then
  begin
    KillRunningApp();
    // 程序里自己开启的开机自启也要清掉，否则卸载后登录还会去找已删除的 exe。
    RegDeleteValue(HKCU, 'Software\Microsoft\Windows\CurrentVersion\Run', 'PrintMonitor');
  end
  else if CurUninstallStep = usPostUninstall then
  begin
    // 静默卸载（/S）时 SuppressibleMsgBox 直接返回默认值「否」：保留用户数据。
    if SuppressibleMsgBox(
      '是否同时删除本机的设置、任务历史和运行日志？' + #13#10 +
      '选择「否」将保留这些数据，以后重新安装还能接着用。',
      mbConfirmation, MB_YESNO or MB_DEFBUTTON2, IDNO) = IDYES then
    begin
      DelTree(ExpandConstant('{userappdata}\PrintMonitor'), True, True, True);
      DelTree(ExpandConstant('{localappdata}\PrintMonitor'), True, True, True);
    end;
  end;
end;
