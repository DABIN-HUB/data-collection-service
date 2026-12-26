[CmdletBinding(PositionalBinding = $false)]
param(
  [int]$Points = 10000,
  [int]$Devices = 0,
  [int]$DurationSeconds = 300,
  [int]$CollectionIntervalMs = 1000,
  [ValidateSet('soak')][string]$Profile = 'soak',
  [string]$Scenario = 'normal',
  [string]$MetricsOutput = '',
  [string]$MavenRepoLocal = '.m2-local',
  [bool]$SpreadWithinInterval = $true,
  [string]$IngressMode = 'runtime',
  [int]$HistoryCoreSize = 0,
  [int]$HistoryMaxSize = 0,
  [int]$HistoryQueueCapacity = 0,
  [int]$OutageStartSeconds = 60,
  [int]$OutageDurationSeconds = 120,
  [switch]$AllowServiceControl
)

$ErrorActionPreference = 'Stop'
# 只为本次子进程设置负载参数，不把凭据或容器名拼入命令行。
$settings = @{
  POINTS = $Points
  DEVICES = $Devices
  DURATION_SECONDS = $DurationSeconds
  COLLECTION_INTERVAL_MS = $CollectionIntervalMs
  PROFILE = $Profile
  SCENARIO = $Scenario
  METRICS_OUTPUT = $MetricsOutput
  MAVEN_REPO_LOCAL = $MavenRepoLocal
  SPREAD_WITHIN_INTERVAL = $SpreadWithinInterval
  INGRESS_MODE = $IngressMode
  HISTORY_CORE_SIZE = $HistoryCoreSize
  HISTORY_MAX_SIZE = $HistoryMaxSize
  HISTORY_QUEUE_CAPACITY = $HistoryQueueCapacity
  OUTAGE_START_SECONDS = $OutageStartSeconds
  OUTAGE_DURATION_SECONDS = $OutageDurationSeconds
  ALLOW_SERVICE_CONTROL = [int]$AllowServiceControl.IsPresent
}
$previous = @{}
try {
  foreach ($key in $settings.Keys) {
    $previous[$key] = [Environment]::GetEnvironmentVariable($key, 'Process')
    [Environment]::SetEnvironmentVariable($key, [string]$settings[$key], 'Process')
  }
  & python.exe -I -X utf8 (Join-Path $PSScriptRoot 'isolated_soak.py')
  if ($LASTEXITCODE -ne 0) { throw "隔离负载执行失败，退出码 $LASTEXITCODE。" }
} finally {
  foreach ($key in $previous.Keys) {
    [Environment]::SetEnvironmentVariable($key, $previous[$key], 'Process')
  }
}
