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

function Assert-JsonStatusUp([string]$Body, [string]$Name) {
    Assert-True ($Body -match '"status"\s*:\s*"UP"') "$Name expected UP, 检查未通过"
}

try {
    New-FieldRun $JarPath $Port pipeline
    Start-FieldBoot
    $opsToken = $script:Field.Token
    $viewHeaders = @{ "X-Collector-Token" = $opsToken; "X-Request-Id" = "obs-053-pipeline-view" }

    $health = Invoke-CollectorRequest -Path "/actuator/health"
    Assert-True ($health.StatusCode -eq 200) "anonymous /actuator/health should be 200"
    $liveness = Invoke-CollectorRequest -Path "/actuator/health/liveness"
    Assert-True ($liveness.StatusCode -eq 200) "anonymous liveness should be 200"
    Assert-JsonStatusUp $liveness.Body "liveness"
    $readiness = Invoke-CollectorRequest -Path "/actuator/health/readiness"
    Assert-True ($readiness.StatusCode -eq 200) "anonymous readiness should be 200"
    Assert-JsonStatusUp $readiness.Body "readiness"

    $metricsNoAuth = Invoke-CollectorRequest -Path "/actuator/metrics"
    Assert-True ($metricsNoAuth.StatusCode -eq 401) "anonymous metrics should be 401"
    Assert-True ([string]::IsNullOrWhiteSpace($metricsNoAuth.RequestId) -eq $false) "anonymous metrics 401 should include X-Request-Id"
    $memoryNoAuth = Invoke-CollectorRequest -Path "/actuator/metrics/jvm.memory.used"
    Assert-True ($memoryNoAuth.StatusCode -eq 401) "anonymous metric detail should be 401"
    $prometheusNoAuth = Invoke-CollectorRequest -Path "/actuator/prometheus"
    Assert-True ($prometheusNoAuth.StatusCode -eq 401) "anonymous prometheus should be 401"
    Assert-True ([string]::IsNullOrWhiteSpace($prometheusNoAuth.RequestId) -eq $false) "anonymous prometheus 401 should include X-Request-Id"

    $metricsView = Invoke-CollectorRequest -Path "/actuator/metrics" -Headers $viewHeaders
    Assert-True ($metricsView.StatusCode -eq 200) "VIEW metrics should be 200"
    $prometheusView = Invoke-CollectorRequest -Path "/actuator/prometheus" -Headers $viewHeaders
    Assert-True ($prometheusView.StatusCode -eq 200) "VIEW prometheus should be 200"
    Assert-True ($prometheusView.Body -like "*collector_pipeline_*") "prometheus scrape missing collector_pipeline_* metrics"
    Assert-True ($prometheusView.Body -notmatch 'collector_pipeline_[^\r\n]*deviceId=') "collector_pipeline_* exposed forbidden deviceId label"
    Assert-True ($prometheusView.Body -notmatch 'collector_pipeline_[^\r\n]*pointId=') "collector_pipeline_* exposed forbidden pointId label"
    Assert-True ($prometheusView.Body -notmatch 'collector_pipeline_[^\r\n]*requestId=') "collector_pipeline_* exposed forbidden requestId label"
    Assert-True ($prometheusView.Body -notmatch 'collector_pipeline_[^\r\n]*messageId=') "collector_pipeline_* exposed forbidden messageId label"

    $pipelineNoAuth = Invoke-CollectorRequest -Path "/monitor/pipeline"
    Assert-True ($pipelineNoAuth.StatusCode -eq 401) "anonymous pipeline should be 401"
    $pipeline = Invoke-CollectorRequest -Path "/monitor/pipeline" -Headers $viewHeaders
    Assert-True ($pipeline.StatusCode -eq 200) "VIEW pipeline should be 200"
    $pipelineJson = $pipeline.Body | ConvertFrom-Json
    Assert-True ([string]::IsNullOrWhiteSpace([string]$pipelineJson.status) -eq $false) "pipeline status missing"
    Assert-True ($null -ne $pipelineJson.generatedAt) "pipeline generatedAt missing"
    Assert-True ($null -ne $pipelineJson.ingress) "pipeline ingress missing"
    Assert-True ($null -ne $pipelineJson.stream) "pipeline stream missing"
    Assert-True ($null -ne $pipelineJson.history) "pipeline history missing"
    Assert-True ($null -ne $pipelineJson.cloud) "pipeline cloud missing"
    Assert-True ($null -ne $pipelineJson.executors.cache) "pipeline cache executor missing"
    Assert-True ($null -ne $pipelineJson.executors.stream) "pipeline stream executor missing"
    Assert-True ($null -ne $pipelineJson.executors.streamWriter) "pipeline stream writer executor missing"
    Assert-True ($null -ne $pipelineJson.executors.history) "pipeline history executor missing"
    Assert-True ($null -ne $pipelineJson.executors.report) "pipeline report executor missing"
    Assert-True ($pipelineJson.history.status -eq "DISABLED") "TDengine disabled should make history stage DISABLED, actual $($pipelineJson.history.status)"
    Assert-True ($pipelineJson.cloud.status -eq "DISABLED") "cloud disabled should make cloud stage DISABLED, actual $($pipelineJson.cloud.status)"

    for ($i = 0; $i -lt 20; $i++) {
        $scrape = Invoke-CollectorRequest -Path "/actuator/prometheus" -Headers $viewHeaders
        Assert-True ($scrape.StatusCode -eq 200) "prometheus storm request $i returned $($scrape.StatusCode)"
    }

} catch {
    $failed = $true
    Write-Warning "观测检查失败，行号 $($_.InvocationInfo.ScriptLineNumber)"
} finally {
    try { Close-FieldRun } catch { $failed = $true; Write-Warning '进程或资源收尾异常' }
    $opsToken = $null
}
if ($failed) { exit 1 }
Write-Host "OBSERVABILITY PIPELINE SMOKE PASSED"
exit 0
