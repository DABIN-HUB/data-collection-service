param(
    [ValidateRange(0, 65535)][int]$Port = 0,
    [string]$JarPath = (Join-Path $PSScriptRoot '../collector-boot/target/data-collection-service-0.0.1-SNAPSHOT.jar')
)

. (Join-Path $PSScriptRoot 'FieldSmokeIsolation.ps1')
$failed = $false
function Assert-True($Condition, [string]$Message) {
    if (-not $Condition) {
        throw $Message
    }
}
function Invoke-CollectorRequest {
    param(
        [string]$Method = 'GET',
        [Parameter(Mandatory = $true)][string]$Path,
        [hashtable]$Headers = @{},
        [AllowNull()]$Body = $null
    )
    return Invoke-FieldHttp $Path $Method $Headers $Body 10
}

function Contains-Text([string]$Path, [string]$Needle) {
    if (-not (Test-Path $Path)) {
        return $false
    }
    return (Select-String -Encoding UTF8 -LiteralPath $Path -SimpleMatch -Pattern $Needle -Quiet)
}

try {
    New-FieldRun $JarPath $Port correlation
    Start-FieldBoot
    $opsToken = $script:Field.Token
    $stdoutPath = $script:Field.Boot.StandardOutput
    $fileLogPath = $script:Field.FileLog
    $secretSentinel = 'sentinel-' + [Guid]::NewGuid().ToString('N')
    $authHeaders = @{ "X-Collector-Token" = $opsToken }
    $incomingHeaders = @{ "X-Collector-Token" = $opsToken; "X-Request-Id" = "obs-052-runtime-001" }

    $incoming = Invoke-CollectorRequest -Path "/api/ops/logs?limit=1" -Headers $incomingHeaders
    Assert-True ($incoming.StatusCode -eq 200) "incoming request id request failed"
    Assert-True ($incoming.RequestId -eq "obs-052-runtime-001") "incoming request id was not preserved"

    $generated = Invoke-CollectorRequest -Path "/health"
    Assert-True ($generated.StatusCode -eq 200) "generated request id probe failed"
    Assert-True ([string]::IsNullOrWhiteSpace($generated.RequestId) -eq $false) "generated request id response header missing"

    $opsSearch = Invoke-CollectorRequest -Path "/api/ops/logs?keyword=obs-052-runtime-001&limit=20" -Headers $authHeaders
    Assert-True ($opsSearch.StatusCode -eq 200) "日志查询失败"
    Assert-True ($opsSearch.Body -like "*obs-052-runtime-001*") "ops logs did not find request id"

    $highRisk = Invoke-CollectorRequest -Method "POST" -Path "/api/config/import" -Body "{}"
    Assert-True ($highRisk.StatusCode -eq 401) "high-risk unauthenticated request should be 401"

    $querySecret = Invoke-CollectorRequest -Path "/api/ops/logs?limit=1&token=$secretSentinel" -Headers $authHeaders
    Assert-True ($querySecret.StatusCode -eq 200) "query redaction probe failed"

    Start-Sleep -Milliseconds 1500
    Assert-True (Test-Path $fileLogPath) "collector file log was not created"

    $opsResponse = Invoke-CollectorRequest -Path "/api/ops/logs?keyword=token&limit=50" -Headers $authHeaders
    Assert-True ($opsResponse.StatusCode -eq 200) '脱敏查询失败'
    $opsAfterSecret = $opsResponse.Body

    Assert-True ((Get-Item $stdoutPath).Length -gt 0) "stdout log is empty"
    Assert-True ((Get-Item $fileLogPath).Length -gt 0) "file log is empty"
    Assert-True (Contains-Text $stdoutPath "config_access") "stdout does not contain access log"
    Assert-True (Contains-Text $fileLogPath "config_access") "file log does not contain access log"
    Assert-True (Contains-Text $stdoutPath "requestId=obs-052-runtime-001") "stdout does not contain incoming request id access log"
    Assert-True (Contains-Text $fileLogPath "requestId=obs-052-runtime-001") "file log does not contain incoming request id access log"
    Assert-True ((Contains-Text $stdoutPath "risk=HIGH") -and (Contains-Text $stdoutPath "401")) "stdout high-risk 401 access log missing"
    Assert-True ((Contains-Text $fileLogPath "risk=HIGH") -and (Contains-Text $fileLogPath "401")) "file high-risk 401 access log missing"
    Assert-True (Contains-Text $stdoutPath "token=***") "stdout does not show redacted query token"
    Assert-True (Contains-Text $fileLogPath "token=***") "file does not show redacted query token"
    Assert-True ($opsAfterSecret.Contains('token=***')) "operation log response does not show redacted query token"
    Assert-True (-not (Contains-Text $stdoutPath $secretSentinel)) "stdout leaked query sentinel"
    Assert-True (-not (Contains-Text $fileLogPath $secretSentinel)) "file log leaked query sentinel"
    Assert-True ($opsAfterSecret -notlike "*$secretSentinel*") "operation log response leaked query sentinel"

} catch {
    $failed = $true
    Write-Warning "观测检查失败，行号 $($_.InvocationInfo.ScriptLineNumber)"
} finally {
    try { Close-FieldRun } catch { $failed = $true; Write-Warning '进程或资源收尾异常' }
    $opsToken = $null
}
if ($failed) { exit 1 }
Write-Host "OBSERVABILITY CORRELATION SMOKE PASSED"
exit 0
