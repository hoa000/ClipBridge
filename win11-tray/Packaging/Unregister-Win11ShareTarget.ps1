$ErrorActionPreference = "SilentlyContinue"

$existing = Get-AppxPackage -Name "ClipBridge.Win11"
if ($existing) {
    Remove-AppxPackage -Package $existing.PackageFullName
    Write-Host "已卸载 Win11 原生共享目标 ClipBridge.Win11" -ForegroundColor Green
}

$lnkPath = Join-Path $env:APPDATA "Microsoft\Windows\SendTo\发送到 OPPO Find X8 (ClipBridge).lnk"
if (Test-Path $lnkPath) {
    Remove-Item $lnkPath -Force
    Write-Host "已移除「发送到」快捷方式" -ForegroundColor Green
}

Remove-Item -Path "HKCU:\Software\Classes\*\shell\ClipBridgeSendToPhone" -Recurse -Force
Write-Host "已移除资源管理器右键菜单项" -ForegroundColor Green
