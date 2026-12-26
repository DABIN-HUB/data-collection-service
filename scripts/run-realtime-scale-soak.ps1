param(
    [string]$JarPath = "",
    [int]$Points = 100000,
    [int]$Devices = 100,
    [ValidateRange(1, 604800)][int]$DurationSeconds = 900,
    [ValidateRange(1, 100)][int]$Clients = 3,
    [ValidateRange(1, 3600)][int]$PollIntervalSeconds = 5,
    [ValidateRange(0, 65535)][int]$Port = 0,
    [ValidateRange(1, 600)][int]$StartupTimeoutSeconds = 120,
    [ValidatePattern('^[a-zA-Z0-9][a-zA-Z0-9_-]{0,23}$')][string]$DevicePrefix = "realtime-scale-soak-"
)

Set-StrictMode -Version 2.0
. (Join-Path $PSScriptRoot 'FieldSmokeIsolation.ps1')

$script:RepoRoot = Split-Path -Parent $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($JarPath)) {
    $JarPath = Join-Path $script:RepoRoot "collector-boot/target/data-collection-service-0.0.1-SNAPSHOT.jar"
}
$script:ResolvedJarPath = [System.IO.Path]::GetFullPath($JarPath)
$script:OutputDir = $null
$script:FailureCount = 0
$script:RequestRows = New-Object System.Collections.ArrayList
$script:ResourceRows = New-Object System.Collections.ArrayList
$script:PrometheusIndex = 0
$script:FullBytes = New-Object System.Collections.ArrayList
$script:DeltaBytes = New-Object System.Collections.ArrayList
$script:TotalRequests = 0
$script:FullRequests = 0
$script:DeltaRequests = 0
$script:Http2xx = 0
$script:Http4xx = 0
$script:Http5xx = 0
$script:JsonFailures = 0
$script:UnexpectedResets = 0
$script:ExpectedResets = 0
$script:ProcessCrashes = 0
if ($Devices -ne 100 -or $Points -ne 100000) { throw '固定分级负载要求 100 台设备、每台 1000 点' }
$script:PointsPerDevice = [Math]::Floor($Points / $Devices)

function Write-Pass([string]$Name, [string]$Message = "") { Write-Host "[PASS] $Name$(if ($Message) { ' - ' + $Message } else { '' })" }
function Write-Warn([string]$Name, [string]$Message = "") { Write-Host "[WARN] $Name$(if ($Message) { ' - ' + $Message } else { '' })" }
function Write-Metric([string]$Name, [string]$Message = "") { Write-Host "[METRIC] $Name$(if ($Message) { ' - ' + $Message } else { '' })" }
function Write-Fail([string]$Name, [string]$Message) { $script:FailureCount += 1; Write-Host "[FAIL] $Name - $Message" }
function Fail-Soak([string]$Name, [string]$Message) { Write-Fail $Name $Message; throw "${Name}: $Message" }
function Assert-True([bool]$Condition, [string]$Name, [string]$Message) { if (-not $Condition) { Fail-Soak $Name $Message } }
function Get-JsonProperty($Object, [string]$Name) { if ($null -eq $Object) { return $null }; $p = $Object.PSObject.Properties[$Name]; if ($null -eq $p) { return $null }; return $p.Value }
function Has-JsonProperty($Object, [string]$Name) { return $null -ne $Object -and $null -ne $Object.PSObject.Properties[$Name] }
function To-Array($Value) { if ($null -eq $Value) { return @() }; if ($Value -is [System.Array]) { return @($Value) }; if ($Value -is [System.Collections.IEnumerable] -and -not ($Value -is [string])) { return @($Value) }; return @($Value) }
function Get-ArrayCount($Value) { return @(To-Array $Value).Count }
function Get-TextBytes([string]$Text) { return [System.Text.Encoding]::UTF8.GetByteCount($Text) }
function Format-MiB([long]$Bytes) { return [Math]::Round($Bytes / 1024.0 / 1024.0, 4) }
function Percentile([double[]]$Values, [double]$P) { if ($Values.Count -eq 0) { return 0 }; $sorted = @($Values | Sort-Object); $idx = [int][Math]::Ceiling(($P / 100.0) * $sorted.Count) - 1; if ($idx -lt 0) { $idx = 0 }; if ($idx -ge $sorted.Count) { $idx = $sorted.Count - 1 }; return $sorted[$idx] }
function Median([double[]]$Values) { return Percentile $Values 50 }
function Convert-ToJsonBody([string]$Text, [string]$Name) { try { return $Text | ConvertFrom-Json -ErrorAction Stop } catch { $script:JsonFailures += 1; Fail-Soak $Name "response body is not valid JSON" } }

function Invoke-ScaleRequest([string]$Name, [string]$Path, [string]$Method = "GET", [AllowNull()]$Body = $null, [int]$TimeoutSeconds = 120, [bool]$ParseJson = $true) {
    $headers = @{ Accept = "application/json"; "X-Collector-Token" = $Token; "X-Request-Id" = "realtime-scale-$Name-$([Guid]::NewGuid().ToString('N'))" }
    $jsonBody = if ($null -ne $Body) { $Body | ConvertTo-Json -Depth 40 }
    $response = Invoke-FieldHttp $Path $Method $headers $jsonBody $TimeoutSeconds
    $statusCode = $response.StatusCode
    $text = $response.Body
    $script:TotalRequests += 1
    if ($statusCode -ge 200 -and $statusCode -lt 300) { $script:Http2xx += 1 } elseif ($statusCode -ge 400 -and $statusCode -lt 500) { $script:Http4xx += 1 } elseif ($statusCode -ge 500) { $script:Http5xx += 1 }
    $bytes = Get-TextBytes $text
    $json = $null
    if ($ParseJson) { $json = Convert-ToJsonBody $text $Name }
    [void]$script:RequestRows.Add([pscustomobject]@{ timestamp = (Get-Date).ToString("o"); name = $Name; method = $Method; path = $Path; status = $statusCode; bytes = $bytes; durationMs = [Math]::Round($response.DurationMs, 2) })
    return [pscustomobject]@{ Name = $Name; StatusCode = $statusCode; BodyText = $text; Body = $text; Bytes = $bytes; DurationMs = $response.DurationMs; Json = $json }
}

function DeviceId([int]$Index) { return "$DevicePrefix$($Index.ToString('000'))" }
function PointId([int]$Index) { return "p$($Index.ToString('000000'))" }
function Build-DevicePayload([int]$DeviceIndex, [string]$PointNamePrefix = "Scale Point") {
    $deviceId = DeviceId $DeviceIndex
    $points = New-Object System.Collections.ArrayList
    for ($i = 1; $i -le $script:PointsPerDevice; $i += 1) {
        $pointId = PointId $i
        [void]$points.Add(@{ pointId = $pointId; pointCode = $pointId; pointName = "$PointNamePrefix $pointId"; deviceId = $deviceId; address = "/value/$pointId"; dataType = "DOUBLE"; readWrite = "R"; scalingFactor = 1.0; unit = "unit"; status = 1 })
    }
    return @{ device = @{ id = $deviceId; deviceId = $deviceId; deviceName = $deviceId; protocolType = "HTTP"; connectionType = "HTTP"; ipAddress = "127.0.0.1"; port = 9; collectionInterval = 5000; status = "OFFLINE"; configSource = "local"; temporaryConfig = $true }; connection = @{ connectionType = "HTTP"; connectionKey = $deviceId; deviceId = $deviceId; host = "127.0.0.1"; port = 9; url = "http://127.0.0.1:9/realtime-scale"; connectTimeoutMs = 500; readTimeoutMs = 500; writeTimeoutMs = 500; retries = 0; extJson = @{ configSource = "local"; temporaryConfig = $true } }; points = @($points); overwrite = $false; baseRevision = 0; startAfterSave = $false }
}
function Cleanup-ScaleDevices() {
    if (-not $script:Field -or -not $script:Field.Ready) { return }
    foreach ($deviceId in @($script:Field.Devices.Keys)) {
        try { Remove-FieldDevice $deviceId } catch { Write-Fail "cleanup $deviceId" '归属、修订或清理回读异常，不重试' }
    }
    Assert-FieldEmpty
}
function Create-DevicesTo([int]$TargetDevices) {
    for ($i = 1; $i -le $TargetDevices; $i += 1) {
        $deviceId = DeviceId $i
        if ($script:Field.Devices.ContainsKey($deviceId)) { continue }
        $response = Invoke-ScaleRequest "create-$deviceId" "/api/config/local/devices" "POST" (Build-DevicePayload $i) 180 $true
        Assert-True ($response.StatusCode -eq 200) "create $deviceId" "HTTP $($response.StatusCode)"
        Register-FieldDevice $deviceId $response
        if (($i % 10) -eq 0) { Write-Pass "create devices" "$i/$TargetDevices" }
    }
}
function Assert-RawCompactContract($Json, [string]$Name) {
    Assert-True (([string](Get-JsonProperty $Json "status")) -eq "success") $Name "status must be success"
    Assert-True (-not (Has-JsonProperty $Json "code")) $Name "RAW DTO must not be ApiResult envelope"
    Assert-True (-not (Has-JsonProperty $Json "data")) $Name "RAW DTO must not contain ApiResult.data envelope"
    Assert-True (-not [string]::IsNullOrWhiteSpace([string](Get-JsonProperty $Json "snapshotId"))) $Name "snapshotId nonblank"
    Assert-True ([long](Get-JsonProperty $Json "configEpoch") -ge 1) $Name "configEpoch >= 1"
    Assert-True ([long](Get-JsonProperty $Json "revision") -ge 0) $Name "revision >= 0"
    Assert-True (Has-JsonProperty $Json "rows") $Name "rows array missing"
    Assert-True (Has-JsonProperty $Json "devices") $Name "devices array missing"
}
function Assert-CompactRowBoundary($Row, [string]$Name) {
    foreach ($field in @("pointId", "pointCode", "pointName", "address", "dataType", "readWrite", "scalingFactor", "unit", "status")) { Assert-True (Has-JsonProperty $Row $field) $Name "missing $field" }
    foreach ($field in @("deviceName", "additionalConfig", "metadata", "currentCollectionInterval", "stableCount", "lastValue", "changeRate", "lastAdjustTime", "processorName")) { Assert-True (-not (Has-JsonProperty $Row $field)) $Name "compact row must not contain $field" }
}
function Assert-FullStage([string]$StageName, [int]$ExpectedDevices, [int]$ExpectedPoints) {
    $latencies = New-Object System.Collections.ArrayList
    $last = $null
    for ($i = 1; $i -le 3; $i += 1) {
        $script:FullRequests += 1
        $r = Invoke-ScaleRequest "$StageName-full-$i" "/api/data/realtime/compact" "GET" $null 300 $true
        Assert-True ($r.StatusCode -eq 200) "$StageName full" "HTTP $($r.StatusCode)"
        Assert-RawCompactContract $r.Json "$StageName full contract"
        Assert-True ([int](Get-JsonProperty $r.Json "deviceCount") -eq $ExpectedDevices) "$StageName deviceCount" "expected $ExpectedDevices"
        Assert-True ([int](Get-JsonProperty $r.Json "dataCount") -eq $ExpectedPoints) "$StageName dataCount" "expected $ExpectedPoints"
        Assert-True ((Get-ArrayCount (Get-JsonProperty $r.Json "rows")) -eq $ExpectedPoints) "$StageName rows" "expected $ExpectedPoints"
        Assert-True ((Get-ArrayCount (Get-JsonProperty $r.Json "devices")) -eq $ExpectedDevices) "$StageName devices" "expected $ExpectedDevices"
        foreach ($device in (To-Array (Get-JsonProperty $r.Json "devices"))) { Assert-True (([string](Get-JsonProperty $device "status")) -eq "success") "$StageName device status" "expected success"; Assert-True ([int](Get-JsonProperty $device "dataCount") -eq $script:PointsPerDevice) "$StageName device points" "expected $($script:PointsPerDevice)" }
        $rows = To-Array (Get-JsonProperty $r.Json "rows")
        Assert-CompactRowBoundary $rows[0] "$StageName first row"
        Assert-CompactRowBoundary $rows[[int][Math]::Floor($rows.Count / 2)] "$StageName middle row"
        Assert-CompactRowBoundary $rows[$rows.Count - 1] "$StageName last row"
        [void]$latencies.Add([double]$r.DurationMs)
        [void]$script:FullBytes.Add([long]$r.Bytes)
        $last = $r
    }
    $metric = [pscustomobject]@{ stage = $StageName; devices = $ExpectedDevices; points = $ExpectedPoints; bytes = [long]$last.Bytes; mib = Format-MiB $last.Bytes; minMs = [Math]::Round((Percentile ([double[]]$latencies.ToArray([double])) 0),2); medianMs = [Math]::Round((Median ([double[]]$latencies.ToArray([double]))),2); maxMs = [Math]::Round((Percentile ([double[]]$latencies.ToArray([double])) 100),2); p95Ms = [Math]::Round((Percentile ([double[]]$latencies.ToArray([double])) 95),2); result = "PASS" }
    Write-Metric "$StageName full" "devices=$ExpectedDevices dataCount=$ExpectedPoints bytes=$($metric.bytes) MiB=$($metric.mib) medianMs=$($metric.medianMs) maxMs=$($metric.maxMs)"
    return [pscustomobject]@{ Metric = $metric; Cursor = @{ snapshotId = [string](Get-JsonProperty $last.Json "snapshotId"); configEpoch = [long](Get-JsonProperty $last.Json "configEpoch"); revision = [long](Get-JsonProperty $last.Json "revision") } }
}
function Build-DeltaPath($Cursor) { return "/api/data/realtime/compact/delta?snapshotId=$([System.Uri]::EscapeDataString([string]$Cursor.snapshotId))&configEpoch=$($Cursor.configEpoch)&sinceRevision=$($Cursor.revision)" }
function Invoke-Delta($ClientName, $Cursor, [bool]$ExpectReset, [string]$ExpectedReason = "") {
    $script:DeltaRequests += 1
    $r = Invoke-ScaleRequest "$ClientName-delta" (Build-DeltaPath $Cursor) "GET" $null 120 $true
    Assert-True ($r.StatusCode -eq 200) "$ClientName delta" "HTTP $($r.StatusCode)"
    Assert-True (([string](Get-JsonProperty $r.Json "status")) -eq "success") "$ClientName delta" "status=success expected"
    Assert-True (-not (Has-JsonProperty $r.Json "code")) "$ClientName delta" "RAW DTO must not be ApiResult envelope"
    $reset = [bool](Get-JsonProperty $r.Json "resetRequired")
    if ($ExpectReset) { Assert-True $reset "$ClientName delta reset" "expected reset"; if ($ExpectedReason) { Assert-True (([string](Get-JsonProperty $r.Json "resetReason")) -eq $ExpectedReason) "$ClientName reset reason" "expected $ExpectedReason" }; $script:ExpectedResets += 1 } else { Assert-True (-not $reset) "$ClientName delta reset" "unexpected resetReason=$([string](Get-JsonProperty $r.Json 'resetReason'))"; Assert-True ([int](Get-JsonProperty $r.Json "changedCount") -eq 0) "$ClientName changedCount" "expected empty delta"; Assert-True ((Get-ArrayCount (Get-JsonProperty $r.Json "rows")) -eq 0) "$ClientName rows" "expected no rows" }
    [void]$script:DeltaBytes.Add([long]$r.Bytes)
    return [pscustomobject]@{ Response = $r; Cursor = @{ snapshotId = [string](Get-JsonProperty $r.Json "snapshotId"); configEpoch = [long](Get-JsonProperty $r.Json "configEpoch"); revision = [long](Get-JsonProperty $r.Json "revision") } }
}
function Sample-Resources([string]$Phase) {
    $raw = ""
    $scrape = Invoke-ScaleRequest "prometheus-$Phase" '/actuator/prometheus' 'GET' $null 10 $false
    Assert-True ($scrape.StatusCode -eq 200) '资源采样' 'Prometheus 请求失败'
    $raw = $scrape.BodyText
    Assert-True ($raw -match '(?m)^jvm_memory_used_bytes\{' -and $raw -match '(?m)^jvm_threads_live_threads\s+') '资源采样' '关键指标不可用'
    $script:PrometheusIndex += 1
    $path = Join-Path $script:OutputDir ("prometheus-$($script:PrometheusIndex.ToString('0000'))-$Phase.txt")
    # 仅留资源趋势使用的指标，不把其他业务标签写入附件。
    $samples = @($raw -split "`n" | Where-Object { $_ -match '^(jvm_memory_used_bytes|jvm_threads_live_threads|jvm_gc_pause_seconds_(count|sum)|process_(resident_memory_bytes|cpu_usage|uptime_seconds))[{\s]' })
    Set-Content -LiteralPath $path -Value $samples -Encoding UTF8
    function MetricValue([string]$Pattern) { $m = [regex]::Match($raw, $Pattern, [System.Text.RegularExpressions.RegexOptions]::Multiline); if ($m.Success) { return [double]::Parse($m.Groups[1].Value, [System.Globalization.CultureInfo]::InvariantCulture) }; return 0 }
    $heap = 0.0; $nonheap = 0.0
    foreach ($line in ($raw -split "`n")) {
        if ($line -match '^jvm_memory_used_bytes\{[^}]*area="heap"[^}]*\}\s+([0-9.Ee+-]+)') { $heap += [double]::Parse($Matches[1], [System.Globalization.CultureInfo]::InvariantCulture) }
        if ($line -match '^jvm_memory_used_bytes\{[^}]*area="nonheap"[^}]*\}\s+([0-9.Ee+-]+)') { $nonheap += [double]::Parse($Matches[1], [System.Globalization.CultureInfo]::InvariantCulture) }
    }
    $resident = MetricValue '^process_resident_memory_bytes\s+([0-9.Ee+-]+)'
    $threads = MetricValue '^jvm_threads_live_threads\s+([0-9.Ee+-]+)'
    $cpu = MetricValue '^process_cpu_usage\s+([0-9.Ee+-]+)'
    $uptime = MetricValue '^process_uptime_seconds\s+([0-9.Ee+-]+)'
    $gcCount = 0.0; $gcTime = 0.0
    foreach ($line in ($raw -split "`n")) { if ($line -match '^jvm_gc_pause_seconds_count\{.*\}\s+([0-9.Ee+-]+)') { $gcCount += [double]::Parse($Matches[1], [System.Globalization.CultureInfo]::InvariantCulture) }; if ($line -match '^jvm_gc_pause_seconds_sum\{.*\}\s+([0-9.Ee+-]+)') { $gcTime += [double]::Parse($Matches[1], [System.Globalization.CultureInfo]::InvariantCulture) } }
    [void]$script:ResourceRows.Add([pscustomobject]@{ timestamp = (Get-Date).ToString("o"); phase = $Phase; heapUsedBytes = [long]$heap; nonHeapUsedBytes = [long]$nonheap; processResidentBytes = [long]$resident; gcCount = $gcCount; gcTimeSeconds = $gcTime; liveThreads = [long]$threads; processCpu = $cpu; uptimeSeconds = $uptime; rawSnapshot = [System.IO.Path]::GetFileName($path) })
}
function Run-Soak($InitialCursor) {
    $clientsState = @()
    for ($client = 1; $client -le $Clients; $client += 1) {
        $script:FullRequests += 1
        $full = Invoke-ScaleRequest "client-$client-initial-full" "/api/data/realtime/compact" "GET" $null 300 $true
        Assert-RawCompactContract $full.Json "client $client initial full"
        $clientsState += [pscustomobject]@{ name = "client-$client"; cursor = @{ snapshotId = [string](Get-JsonProperty $full.Json "snapshotId"); configEpoch = [long](Get-JsonProperty $full.Json "configEpoch"); revision = [long](Get-JsonProperty $full.Json "revision") }; deltaCycles = 0; lastRevision = [long](Get-JsonProperty $full.Json "revision") }
    }
    Write-Pass "initial client load" "$Clients independent local cursors; server tracker state is not per-client"
    $deadline = (Get-Date).AddSeconds($DurationSeconds)
    $nextSample = Get-Date
    $pollCycles = 0
    while ((Get-Date) -lt $deadline) {
        foreach ($client in $clientsState) {
            if ($client.deltaCycles -ge 12) {
                $script:FullRequests += 1
                $full = Invoke-ScaleRequest "$($client.name)-periodic-full" "/api/data/realtime/compact" "GET" $null 300 $true
                Assert-RawCompactContract $full.Json "$($client.name) periodic full"
                $client.cursor = @{ snapshotId = [string](Get-JsonProperty $full.Json "snapshotId"); configEpoch = [long](Get-JsonProperty $full.Json "configEpoch"); revision = [long](Get-JsonProperty $full.Json "revision") }
                $client.deltaCycles = 0
            } else {
                $beforeRevision = [long]$client.cursor.revision
                $delta = Invoke-Delta $client.name $client.cursor $false
                $newRevision = [long]$delta.Cursor.revision
                Assert-True ($newRevision -ge $beforeRevision) "$($client.name) revision monotonicity" "revision moved backwards"
                Assert-True ($delta.Cursor.snapshotId -eq $client.cursor.snapshotId) "$($client.name) snapshot stable" "snapshot drift"
                Assert-True ([long]$delta.Cursor.configEpoch -eq [long]$client.cursor.configEpoch) "$($client.name) epoch stable" "config epoch drift"
                $client.cursor = $delta.Cursor
                $client.deltaCycles += 1
                $client.lastRevision = $newRevision
            }
        }
        $pollCycles += 1
        if ((Get-Date) -ge $nextSample) { Sample-Resources "soak"; $nextSample = (Get-Date).AddSeconds(30) }
        Start-Sleep -Seconds $PollIntervalSeconds
    }
    Write-Pass "100k empty delta soak" "pollCycles=$pollCycles durationSeconds=$DurationSeconds clients=$Clients"
    return $clientsState[0].cursor
}
function Run-RecoveryChecks($CursorBeforeChange) {
    $oldCursor = $CursorBeforeChange
    $update = Build-DevicePayload $Devices "Scale Point Updated"
    $update.points[0].pointName = "Scale Point Updated p000001"
    $update.baseRevision = Take-FieldRevision (DeviceId $Devices)
    $r = Invoke-ScaleRequest "config-update-device-$Devices" "/api/config/local/device/$(DeviceId $Devices)" "PUT" $update 180 $true
    Assert-True ($r.StatusCode -eq 200) "config update" "HTTP $($r.StatusCode)"
    Register-FieldDevice (DeviceId $Devices) $r
    $delta = Invoke-Delta "expected-config-change" $oldCursor $true "CONFIG_CHANGED"
    $script:FullRequests += 1
    $full = Invoke-ScaleRequest "full-after-config-change" "/api/data/realtime/compact" "GET" $null 300 $true
    $rows = To-Array (Get-JsonProperty $full.Json "rows")
    $updatedRows = @($rows | Where-Object { (Get-JsonProperty $_ "deviceId") -eq (DeviceId $Devices) -and (Get-JsonProperty $_ "pointId") -eq "p000001" -and (Get-JsonProperty $_ "pointName") -eq "Scale Point Updated p000001" })
    Assert-True ($updatedRows.Count -eq 1) "full resync config update" "updated pointName not visible"
    Write-Pass "config change recovery" "CONFIG_CHANGED then full sees updated pointName"

    $deleteCursor = @{ snapshotId = [string](Get-JsonProperty $full.Json "snapshotId"); configEpoch = [long](Get-JsonProperty $full.Json "configEpoch"); revision = [long](Get-JsonProperty $full.Json "revision") }
    Remove-FieldDevice (DeviceId $Devices)
    $deleteDelta = Invoke-Delta "expected-delete-config-change" $deleteCursor $true "CONFIG_CHANGED"
    $script:FullRequests += 1
    $fullAfterDelete = Invoke-ScaleRequest "full-after-device-delete" "/api/data/realtime/compact" "GET" $null 300 $true
    Assert-True ([int](Get-JsonProperty $fullAfterDelete.Json "deviceCount") -eq ($Devices - 1)) "full after delete deviceCount" "expected $($Devices - 1)"
    Assert-True ([int](Get-JsonProperty $fullAfterDelete.Json "dataCount") -eq ($Points - $script:PointsPerDevice)) "full after delete dataCount" "expected deleted device removed"
    $deletedDeviceRows = @((To-Array (Get-JsonProperty $fullAfterDelete.Json "rows")) | Where-Object { (Get-JsonProperty $_ "deviceId") -eq (DeviceId $Devices) })
    Assert-True ($deletedDeviceRows.Count -eq 0) "full after delete rows" "deleted device rows remain"
    Write-Pass "device delete recovery" "CONFIG_CHANGED then full has deviceCount=$($Devices - 1) dataCount=$($Points - $script:PointsPerDevice)"
    $recreate = Invoke-ScaleRequest "recreate-device-$Devices" "/api/config/local/devices" "POST" (Build-DevicePayload $Devices) 180 $true
    Assert-True ($recreate.StatusCode -eq 200) "device recreate" "HTTP $($recreate.StatusCode)"
    Register-FieldDevice (DeviceId $Devices) $recreate

    $script:FullRequests += 1
    $restartFull = Invoke-ScaleRequest "restart-before-full" "/api/data/realtime/compact" "GET" $null 300 $true
    $cursorA = @{ snapshotId = [string](Get-JsonProperty $restartFull.Json "snapshotId"); configEpoch = [long](Get-JsonProperty $restartFull.Json "configEpoch"); revision = [long](Get-JsonProperty $restartFull.Json "revision") }
    Cleanup-ScaleDevices
    if ($script:FailureCount -gt 0) { throw '前一代清理失败，禁止重启' }
    Stop-FieldBoot
    Start-FieldBoot $StartupTimeoutSeconds
    $smoke = Invoke-ScaleRequest "restart-smoke-create" "/api/config/local/devices" "POST" (Build-DevicePayload 1) 120 $true
    Assert-True ($smoke.StatusCode -eq 200) "restart smoke fixture" "HTTP $($smoke.StatusCode)"
    Register-FieldDevice (DeviceId 1) $smoke
    $mismatch = Invoke-Delta "restart-old-cursor" $cursorA $true "SNAPSHOT_MISMATCH"
    $script:FullRequests += 1
    $fullB = Invoke-ScaleRequest "restart-full-b" "/api/data/realtime/compact" "GET" $null 120 $true
    $snapshotB = [string](Get-JsonProperty $fullB.Json "snapshotId")
    Assert-True ($snapshotB -ne $cursorA.snapshotId) "server restart snapshot" "snapshotId did not change after restart"
    Write-Pass "server restart recovery" "old snapshot=$($cursorA.snapshotId) new snapshot=$snapshotB mismatch reset verified"
}
function Write-RunInfo() {
    $os = Get-CimInstance Win32_OperatingSystem
    $cpu = Get-CimInstance Win32_Processor | Select-Object -First 1
    $javaVersion = (Get-Item -LiteralPath $script:Field.Java).VersionInfo.ProductVersion
    $info = [pscustomobject]@{ os = $os.Caption; architecture = $os.OSArchitecture; cpu = $cpu.Name; logicalCores = $cpu.NumberOfLogicalProcessors; ramBytes = [long]($os.TotalVisibleMemorySize * 1024); javaVersion = $javaVersion; jarSha256 = $env:FIELD_SMOKE_JAR_SHA256; points = $Points; devices = $Devices; durationSeconds = $DurationSeconds; clients = $Clients; pollIntervalSeconds = $PollIntervalSeconds; port = $script:Field.Port; redisPort = $script:Field.RedisPort; jarFileName = [System.IO.Path]::GetFileName($script:ResolvedJarPath); runId = $script:RunId }
    $info | ConvertTo-Json -Depth 8 | Set-Content -Path (Join-Path $script:OutputDir "run-info.json") -Encoding UTF8
}
function Write-Outputs($StageMetrics) {
    $script:RequestRows | Export-Csv -NoTypeInformation -Encoding UTF8 -Path (Join-Path $script:OutputDir "requests.csv")
    $script:ResourceRows | Export-Csv -NoTypeInformation -Encoding UTF8 -Path (Join-Path $script:OutputDir "resources.csv")
    $resources = @($script:ResourceRows)
    $heapStart = if ($resources.Count) { [long]$resources[0].heapUsedBytes } else { 0 }
    $heapEnd = if ($resources.Count) { [long]$resources[$resources.Count - 1].heapUsedBytes } else { 0 }
    $heapPeak = if ($resources.Count) { [long](($resources | Measure-Object -Property heapUsedBytes -Maximum).Maximum) } else { 0 }
    $threadsStart = if ($resources.Count) { [long]$resources[0].liveThreads } else { 0 }
    $threadsEnd = if ($resources.Count) { [long]$resources[$resources.Count - 1].liveThreads } else { 0 }
    $threadsPeak = if ($resources.Count) { [long](($resources | Measure-Object -Property liveThreads -Maximum).Maximum) } else { 0 }
    $summary = [pscustomobject]@{ result = if ($script:FailureCount -eq 0 -and $script:Http5xx -eq 0 -and $script:JsonFailures -eq 0 -and $script:ProcessCrashes -eq 0) { "PASS" } else { "FAIL" }; outputDir = $script:OutputDir; stages = $StageMetrics; durationSeconds = $DurationSeconds; clients = $Clients; totalRequests = $script:TotalRequests; fullRequests = $script:FullRequests; deltaRequests = $script:DeltaRequests; http2xx = $script:Http2xx; http4xx = $script:Http4xx; http5xx = $script:Http5xx; jsonFailures = $script:JsonFailures; unexpectedResets = $script:UnexpectedResets; expectedResets = $script:ExpectedResets; processCrashes = $script:ProcessCrashes; fullResponseBytesMin = if ($script:FullBytes.Count) { ($script:FullBytes | Measure-Object -Minimum).Minimum } else { 0 }; fullResponseBytesMax = if ($script:FullBytes.Count) { ($script:FullBytes | Measure-Object -Maximum).Maximum } else { 0 }; deltaResponseBytesMin = if ($script:DeltaBytes.Count) { ($script:DeltaBytes | Measure-Object -Minimum).Minimum } else { 0 }; deltaResponseBytesMax = if ($script:DeltaBytes.Count) { ($script:DeltaBytes | Measure-Object -Maximum).Maximum } else { 0 }; heapStartBytes = $heapStart; heapPeakBytes = $heapPeak; heapEndBytes = $heapEnd; threadsStart = $threadsStart; threadsPeak = $threadsPeak; threadsEnd = $threadsEnd }
    $summary | ConvertTo-Json -Depth 8 | Set-Content -Path (Join-Path $script:OutputDir "summary.json") -Encoding UTF8
}

$stageMetrics = @()
try {
    New-FieldRun $script:ResolvedJarPath $Port scale
    $script:RunId = $script:Field.RunId
    $script:OutputDir = $script:Field.Root
    $script:Token = $script:Field.Token
    $DevicePrefix += $script:RunId.Substring(0, 16) + '-'
    Write-RunInfo
    Start-FieldBoot $StartupTimeoutSeconds
    Sample-Resources "start"
    Create-DevicesTo 10
    $stageA = Assert-FullStage "10k" 10 10000
    $stageMetrics += $stageA.Metric
    Sample-Resources "after-10k"
    Create-DevicesTo 50
    $stageB = Assert-FullStage "50k" 50 50000
    $stageMetrics += $stageB.Metric
    Sample-Resources "after-50k"
    Create-DevicesTo $Devices
    $stageC = Assert-FullStage "100k" $Devices $Points
    $stageMetrics += $stageC.Metric
    Sample-Resources "after-100k"
    $cursorAfterSoak = Run-Soak $stageC.Cursor
    Run-RecoveryChecks $cursorAfterSoak
    Sample-Resources "end"
} catch {
    if ($script:Field -and $script:Field.Boot -and $script:Field.Boot.Process.HasExited) { $script:ProcessCrashes += 1 }
    Write-Fail 'realtime scale soak' "检查失败，行号 $($_.InvocationInfo.ScriptLineNumber)"
} finally {
    try { Cleanup-ScaleDevices } catch { Write-Fail 'cleanup' '临时配置未确认清空' }
    try { Close-FieldRun } catch { Write-Fail 'backend cleanup' '子进程或资源收尾异常' }
    $script:Token = $null
    if ($script:OutputDir) {
        try { Write-Outputs $stageMetrics } catch { Write-Fail 'write outputs' '写入报告失败' }
    }
}

if ($script:FailureCount -eq 0 -and $script:Http5xx -eq 0 -and $script:JsonFailures -eq 0 -and $script:ProcessCrashes -eq 0) {
    Write-Host "REALTIME SCALE SOAK PASSED"
    Write-Host "[METRIC] outputDir=$script:OutputDir"
    exit 0
}
Write-Host "REALTIME SCALE SOAK FAILED"
Write-Host "[METRIC] outputDir=$script:OutputDir"
exit 1
