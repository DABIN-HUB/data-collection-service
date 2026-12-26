param(
    [string]$JarPath = "",
    [ValidateRange(0, 65535)][int]$Port = 0,
    [ValidateRange(1, 600)][int]$StartupTimeoutSeconds = 90
)

Set-StrictMode -Version 2.0
$ErrorActionPreference = "Stop"

. (Join-Path $PSScriptRoot 'FieldSmokeIsolation.ps1')
$script:RepoRoot = Split-Path -Parent $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($JarPath)) {
    $JarPath = Join-Path $script:RepoRoot "collector-boot/target/data-collection-service-0.0.1-SNAPSHOT.jar"
}
$script:ResolvedJarPath = [System.IO.Path]::GetFullPath($JarPath)
$script:Token = $null
$script:SmokePointId = "smoke-point-1"
$script:SmokePointCode = "smoke_point_1"
$script:FailureCount = 0

function Write-Pass([string]$Name, [string]$Message = "") {
    if ([string]::IsNullOrWhiteSpace($Message)) {
        Write-Host "[PASS] $Name"
    } else {
        Write-Host "[PASS] $Name - $Message"
    }
}

function Write-Degraded([string]$Name, [string]$Message = "") {
    if ([string]::IsNullOrWhiteSpace($Message)) {
        Write-Host "[DEGRADED] $Name"
    } else {
        Write-Host "[DEGRADED] $Name - $Message"
    }
}

function Write-Fail([string]$Name, [string]$Message) {
    $script:FailureCount += 1
    Write-Host "[FAIL] $Name - $Message"
}

function Fail-Smoke([string]$Name, [string]$Message) {
    Write-Fail $Name $Message
    throw "${Name}: $Message"
}

function Assert-True([bool]$Condition, [string]$Name, [string]$Message) {
    if (-not $Condition) {
        Fail-Smoke $Name $Message
    }
}

function Assert-StatusCode($Response, [int]$Expected, [string]$Name) {
    if ($Response.StatusCode -ne $Expected) {
        Fail-Smoke $Name "expected HTTP $Expected, actual HTTP $($Response.StatusCode)"
    }
}

function Assert-StatusCodeIn($Response, [int[]]$Expected, [string]$Name) {
    if ($Expected -notcontains $Response.StatusCode) {
        Fail-Smoke $Name "expected HTTP $($Expected -join '/'), actual HTTP $($Response.StatusCode)"
    }
}

function Get-JsonProperty($Object, [string]$Name) {
    if ($null -eq $Object) {
        return $null
    }
    $property = $Object.PSObject.Properties[$Name]
    if ($null -eq $property) {
        return $null
    }
    return ,$property.Value
}

function Has-JsonProperty($Object, [string]$Name) {
    if ($null -eq $Object) {
        return $false
    }
    return $null -ne $Object.PSObject.Properties[$Name]
}

function Convert-ToJsonBody($Text) {
    if ([string]::IsNullOrWhiteSpace($Text)) {
        return $null
    }
    try {
        return $Text | ConvertFrom-Json -ErrorAction Stop
    } catch {
        return $null
    }
}

function Invoke-SmokeRequest(
    [string]$Name,
    [string]$Path,
    [string]$Method = "GET",
    [AllowNull()][string]$TokenValue = $script:Token,
    [AllowNull()]$Body = $null,
    [int]$TimeoutSeconds = 15,
    [string]$RequestId = ""
) {
    $headers = @{ "Accept" = "application/json" }
    if (-not [string]::IsNullOrWhiteSpace($TokenValue)) {
        $headers["X-Collector-Token"] = $TokenValue
    }
    if ([string]::IsNullOrWhiteSpace($RequestId)) {
        $RequestId = "real-smoke-$Name-$([Guid]::NewGuid().ToString('N'))"
    }
    $headers["X-Request-Id"] = $RequestId

    $jsonBody = if ($null -ne $Body) { $Body | ConvertTo-Json -Depth 30 }
    $response = Invoke-FieldHttp $Path $Method $headers $jsonBody $TimeoutSeconds
    return [pscustomobject]@{
        Name = $Name
        Path = $Path
        Method = $Method
        StatusCode = $response.StatusCode
        Body = $response.Body
        BodyText = $response.Body
        Json = Convert-ToJsonBody $response.Body
        ContentType = $response.ContentType
        RequestId = $RequestId
    }
}
function Assert-Json($Response, [string]$Name) {
    Assert-True ($null -ne $Response.Json) $Name "response body is not valid JSON"
}

function Assert-ApiResultSuccess($Response, [string]$Name, [bool]$RequireCode = $true) {
    Assert-StatusCode $Response 200 $Name
    Assert-Json $Response $Name
    $code = Get-JsonProperty $Response.Json "code"
    $status = [string](Get-JsonProperty $Response.Json "status")
    if ($RequireCode) {
        Assert-True ($code -eq 200) $Name "expected ApiResult.code=200, actual '$code'"
    } else {
        Assert-True (($code -eq 200) -or ($status -eq "success")) $Name "expected ApiResult success, actual code='$code' status='$status'"
    }
    Assert-True (Has-JsonProperty $Response.Json "data") $Name "expected ApiResult.data"
}

function Get-ApiData($Response) {
    return Get-JsonProperty $Response.Json "data"
}

function Get-ArrayCount($Value) {
    if ($null -eq $Value) {
        return 0
    }
    if ($Value -is [System.Array]) {
        return $Value.Count
    }
    if ($Value -is [System.Collections.ICollection]) {
        return $Value.Count
    }
    return 0
}

function To-Array($Value) {
    if ($null -eq $Value) {
        return @()
    }
    if ($Value -is [System.Array]) {
        return @($Value)
    }
    if ($Value -is [System.Collections.IEnumerable] -and -not ($Value -is [string])) {
        return @($Value)
    }
    return @($Value)
}

function Find-DeviceById($Devices, [string]$DeviceId) {
    foreach ($item in (To-Array $Devices)) {
        $candidate = Get-JsonProperty $item "deviceId"
        if ([string]::IsNullOrWhiteSpace($candidate)) {
            $candidate = Get-JsonProperty $item "id"
        }
        if ($candidate -eq $DeviceId) {
            return $item
        }
    }
    return $null
}

function Assert-RawAggregate($Response, [string]$Name) {
    Assert-StatusCode $Response 200 $Name
    Assert-Json $Response $Name
    Assert-True (([string](Get-JsonProperty $Response.Json "status")) -eq "success") $Name "expected raw status=success"
    Assert-True (Has-JsonProperty $Response.Json "deviceCount") $Name "expected raw deviceCount"
    Assert-True (Has-JsonProperty $Response.Json "dataCount") $Name "expected raw dataCount"
    Assert-True (Has-JsonProperty $Response.Json "devices") $Name "expected raw devices"
    Assert-True (Has-JsonProperty $Response.Json "timestamp") $Name "expected raw timestamp"
    Assert-True (-not (Has-JsonProperty $Response.Json "code")) $Name "RAW DTO must not be ApiResult envelope"
}

function Find-CompactRow($Rows, [string]$DeviceId, [string]$PointId) {
    foreach ($item in (To-Array $Rows)) {
        if ((Get-JsonProperty $item "deviceId") -eq $DeviceId -and (Get-JsonProperty $item "pointId") -eq $PointId) {
            return $item
        }
    }
    return $null
}

function Assert-CompactAggregate($Response, [string]$Name) {
    Assert-StatusCode $Response 200 $Name
    Assert-Json $Response $Name
    Assert-True (([string](Get-JsonProperty $Response.Json "status")) -eq "success") $Name "expected raw status=success"
    Assert-True (Has-JsonProperty $Response.Json "deviceCount") $Name "expected deviceCount"
    Assert-True (Has-JsonProperty $Response.Json "dataCount") $Name "expected dataCount"
    Assert-True (Has-JsonProperty $Response.Json "rows") $Name "expected rows"
    Assert-True (Has-JsonProperty $Response.Json "devices") $Name "expected devices"
    Assert-True (Has-JsonProperty $Response.Json "timestamp") $Name "expected timestamp"
    Assert-True (-not (Has-JsonProperty $Response.Json "code")) $Name "RAW DTO must not be ApiResult envelope"
}

function Assert-CompactCursor($Response, [string]$Name) {
    Assert-True (Has-JsonProperty $Response.Json "snapshotId") $Name "expected snapshotId"
    Assert-True (Has-JsonProperty $Response.Json "configEpoch") $Name "expected configEpoch"
    Assert-True (Has-JsonProperty $Response.Json "revision") $Name "expected revision"
    Assert-True (-not [string]::IsNullOrWhiteSpace([string](Get-JsonProperty $Response.Json "snapshotId"))) $Name "snapshotId must not be blank"
    Assert-True (([long](Get-JsonProperty $Response.Json "configEpoch")) -ge 1) $Name "configEpoch must be >= 1"
    Assert-True (([long](Get-JsonProperty $Response.Json "revision")) -ge 0) $Name "revision must be >= 0"
}

function Build-DeltaPath([string]$BasePath, $Cursor) {
    $snapshotId = [System.Uri]::EscapeDataString([string](Get-JsonProperty $Cursor "snapshotId"))
    $configEpoch = [System.Uri]::EscapeDataString([string](Get-JsonProperty $Cursor "configEpoch"))
    $revision = [System.Uri]::EscapeDataString([string](Get-JsonProperty $Cursor "revision"))
    return "${BasePath}?snapshotId=$snapshotId&configEpoch=$configEpoch&sinceRevision=$revision"
}

function Assert-CompactDelta($Response, [string]$Name, [bool]$ExpectedReset, [string]$ExpectedReason = "") {
    Assert-StatusCode $Response 200 $Name
    Assert-Json $Response $Name
    Assert-True (([string](Get-JsonProperty $Response.Json "status")) -eq "success") $Name "expected status=success"
    Assert-True (-not (Has-JsonProperty $Response.Json "code")) $Name "RAW DTO must not be ApiResult envelope"
    Assert-True (([bool](Get-JsonProperty $Response.Json "resetRequired")) -eq $ExpectedReset) $Name "unexpected resetRequired"
    Assert-True (Has-JsonProperty $Response.Json "snapshotId") $Name "expected snapshotId"
    Assert-True (Has-JsonProperty $Response.Json "configEpoch") $Name "expected configEpoch"
    Assert-True (Has-JsonProperty $Response.Json "fromRevision") $Name "expected fromRevision"
    Assert-True (Has-JsonProperty $Response.Json "revision") $Name "expected revision"
    Assert-True (Has-JsonProperty $Response.Json "changedCount") $Name "expected changedCount"
    Assert-True (Has-JsonProperty $Response.Json "rows") $Name "expected rows"
    if ($ExpectedReset) {
        if (-not [string]::IsNullOrWhiteSpace($ExpectedReason)) {
            Assert-True (([string](Get-JsonProperty $Response.Json "resetReason")) -eq $ExpectedReason) $Name "expected resetReason=$ExpectedReason"
        }
        Assert-True (([int](Get-JsonProperty $Response.Json "changedCount")) -eq 0) $Name "reset delta changedCount must be 0"
        Assert-True ((Get-ArrayCount (Get-JsonProperty $Response.Json "rows")) -eq 0) $Name "reset delta rows must be empty"
    } else {
        Assert-True (([int](Get-JsonProperty $Response.Json "changedCount")) -eq (Get-ArrayCount (Get-JsonProperty $Response.Json "rows"))) $Name "changedCount must match rows count"
    }
}

function Assert-CompactDeviceResponse($Response, [string]$Name) {
    Assert-StatusCode $Response 200 $Name
    Assert-Json $Response $Name
    Assert-True (([string](Get-JsonProperty $Response.Json "status")) -eq "success") $Name "expected raw status=success"
    Assert-True ((Get-JsonProperty $Response.Json "deviceId") -eq $script:SmokeDeviceId) $Name "wrong deviceId"
    Assert-True (([int](Get-JsonProperty $Response.Json "dataCount")) -eq 1) $Name "expected dataCount=1"
    Assert-True (Has-JsonProperty $Response.Json "rows") $Name "expected rows"
    Assert-True (@(To-Array (Get-JsonProperty $Response.Json "rows")).Count -eq 1) $Name "expected rows count=1"
    Assert-True (-not (Has-JsonProperty $Response.Json "code")) $Name "RAW DTO must not be ApiResult envelope"
}

function Assert-CompactRowFieldBoundary($Row, [string]$Name) {
    Assert-True ($null -ne $Row) $Name "compact row missing"
    Assert-True ((Get-JsonProperty $Row "pointId") -eq $script:SmokePointId) $Name "wrong pointId"
    Assert-True ((Get-JsonProperty $Row "deviceId") -eq $script:SmokeDeviceId) $Name "wrong deviceId"
    foreach ($field in @("additionalConfig", "metadata", "currentCollectionInterval", "stableCount", "lastValue", "changeRate", "lastAdjustTime", "createTime", "updateTime", "remark", "processorName", "deviceName")) {
        Assert-True (-not (Has-JsonProperty $Row $field)) $Name "compact row must not contain $field"
    }
}

function Assert-DashboardEndpoint($Response, [string]$Name, [bool]$AllowDegraded = $false) {
    Assert-True ($Response.StatusCode -ne 404) $Name "route returned 404"
    Assert-True ($Response.StatusCode -ne 401 -and $Response.StatusCode -ne 403) $Name "auth failed with HTTP $($Response.StatusCode)"
    Assert-True ($Response.StatusCode -lt 500 -and $Response.StatusCode -ge 200) $Name "unexpected HTTP $($Response.StatusCode)"
    Assert-Json $Response $Name
    $status = [string](Get-JsonProperty $Response.Json "status")
    if ($AllowDegraded -and ($status -eq "disabled" -or $status -eq "error")) {
        Write-Degraded $Name $([string](Get-JsonProperty $Response.Json "message"))
    } else {
        Write-Pass $Name "HTTP $($Response.StatusCode) JSON"
    }
}

function Resolve-AssetUrl([string]$AssetPath) {
    $base = [Uri]"$($script:Field.BaseUrl)/desktop/index.html"
    $url = [Uri]::new($base, $AssetPath)
    if (-not $url.AbsoluteUri.StartsWith("$($script:Field.BaseUrl)/desktop/", [StringComparison]::Ordinal)) {
        throw '禁止加载隔离后端以外的页面资源'
    }
    return $url.PathAndQuery.Substring('/collector'.Length)
}

function Invoke-AssetRequest([string]$Name, [string]$AssetUrl) {
    return Invoke-SmokeRequest $Name $AssetUrl 'GET' ''
}
function Build-SmokePayload() {
    return @{
        device = @{
            id = $script:SmokeDeviceId
            deviceId = $script:SmokeDeviceId
            deviceName = "Smoke Local HTTP"
            protocolType = "HTTP"
            connectionType = "HTTP"
            ipAddress = "127.0.0.1"
            port = 9
            collectionInterval = 5000
            status = "OFFLINE"
            configSource = "local"
            temporaryConfig = $true
        }
        connection = @{
            connectionType = "HTTP"
            connectionKey = $script:SmokeDeviceId
            deviceId = $script:SmokeDeviceId
            host = "127.0.0.1"
            port = 9
            url = "http://127.0.0.1:9/smoke"
            connectTimeoutMs = 500
            readTimeoutMs = 500
            writeTimeoutMs = 500
            retries = 0
            extJson = @{
                configSource = "local"
                temporaryConfig = $true
                healthCheckPath = "/smoke"
                method = "GET"
            }
        }
        points = @(
            @{
                pointId = $script:SmokePointId
                pointCode = $script:SmokePointCode
                pointName = "Smoke Point"
                deviceId = $script:SmokeDeviceId
                address = "/value"
                dataType = "DOUBLE"
                readWrite = "R"
                collectionMode = "MANUAL"
                status = 1
                cacheEnabled = 1
                alarmEnabled = 0
                baseCollectionInterval = 5000
                currentCollectionInterval = 5000
                minCollectionInterval = 1000
                maxCollectionInterval = 60000
                pointChangeThreshold = 0.01
                additionalConfig = @{
                    configSource = "local"
                    temporaryConfig = $true
                    reportEnabled = $false
                }
            }
        )
        overwrite = $false
        baseRevision = 0
        startAfterSave = $false
    }
}

function Cleanup-SmokeDevice([bool]$VerifyCleanup = $false) {
    if (-not $script:Field -or -not $script:Field.Devices.ContainsKey($script:SmokeDeviceId)) { return }
    Remove-FieldDevice $script:SmokeDeviceId
    Assert-FieldEmpty
    Write-Pass 'cleanup smoke device' '本轮设备按修订删除，已回读空清单'
    if ($VerifyCleanup) {
        $readAfter = Invoke-SmokeRequest 'cleanup-readback' "/api/config/local/device/$($script:SmokeDeviceId)"
        Assert-StatusCode $readAfter 400 '已删除的本地设备不可读'
        $aggregateAfterCleanup = Invoke-SmokeRequest "aggregate-after-cleanup" "/api/data/realtime" "GET" $Token $null 15
        Assert-RawAggregate $aggregateAfterCleanup "aggregate after cleanup"
        $devices = To-Array (Get-JsonProperty $aggregateAfterCleanup.Json "devices")
        Assert-True ($null -eq (Find-DeviceById $devices $script:SmokeDeviceId)) "aggregate after cleanup" "smoke device still present"
        Write-Pass "aggregate after cleanup" "smoke device absent"
        $compactAfterCleanup = Invoke-SmokeRequest "compact-aggregate-after-cleanup" "/api/data/realtime/compact" "GET" $Token $null 15
        Assert-CompactAggregate $compactAfterCleanup "compact aggregate after cleanup"
        $compactRows = To-Array (Get-JsonProperty $compactAfterCleanup.Json "rows")
        Assert-True ($null -eq (Find-CompactRow $compactRows $script:SmokeDeviceId $script:SmokePointId)) "compact aggregate after cleanup" "smoke point still present"
        Assert-True ($null -eq (Find-DeviceById (Get-JsonProperty $compactAfterCleanup.Json "devices") $script:SmokeDeviceId)) "compact aggregate after cleanup" "smoke device status still present"
        Write-Pass "compact aggregate after cleanup" "smoke rows absent"
    }
}
function Assert-Jar() {
    Assert-FieldPath $script:ResolvedJarPath
    Assert-True (Test-Path -LiteralPath $script:ResolvedJarPath -PathType Leaf) "executable jar" "jar not found: $script:ResolvedJarPath"
    $name = [System.IO.Path]::GetFileName($script:ResolvedJarPath)
    Assert-True (-not ($name -like "original-*")) "executable jar" "must not start original jar: $name"
    Assert-True (-not ($name -like "*.original")) "executable jar" "must not start *.original jar: $name"
    Write-Pass "executable jar" $name
}

function Assert-AccessLogSingleAggregate([string]$RequestId) {
    $deadline = (Get-Date).AddSeconds(5)
    $matches = @()
    while ((Get-Date) -lt $deadline) {
        if (Test-Path $script:StdoutLog) {
            $lines = Get-Content -Encoding UTF8 -LiteralPath $script:StdoutLog -ErrorAction SilentlyContinue
            $matches = @($lines | Where-Object { $_ -like "*$RequestId*" -and $_ -like "*/api/data/realtime*" })
            if ($matches.Count -gt 0) {
                break
            }
        }
        Start-Sleep -Milliseconds 250
    }
    Assert-True ($matches.Count -eq 1) "aggregate access log" "expected 1 access log entry for aggregate request, actual $($matches.Count)"
    Write-Pass "aggregate access log" "1 client HTTP GET /api/data/realtime"
}

function Run-Smoke() {
    Assert-Jar
    New-FieldRun $script:ResolvedJarPath $Port console
    $script:Token = $script:Field.Token
    $script:SmokeDeviceId = "smoke-http-$($script:Field.RunId)"
    Start-FieldBoot $StartupTimeoutSeconds
    $script:StdoutLog = $script:Field.Boot.StandardOutput

    $health = Invoke-SmokeRequest "public-health" "/health" "GET" "" $null 15
    Assert-StatusCode $health 200 "public health"
    Assert-Json $health "public health"
    Write-Pass "public health" "JSON status=$(Get-JsonProperty $health.Json 'status')"

    $actuator = Invoke-SmokeRequest "actuator-health" "/actuator/health" "GET" "" $null 15
    Assert-StatusCodeIn $actuator @(200, 503) "actuator health"
    Assert-Json $actuator "actuator health"
    Assert-True (Has-JsonProperty $actuator.Json "status") "actuator health" "expected status field"
    Write-Pass "actuator health" "status=$(Get-JsonProperty $actuator.Json 'status')"

    $index = Invoke-SmokeRequest "desktop-index" "/desktop/index.html" "GET" "" $null 15
    Assert-StatusCode $index 200 "desktop index"
    Assert-True ($index.BodyText.Length -gt 0) "desktop index" "body is empty"
    Assert-True (($index.ContentType -like "*html*" -or $index.BodyText -like "*<html*")) "desktop index" "expected HTML content"
    Assert-True (($index.BodyText -like "*id=`"app`"*" -or $index.BodyText -like "*type=`"module`"*")) "desktop index" "missing Vue app root or module script"
    Write-Pass "desktop index" "HTTP 200 HTML"

    $jsMatch = [regex]::Match($index.BodyText, '<script[^>]+src="([^"]+\.js)"')
    $cssMatch = [regex]::Match($index.BodyText, '<link[^>]+href="([^"]+\.css)"')
    Assert-True $jsMatch.Success "desktop js asset" "index.html did not reference a JS asset"
    Assert-True $cssMatch.Success "desktop css asset" "index.html did not reference a CSS asset"
    $js = Invoke-AssetRequest "desktop-js-asset" (Resolve-AssetUrl $jsMatch.Groups[1].Value)
    Assert-StatusCode $js 200 "desktop js asset"
    Assert-True ($js.BodyText.Length -gt 0) "desktop js asset" "asset body is empty"
    Write-Pass "desktop js asset" "$($js.BodyText.Length) bytes"
    $css = Invoke-AssetRequest "desktop-css-asset" (Resolve-AssetUrl $cssMatch.Groups[1].Value)
    Assert-StatusCode $css 200 "desktop css asset"
    Assert-True ($css.BodyText.Length -gt 0) "desktop css asset" "asset body is empty"
    Write-Pass "desktop css asset" "$($css.BodyText.Length) bytes"

    $noToken = Invoke-SmokeRequest "unauthorized-api" "/api/data/realtime" "GET" "" $null 15
    Assert-StatusCode $noToken 401 "unauthorized API rejected"
    Write-Pass "unauthorized API rejected" "HTTP 401"
    $invalidToken = Invoke-SmokeRequest "invalid-token-api" "/api/data/realtime" "GET" "invalid-smoke-token" $null 15
    Assert-StatusCode $invalidToken 401 "invalid token rejected"
    Write-Pass "invalid token rejected" "HTTP 401"
    $compactNoToken = Invoke-SmokeRequest "compact-unauthorized-api" "/api/data/realtime/compact" "GET" "" $null 15
    Assert-StatusCode $compactNoToken 401 "compact unauthorized API rejected"
    Write-Pass "compact unauthorized API rejected" "HTTP 401"
    $validToken = Invoke-SmokeRequest "valid-token-api" "/api/data/realtime" "GET" $Token $null 15
    Assert-True ($validToken.StatusCode -ne 401 -and $validToken.StatusCode -ne 403) "valid token accepted" "HTTP $($validToken.StatusCode)"
    Assert-RawAggregate $validToken "valid token accepted"
    Write-Pass "valid token accepted" "HTTP $($validToken.StatusCode) raw aggregate"
    $compactValidToken = Invoke-SmokeRequest "compact-valid-token-api" "/api/data/realtime/compact" "GET" $Token $null 15
    Assert-True ($compactValidToken.StatusCode -ne 401 -and $compactValidToken.StatusCode -ne 403) "compact valid token accepted" "HTTP $($compactValidToken.StatusCode)"
    Assert-CompactAggregate $compactValidToken "compact valid token accepted"
    Write-Pass "compact valid token accepted" "HTTP $($compactValidToken.StatusCode) raw compact aggregate"

    $monitorNoToken = Invoke-SmokeRequest "monitor-no-token" "/monitor/runtime" "GET" "" $null 15
    Assert-StatusCode $monitorNoToken 401 "monitor auth without token"
    Write-Pass "monitor auth without token" "HTTP 401"
    $monitorWithToken = Invoke-SmokeRequest "monitor-with-token" "/monitor/runtime" "GET" $Token $null 15
    Assert-DashboardEndpoint $monitorWithToken "monitor auth with token" $false

    $configDevices = Invoke-SmokeRequest "config-devices" "/api/config/devices" "GET" $Token $null 15
    Assert-ApiResultSuccess $configDevices "ApiResult config devices" $true
    Write-Pass "ApiResult config devices" "code=200 data present"

    $aggregateBaseline = Invoke-SmokeRequest "aggregate-baseline" "/api/data/realtime" "GET" $Token $null 15
    Assert-RawAggregate $aggregateBaseline "RAW aggregate baseline"
    $baselineDeviceCount = [int](Get-JsonProperty $aggregateBaseline.Json "deviceCount")
    $baselineDataCount = [int](Get-JsonProperty $aggregateBaseline.Json "dataCount")
    $baselineDevicesCount = Get-ArrayCount (Get-JsonProperty $aggregateBaseline.Json "devices")
    Write-Pass "RAW aggregate baseline" "status=$(Get-JsonProperty $aggregateBaseline.Json 'status') deviceCount=$baselineDeviceCount dataCount=$baselineDataCount devices=$baselineDevicesCount"
    $compactBaseline = Invoke-SmokeRequest "compact-aggregate-baseline" "/api/data/realtime/compact" "GET" $Token $null 15
    Assert-CompactAggregate $compactBaseline "compact aggregate baseline"
    Assert-CompactCursor $compactBaseline "compact aggregate baseline cursor"
    $compactBaselineDeviceCount = [int](Get-JsonProperty $compactBaseline.Json "deviceCount")
    $compactBaselineDataCount = [int](Get-JsonProperty $compactBaseline.Json "dataCount")
    $compactBaselineRowsCount = Get-ArrayCount (Get-JsonProperty $compactBaseline.Json "rows")
    Write-Pass "compact aggregate baseline" "deviceCount=$compactBaselineDeviceCount dataCount=$compactBaselineDataCount rows=$compactBaselineRowsCount"

    Assert-DashboardEndpoint (Invoke-SmokeRequest "dashboard-config-devices" "/api/config/devices" "GET" $Token $null 15) "dashboard config devices" $false
    Assert-DashboardEndpoint (Invoke-SmokeRequest "dashboard-device-runtime" "/api/device/runtime" "GET" $Token $null 15) "dashboard device runtime" $false
    Assert-DashboardEndpoint (Invoke-SmokeRequest "dashboard-recent-alarms" "/api/data/history/alarms?limit=8" "GET" $Token $null 15) "dashboard recent alarms" $true
    Assert-DashboardEndpoint (Invoke-SmokeRequest "dashboard-report" "/monitor/report" "GET" $Token $null 15) "dashboard report" $false
    Assert-DashboardEndpoint (Invoke-SmokeRequest "dashboard-runtime" "/monitor/runtime" "GET" $Token $null 15) "dashboard runtime" $false
    Assert-DashboardEndpoint (Invoke-SmokeRequest "dashboard-system" "/monitor/system" "GET" $Token $null 15) "dashboard system" $false
    Assert-DashboardEndpoint (Invoke-SmokeRequest "dashboard-cache" "/monitor/cache" "GET" $Token $null 15) "dashboard cache" $false
    Assert-DashboardEndpoint (Invoke-SmokeRequest "dashboard-storage" "/monitor/storage" "GET" $Token $null 15) "dashboard storage" $true
    Assert-DashboardEndpoint (Invoke-SmokeRequest "dashboard-performance" "/monitor/perf/detail" "GET" $Token $null 15) "dashboard performance" $false

    Assert-FieldEmpty
    $payload = Build-SmokePayload
    $create = Invoke-SmokeRequest "create-local-device" "/api/config/local/devices" "POST" $Token $payload 20
    Assert-ApiResultSuccess $create "create local device" $true
    Register-FieldDevice $script:SmokeDeviceId $create
    $createdData = Get-ApiData $create
    Assert-True ((Get-JsonProperty $createdData "deviceId") -eq $script:SmokeDeviceId) "create local device" "wrong deviceId"
    Assert-True ([bool](Get-JsonProperty $createdData "temporaryConfig")) "create local device" "temporaryConfig must be true"
    Assert-True (([int](Get-JsonProperty $createdData "pointCount")) -eq 1) "create local device" "pointCount must be 1"
    Assert-True (-not [bool](Get-JsonProperty $createdData "started")) "create local device" "startAfterSave=false must not start device"
    Write-Pass "create local device" "deviceId=$($script:SmokeDeviceId) pointCount=1 started=false"

    $readLocal = Invoke-SmokeRequest "read-local-device" "/api/config/local/device/$($script:SmokeDeviceId)" "GET" $Token $null 15
    Assert-ApiResultSuccess $readLocal "read local device" $true
    $readData = Get-ApiData $readLocal
    Assert-True ((Get-JsonProperty $readData "deviceId") -eq $script:SmokeDeviceId) "read local device" "wrong deviceId"
    Assert-True ($null -ne (Get-JsonProperty $readData "bundle")) "read local device" "bundle missing"
    Write-Pass "read local device" "bundle present"

    $listAfterCreate = Invoke-SmokeRequest "list-config-devices" "/api/config/devices" "GET" $Token $null 15
    Assert-ApiResultSuccess $listAfterCreate "list config devices" $true
    $listData = Get-ApiData $listAfterCreate
    $configRows = To-Array (Get-JsonProperty $listData "devices")
    Assert-True ($null -ne (Find-DeviceById $configRows $script:SmokeDeviceId)) "list config devices" "smoke device not found"
    Write-Pass "list config devices" "contains $($script:SmokeDeviceId)"

    $points = Invoke-SmokeRequest "point-config" "/api/config/device/$($script:SmokeDeviceId)/points?includeAdaptive=true" "GET" $Token $null 15
    Assert-ApiResultSuccess $points "point config" $true
    $pointsData = Get-ApiData $points
    Assert-True ((Get-JsonProperty $pointsData "deviceId") -eq $script:SmokeDeviceId) "point config" "wrong deviceId"
    Assert-True (([int](Get-JsonProperty $pointsData "count")) -eq 1) "point config" "expected count=1"
    $pointRows = To-Array (Get-JsonProperty $pointsData "points")
    Assert-True (@($pointRows | Where-Object { (Get-JsonProperty $_ "pointId") -eq $script:SmokePointId }).Count -eq 1) "point config" "smoke point not found"
    Write-Pass "point config" "count=1 contains $($script:SmokePointId)"

    $deviceRealtime = Invoke-SmokeRequest "device-realtime" "/api/data/device/$($script:SmokeDeviceId)" "GET" $Token $null 15
    Assert-StatusCode $deviceRealtime 200 "device realtime"
    Assert-Json $deviceRealtime "device realtime"
    Assert-True (([string](Get-JsonProperty $deviceRealtime.Json "status")) -eq "success") "device realtime" "expected status=success"
    Assert-True ((Get-JsonProperty $deviceRealtime.Json "deviceId") -eq $script:SmokeDeviceId) "device realtime" "wrong deviceId"
    Assert-True (([int](Get-JsonProperty $deviceRealtime.Json "dataCount")) -eq 1) "device realtime" "expected dataCount=1"
    $realtimeData = Get-JsonProperty $deviceRealtime.Json "data"
    Assert-True (Has-JsonProperty $realtimeData $script:SmokePointId) "device realtime" "smoke point data missing"
    $richRealtimePoint = Get-JsonProperty $realtimeData $script:SmokePointId
    Assert-True (Has-JsonProperty $richRealtimePoint "additionalConfig") "device realtime rich compatibility" "rich point additionalConfig missing"
    Write-Pass "device realtime" "RAW DTO dataCount=1 value may be null"

    $compactDeviceRealtime = Invoke-SmokeRequest "compact-device-realtime" "/api/data/device/$($script:SmokeDeviceId)/compact" "GET" $Token $null 15
    Assert-CompactDeviceResponse $compactDeviceRealtime "compact device realtime"
    Assert-CompactCursor $compactDeviceRealtime "compact device realtime cursor"
    $compactDeviceRows = To-Array (Get-JsonProperty $compactDeviceRealtime.Json "rows")
    $compactDeviceRow = Find-CompactRow $compactDeviceRows $script:SmokeDeviceId $script:SmokePointId
    Assert-CompactRowFieldBoundary $compactDeviceRow "compact device field boundary"
    Write-Pass "compact device realtime" "RAW DTO rows=1 pointId=$($script:SmokePointId)"

    $singlePoint = Invoke-SmokeRequest "single-point-realtime" "/api/data/device/$($script:SmokeDeviceId)/point/$($script:SmokePointId)" "GET" $Token $null 15
    Assert-StatusCode $singlePoint 200 "single point realtime"
    Assert-Json $singlePoint "single point realtime"
    Assert-True (([string](Get-JsonProperty $singlePoint.Json "status")) -eq "success") "single point realtime" "expected status=success"
    Assert-True ((Get-JsonProperty $singlePoint.Json "deviceId") -eq $script:SmokeDeviceId) "single point realtime" "wrong deviceId"
    Assert-True ((Get-JsonProperty $singlePoint.Json "pointId") -eq $script:SmokePointId) "single point realtime" "wrong pointId"
    Assert-True ($null -ne (Get-JsonProperty $singlePoint.Json "data")) "single point realtime" "data missing"
    Write-Pass "single point realtime" "RAW DTO point exists, value may be null"

    $aggregateRequestId = "real-smoke-aggregate-after-create"
    $aggregateAfterCreate = Invoke-SmokeRequest "aggregate-after-create" "/api/data/realtime" "GET" $Token $null 15 $aggregateRequestId
    Assert-RawAggregate $aggregateAfterCreate "aggregate after create"
    $afterDeviceCount = [int](Get-JsonProperty $aggregateAfterCreate.Json "deviceCount")
    $afterDataCount = [int](Get-JsonProperty $aggregateAfterCreate.Json "dataCount")
    $aggregateDevices = To-Array (Get-JsonProperty $aggregateAfterCreate.Json "devices")
    $smokeAggregateDevice = Find-DeviceById $aggregateDevices $script:SmokeDeviceId
    Assert-True ($null -ne $smokeAggregateDevice) "aggregate after create" "smoke device missing"
    Assert-True (([string](Get-JsonProperty $smokeAggregateDevice "status")) -eq "success") "aggregate after create" "inner device status must be success"
    Assert-True (([int](Get-JsonProperty $smokeAggregateDevice "dataCount")) -eq 1) "aggregate after create" "inner dataCount must be 1"
    Assert-True ($afterDeviceCount -ge $baselineDeviceCount) "aggregate after create" "deviceCount decreased from baseline"
    Assert-True ($afterDataCount -ge $baselineDataCount) "aggregate after create" "dataCount decreased from baseline"
    Write-Pass "aggregate after create" "contains smoke device; baseline deviceCount=$baselineDeviceCount after=$afterDeviceCount"
    Assert-AccessLogSingleAggregate $aggregateRequestId

    $compactAggregateAfterCreate = Invoke-SmokeRequest "compact-aggregate-after-create" "/api/data/realtime/compact" "GET" $Token $null 15
    Assert-CompactAggregate $compactAggregateAfterCreate "compact aggregate after create"
    Assert-CompactCursor $compactAggregateAfterCreate "compact aggregate after create cursor"
    $compactAggregateRows = To-Array (Get-JsonProperty $compactAggregateAfterCreate.Json "rows")
    $compactAggregateRow = Find-CompactRow $compactAggregateRows $script:SmokeDeviceId $script:SmokePointId
    Assert-CompactRowFieldBoundary $compactAggregateRow "compact aggregate field boundary"
    $compactAggregateDevice = Find-DeviceById (Get-JsonProperty $compactAggregateAfterCreate.Json "devices") $script:SmokeDeviceId
    Assert-True ($null -ne $compactAggregateDevice) "compact aggregate after create" "smoke device status missing"
    Assert-True (([string](Get-JsonProperty $compactAggregateDevice "status")) -eq "success") "compact aggregate after create" "inner device status must be success"
    Assert-True (([int](Get-JsonProperty $compactAggregateDevice "dataCount")) -eq 1) "compact aggregate after create" "inner device dataCount must be 1"
    Write-Pass "compact aggregate after create" "rows contains smoke point and devices contains smoke status"

    $aggregateEmptyDeltaPath = Build-DeltaPath "/api/data/realtime/compact/delta" $compactAggregateAfterCreate.Json
    $aggregateEmptyDelta = Invoke-SmokeRequest "compact-aggregate-empty-delta" $aggregateEmptyDeltaPath "GET" $Token $null 15
    Assert-CompactDelta $aggregateEmptyDelta "compact aggregate empty delta" $false
    Assert-True (([int](Get-JsonProperty $aggregateEmptyDelta.Json "changedCount")) -eq 0) "compact aggregate empty delta" "expected changedCount=0"
    Write-Pass "compact aggregate empty delta" "changedCount=0 resetRequired=false"

    $deviceEmptyDeltaPath = Build-DeltaPath "/api/data/device/$($script:SmokeDeviceId)/compact/delta" $compactDeviceRealtime.Json
    $deviceEmptyDelta = Invoke-SmokeRequest "compact-device-empty-delta" $deviceEmptyDeltaPath "GET" $Token $null 15
    Assert-CompactDelta $deviceEmptyDelta "compact device empty delta" $false
    Assert-True (([string](Get-JsonProperty $deviceEmptyDelta.Json "deviceId")) -eq $script:SmokeDeviceId) "compact device empty delta" "wrong deviceId"
    Assert-True (([int](Get-JsonProperty $deviceEmptyDelta.Json "changedCount")) -eq 0) "compact device empty delta" "expected changedCount=0"
    Write-Pass "compact device empty delta" "changedCount=0 resetRequired=false"

    $wrongSnapshotDelta = Invoke-SmokeRequest "compact-wrong-snapshot-delta" "/api/data/realtime/compact/delta?snapshotId=invalid-smoke-snapshot&configEpoch=$([string](Get-JsonProperty $compactAggregateAfterCreate.Json 'configEpoch'))&sinceRevision=$([string](Get-JsonProperty $compactAggregateAfterCreate.Json 'revision'))" "GET" $Token $null 15
    Assert-CompactDelta $wrongSnapshotDelta "compact wrong snapshot delta" $true "SNAPSHOT_MISMATCH"
    Write-Pass "compact wrong snapshot delta" "resetRequired=true"

    $updatePayload = Build-SmokePayload
    $updatePayload.points[0].pointName = "Smoke Point Updated"
    $updatePayload.baseRevision = Take-FieldRevision $script:SmokeDeviceId
    $update = Invoke-SmokeRequest "update-local-device" "/api/config/local/device/$($script:SmokeDeviceId)" "PUT" $Token $updatePayload 20
    Assert-ApiResultSuccess $update "update local device" $true
    Register-FieldDevice $script:SmokeDeviceId $update
    Write-Pass "update local device" "pointName changed for config invalidation"

    $configChangedDelta = Invoke-SmokeRequest "compact-config-changed-delta" $aggregateEmptyDeltaPath "GET" $Token $null 15
    Assert-CompactDelta $configChangedDelta "compact config changed delta" $true "CONFIG_CHANGED"
    Write-Pass "compact config changed delta" "resetRequired=true resetReason=CONFIG_CHANGED"

    $fullAfterConfigChange = Invoke-SmokeRequest "compact-full-after-config-change" "/api/data/realtime/compact" "GET" $Token $null 15
    Assert-CompactAggregate $fullAfterConfigChange "compact full after config change"
    Assert-CompactCursor $fullAfterConfigChange "compact full after config change cursor"
    $rowAfterConfigChange = Find-CompactRow (Get-JsonProperty $fullAfterConfigChange.Json "rows") $script:SmokeDeviceId $script:SmokePointId
    Assert-True (([string](Get-JsonProperty $rowAfterConfigChange "pointName")) -eq "Smoke Point Updated") "compact full after config change" "updated pointName not visible"
    Write-Pass "compact full after config change" "updated pointName visible"

    $summary = Invoke-SmokeRequest "device-summary" "/api/data/devices" "GET" $Token $null 15
    Assert-StatusCode $summary 200 "device summary"
    Assert-Json $summary "device summary"
    Assert-True (([string](Get-JsonProperty $summary.Json "status")) -eq "success") "device summary" "expected status=success"
    $summaryDevice = Find-DeviceById (Get-JsonProperty $summary.Json "devices") $script:SmokeDeviceId
    Assert-True ($null -ne $summaryDevice) "device summary" "smoke device missing"
    Assert-True (([int](Get-JsonProperty $summaryDevice "pointCount")) -eq 1) "device summary" "expected pointCount=1"
    Write-Pass "device summary" "contains smoke device pointCount=1"

    $opsLogs = Invoke-SmokeRequest "ops-logs" "/api/ops/logs?limit=20" "GET" $Token $null 15
    Assert-ApiResultSuccess $opsLogs "ops logs" $true
    Write-Pass "ops logs" "ApiResult data contract valid"

    Cleanup-SmokeDevice $true
}

try {
    Run-Smoke
} catch {
    Write-Fail 'real backend smoke' "检查失败，行号 $($_.InvocationInfo.ScriptLineNumber)；禁止重试提交结果不明的变更"
} finally {
    try { Cleanup-SmokeDevice } catch { Write-Fail 'cleanup' '归属、修订或清理回读异常' }
    try { Close-FieldRun } catch { Write-Fail 'backend cleanup' '进程或资源收尾异常' }
    $script:Token = $null
}

if ($script:FailureCount -eq 0) {
    Write-Host "REAL BACKEND SMOKE PASSED"
    exit 0
}
Write-Host "REAL BACKEND SMOKE FAILED"
exit 1
