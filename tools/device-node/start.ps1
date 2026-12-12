# 启动设备能力节点的便捷脚本。
# 用法：powershell -ExecutionPolicy Bypass -File tools/device-node/start.ps1 `
#         -Server 'https://你的域名' -Token '……' -Roots 'C:\Users\33721\Desktop'
param(
    [string]$Server = $env:SERVER_URL,
    [string]$Token = $env:DEVICE_TOKEN,
    [string]$Roots = $env:DEVICE_ROOTS,
    [string]$NodeName = $env:DEVICE_NAME
)

if (-not $Server -or -not $Token -or -not $Roots) {
    Write-Host "缺少参数：-Server / -Token / -Roots 三个都必须给（或设成同名环境变量）。" -ForegroundColor Yellow
    Write-Host "例：-Server 'https://你的域名' -Token '…' -Roots 'C:\Users\33721\Desktop'"
    exit 2
}

$env:SERVER_URL = $Server
$env:DEVICE_TOKEN = $Token
$env:DEVICE_ROOTS = $Roots
if ($NodeName) { $env:DEVICE_NAME = $NodeName }

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$source = Join-Path $scriptDir 'DeviceNode.java'

Write-Host "启动设备节点：$Server" -ForegroundColor Cyan
Write-Host "允许访问：$Roots" -ForegroundColor Cyan
# 单文件源码直接运行（JDK 11+），不需要先编译
java $source
