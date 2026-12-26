[CmdletBinding()]
param(
    [switch]$ApprovedReadOnly,
    [string]$ServerHost,
    [ValidateRange(1, 65535)][int]$Port = 502,
    [ValidateRange(0, 255)][int]$UnitId = 1,
    [ValidateRange(1, 9999)][int]$StartRegister,
    [ValidateRange(1, 9999)][int]$PointCount,
    [ValidateRange(1, 3600000)][int]$SampleIntervalMs = 1500,
    [ValidateSet('INT16', 'UINT16', 'INT32', 'UINT32', 'FLOAT', 'FLOAT32', 'DOUBLE', 'FLOAT64')]
    [string]$DataType = 'UINT16',
    [ValidateSet('BIG_ENDIAN', 'LITTLE_ENDIAN')][string]$ByteOrder = 'BIG_ENDIAN'
)

$ErrorActionPreference = 'Stop'
# 无独立只读许可时不做连接预探测；明确指定实际设备和允许读取的点位区间。
if (-not $ApprovedReadOnly -or -not $ServerHost -or -not $StartRegister -or -not $PointCount) {
    throw '须先取得只读授权，显式指定 ApprovedReadOnly、ServerHost、StartRegister 和 PointCount。'
}
if ($ServerHost -cnotmatch '\A[0-9A-Za-z][0-9A-Za-z.-]{0,252}\z' -or
    [Uri]::CheckHostName($ServerHost) -notin @('Dns', 'IPv4')) {
    throw 'ServerHost 必须为经过授权的 IPv4 地址或主机名。'
}
$DataType = $DataType.ToUpperInvariant()
$ByteOrder = $ByteOrder.ToUpperInvariant()
# 原用例逐寄存器递增点位，多字类型末点的所有寄存器也必须在授权范围内。
$width = if ($DataType -in @('DOUBLE', 'FLOAT64')) { 4 } elseif ($DataType -in @('INT16', 'UINT16')) { 1 } else { 2 }
$lastRegister = $StartRegister + $PointCount + $width - 2
if ($lastRegister -gt 9999) { throw '完整保持寄存器范围必须位于 1 至 9999。' }

$module = 'collector-protocol-modbus'
$class = 'com.wangbin.collector.core.collector.protocol.modbus.ModbusTcpCollectorRealServerIT'
$method = 'shouldReadChangingHoldingRegistersFromConfiguredRealServer'
$runId = [Guid]::NewGuid().ToString('N')
$properties = [ordered]@{
    'modbus.real.run-id' = $runId
    'modbus.real.enabled' = 'true'
    'modbus.real.host' = $ServerHost
    'modbus.real.port' = $Port
    'modbus.real.unit-id' = $UnitId
    'modbus.real.start-register' = $StartRegister
    'modbus.real.point-count' = $PointCount
    'modbus.real.sample-interval-ms' = $SampleIntervalMs
    'modbus.real.data-type' = $DataType
    'modbus.real.byte-order' = $ByteOrder
}
# 上游模块没有此用例，放行上游空选；目标模块以本轮 XML 的身份、数量及明细为准。
$mavenArguments = @('-B', '-ntp', '-pl', $module, '-am', "-Dtest=$class#$method", '-Dsurefire.failIfNoSpecifiedTests=false')
foreach ($key in $properties.Keys) { $mavenArguments += "-D$key=$($properties[$key])" }
$mavenArguments += 'test'
Push-Location -LiteralPath (Split-Path -Parent $PSScriptRoot)
try {
    Write-Host "只读验收：寄存器 $StartRegister 至 $lastRegister，运行号 $runId。"
    & mvn.cmd @mavenArguments
    if ($LASTEXITCODE -ne 0) { throw "Maven 执行失败，退出码 $LASTEXITCODE。" }
    $report = Join-Path $PWD "$module/target/surefire-reports/TEST-$class.xml"
    $settings = [System.Xml.XmlReaderSettings]::new()
    $settings.DtdProcessing = [System.Xml.DtdProcessing]::Prohibit
    $settings.XmlResolver = $null
    $reader = [System.Xml.XmlReader]::Create($report, $settings)
    try {
        $doc = [System.Xml.XmlDocument]::new()
        $doc.XmlResolver = $null
        $doc.Load($reader)
    } finally { $reader.Dispose() }
    $suite = $doc.DocumentElement
    foreach ($key in $properties.Keys) {
        $actual = $suite.SelectNodes("properties/property[@name='$key']")
        if ($actual.Count -ne 1 -or $actual[0].GetAttribute('value') -cne [string]$properties[$key]) {
            throw "报告缺少本轮参数或与本轮不符：$key。"
        }
    }
    $cases = $suite.SelectNodes('testcase')
    if ($suite.Name -cne 'testsuite' -or $suite.GetAttribute('name') -cne $class -or
        $suite.GetAttribute('tests') -cne '1' -or $suite.GetAttribute('skipped') -cne '0' -or
        $suite.GetAttribute('errors') -cne '0' -or $suite.GetAttribute('failures') -cne '0' -or
        $cases.Count -ne 1 -or $cases[0].GetAttribute('classname') -cne $class -or
        $cases[0].GetAttribute('name') -cne $method -or
        $suite.SelectSingleNode('.//failure|.//error|.//skipped|.//flakyFailure|.//flakyError|.//rerunFailure|.//rerunError')) {
        throw '未取得本次指定只读用例唯一、未跳过且无失败的结果。'
    }
    Write-Host "只读变化检测通过；不代表各点工程值已核准。报告：$report"
} finally { Pop-Location }
