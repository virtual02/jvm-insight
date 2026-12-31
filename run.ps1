# 一键起来：带 Agent 启动 jvm-insight（Windows PowerShell）
#
# 用法：
#   .\run.ps1              # 带 Agent（火焰图 + 字节码埋点）
#   .\run.ps1 -NoAgent     # 不带 Agent（回归 L1~L3 的 AOP 行为）
#   .\run.ps1 -Interval 10 # 改采样间隔（毫秒，默认 20）
param(
    [switch]$NoAgent,
    [int]$Interval = 20
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $root

$java = 'D:\Manual\IntelliJ IDEA 2025.3.1.1\jbr\bin\java.exe'
if (-not (Test-Path $java)) {
    $java = (Get-Command java).Source
}

$appJar = Join-Path $root 'target\jvm-insight-0.1.0.jar'
$agentJar = Join-Path $root 'agent\target\jvm-insight-agent.jar'

if (-not (Test-Path $appJar)) {
    throw "还没打包应用：先执行 mvn -s .tools\settings.xml package"
}

$argsList = @()
if (-not $NoAgent) {
    if (-not (Test-Path $agentJar)) {
        throw "还没打包 Agent：先在 agent 目录执行 mvn -s ..\.tools\settings.xml package"
    }
    $argsList += "-javaagent:$agentJar=interval=$Interval"
}
$argsList += @('-jar', $appJar)
$argsList += '--spring.web.resources.static-locations=file:' + ($root -replace '\\', '/') + '/src/main/resources/static/'

Write-Host "启动：$java $($argsList -join ' ')"
& $java @argsList
