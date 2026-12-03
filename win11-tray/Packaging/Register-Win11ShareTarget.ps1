<#
.SYNOPSIS
    将 ClipBridge 注册到 Windows 11 原生「共享」弹窗（Share Target）与资源管理器「发送到」菜单。
    首次运行如需导入本地自签证书到 TrustedPeople，会自动弹出一次 UAC 管理员确认；此后日常运行无需管理员权限。
#>
$ErrorActionPreference = "Stop"

$pkgDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$winTrayDir = Split-Path -Parent $pkgDir
$publishDir = Join-Path $winTrayDir "bin\Release\net8.0-windows10.0.19041.0\win-x64\publish"
$exePath = Join-Path $publishDir "ClipBridge.Win.exe"

if (-not (Test-Path $exePath)) {
    throw "未找到 $exePath，请先执行 dotnet publish。"
}

# 1. 创建资源管理器「发送到」快捷方式（支持多选文件一次性批量发送）
$sendToDir = Join-Path $env:APPDATA "Microsoft\Windows\SendTo"
$lnkPath = Join-Path $sendToDir "发送到 OPPO Find X8 (ClipBridge).lnk"
$wsh = New-Object -ComObject WScript.Shell
$shortcut = $wsh.CreateShortcut($lnkPath)
$shortcut.TargetPath = $exePath
$shortcut.Arguments = "--send"
$shortcut.IconLocation = "$exePath,0"
$shortcut.WorkingDirectory = $publishDir
$shortcut.Save()
Write-Host "[1/4] 已创建资源管理器「发送到」快捷方式：$lnkPath" -ForegroundColor Green

# 2. 查找 Windows SDK 打包工具
$kitBin = "C:\Program Files (x86)\Windows Kits\10\bin"
$makeAppx = Get-ChildItem $kitBin -Filter "makeappx.exe" -Recurse -ErrorAction SilentlyContinue | Select-Object -Last 1 -ExpandProperty FullName
$signTool = Get-ChildItem $kitBin -Filter "signtool.exe" -Recurse -ErrorAction SilentlyContinue | Select-Object -Last 1 -ExpandProperty FullName
if (-not $makeAppx -or -not $signTool) {
    throw "未找到 Windows SDK 的 makeappx.exe 或 signtool.exe。"
}

# 3. 打包稀疏包 ClipBridge.Sparse.msix
$stageDir = Join-Path $env:TEMP "ClipBridgeSparseStage"
if (Test-Path $stageDir) { Remove-Item $stageDir -Recurse -Force }
New-Item -ItemType Directory -Force -Path $stageDir | Out-Null
Copy-Item (Join-Path $pkgDir "AppxManifest.xml") $stageDir
Copy-Item (Join-Path $pkgDir "Assets") $stageDir -Recurse

$msixPath = Join-Path $pkgDir "ClipBridge.Sparse.msix"
& $makeAppx pack /d $stageDir /p $msixPath /nv /o | Out-Null
Remove-Item $stageDir -Recurse -Force
Write-Host "[2/4] 已生成稀疏包：$msixPath" -ForegroundColor Green

# 4. 生成或复用本机自签代码签名证书并签名
$subject = "CN=ClipBridgeLocal"
$cert = Get-ChildItem Cert:\CurrentUser\My | Where-Object { $_.Subject -eq $subject -and $_.HasPrivateKey } | Select-Object -First 1
if (-not $cert) {
    $cert = New-SelfSignedCertificate -Type Custom -Subject $subject -KeyUsage DigitalSignature `
        -FriendlyName "ClipBridge Local Share Target" -CertStoreLocation "Cert:\CurrentUser\My" `
        -TextExtension @("2.5.29.37={text}1.3.6.1.5.5.7.3.3", "2.5.29.19={text}")
}

$cerPath = Join-Path $pkgDir "ClipBridgeLocal.cer"
Export-Certificate -Cert $cert -FilePath $cerPath -Force | Out-Null

# 检查证书是否已被本机 TrustedPeople 信任，若未信任则提权导入一次
$trusted = Get-ChildItem Cert:\LocalMachine\TrustedPeople -ErrorAction SilentlyContinue | Where-Object { $_.Thumbprint -eq $cert.Thumbprint }
if (-not $trusted) {
    Write-Host "[3/4] 首次注册需要导入本机自签证书到 TrustedPeople（即将请求管理员确认）..." -ForegroundColor Yellow
    $cmd = "Import-Certificate -FilePath '$cerPath' -CertStoreLocation Cert:\LocalMachine\TrustedPeople | Out-Null"
    $proc = Start-Process powershell -Verb RunAs -ArgumentList "-NoProfile -ExecutionPolicy Bypass -Command `"$cmd`"" -Wait -PassThru
    if ($proc.ExitCode -ne 0) {
        throw "证书导入未完成（退出码 $($proc.ExitCode)），已中止共享目标注册。"
    }
}

& $signTool sign /fd SHA256 /sha1 $cert.Thumbprint $msixPath | Out-Null
Write-Host "[3/4] 稀疏包签名完成。" -ForegroundColor Green

# 5. 注册到当前用户（挂载 ExternalLocation 指向 publishDir）
$existing = Get-AppxPackage -Name "ClipBridge.Win11" -ErrorAction SilentlyContinue
if ($existing) {
    Remove-AppxPackage -Package $existing.PackageFullName
}
Add-AppxPackage -Path $msixPath -ExternalLocation $publishDir
Write-Host "[4/4] 注册完成！现在在 Win11 任意文件点击「共享」即可看到 ClipBridge。" -ForegroundColor Cyan
