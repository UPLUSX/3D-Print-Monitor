#Requires -Version 5.1
<#
.SYNOPSIS
    构建 3D 打印监控 的 Windows 安装包（Inno Setup）。

.DESCRIPTION
    1) 用 dotnet publish 生成自包含的 win-x64 发布目录（dist\publish）；
    2) 用 Inno Setup 的 ISCC.exe 编译 installer\PrintMonitor.iss；
    3) 输出 dist\3D打印监控-Setup-<Version>.exe，并打印大小与 SHA256。

    需要：.NET 8 SDK、Inno Setup 6.3+ 或 7.x（含 ChineseSimplified.isl，官方安装包自带）。
    如果 ISCC 不在 PATH 或默认目录，用 -Iscc 指定路径。

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File installer\build.ps1
    powershell -ExecutionPolicy Bypass -File installer\build.ps1 -Version 1.0.1 -Iscc "C:\Program Files (x86)\Inno Setup 7\ISCC.exe"
    powershell -ExecutionPolicy Bypass -File installer\build.ps1 -SkipPublish   # 复用 dist\publish，只重打安装包
#>
param(
    [string]$Version = '1.0.0',
    [string]$Configuration = 'Release',
    [string]$Runtime = 'win-x64',
    [string]$Iscc = '',
    [switch]$SkipPublish
)

$ErrorActionPreference = 'Stop'

$repo = Split-Path -Parent $PSScriptRoot
$dist = Join-Path $repo 'dist'
$publishDir = Join-Path $dist 'publish'
New-Item -ItemType Directory -Force -Path $dist | Out-Null

if ($SkipPublish) {
    if (-not (Test-Path (Join-Path $publishDir 'PrintMonitor.App.exe'))) {
        throw "找不到已发布的程序：$publishDir\PrintMonitor.App.exe。去掉 -SkipPublish 重新发布。"
    }
    Write-Host "[1/2] 复用已有发布目录：$publishDir"
}
else {
    Write-Host "[1/2] dotnet publish（$Configuration / $Runtime / 自包含）..."
    if (Test-Path $publishDir) { Remove-Item $publishDir -Recurse -Force }
    $appProject = Join-Path $repo 'src\PrintMonitor.App\PrintMonitor.App.csproj'
    & dotnet publish $appProject -c $Configuration -r $Runtime --self-contained true -o $publishDir
    if ($LASTEXITCODE -ne 0) { throw "dotnet publish 失败（exit $LASTEXITCODE）。" }
}

if (-not $Iscc) {
    $candidates = @()
    $cmd = Get-Command 'ISCC.exe' -ErrorAction SilentlyContinue
    if ($cmd) { $candidates += $cmd.Source }
    $candidates += @(
        (Join-Path ${env:ProgramFiles(x86)} 'Inno Setup 7\ISCC.exe'),
        (Join-Path $env:ProgramFiles 'Inno Setup 7\ISCC.exe'),
        (Join-Path ${env:ProgramFiles(x86)} 'Inno Setup 6\ISCC.exe'),
        (Join-Path $env:ProgramFiles 'Inno Setup 6\ISCC.exe')
    )
    $Iscc = $candidates | Where-Object { $_ -and (Test-Path $_) } | Select-Object -First 1
    if (-not $Iscc) {
        throw '找不到 Inno Setup（ISCC.exe）。请安装 Inno Setup 6.3+ / 7.x，或用 -Iscc 指定 ISCC.exe 的路径。'
    }
}

if (-not (Test-Path (Join-Path $PSScriptRoot 'PrintMonitor.iss'))) {
    throw "找不到安装脚本：$PSScriptRoot\PrintMonitor.iss"
}

Write-Host "[2/2] Inno Setup 编译（$Iscc）..."
& $Iscc "/DMyAppVersion=$Version" (Join-Path $PSScriptRoot 'PrintMonitor.iss')
if ($LASTEXITCODE -ne 0) { throw "ISCC 编译失败（exit $LASTEXITCODE）。" }

$setup = Join-Path $dist "3D打印监控-Setup-$Version.exe"
if (-not (Test-Path $setup)) { throw "没有找到生成的安装包：$setup" }

$sizeMb = [math]::Round((Get-Item $setup).Length / 1MB, 1)
$hash = (Get-FileHash $setup -Algorithm SHA256).Hash
Write-Host ''
Write-Host "安装包：$setup"
Write-Host "大小：$sizeMb MB"
Write-Host "SHA256：$hash"
