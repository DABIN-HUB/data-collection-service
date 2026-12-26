param([ValidateSet('backend', 'device', 'extended')][string]$FrontendBridge)

# 仅供本组 Windows 冒烟入口。外部服务地址、现有运维凭据和整套 Spring 环境不参与装配。
Set-StrictMode -Version 2.0
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Net.Http
$script:Field = $null

function New-FieldSecret {
  $bytes = New-Object byte[] 32
  $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
  try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
  return [BitConverter]::ToString($bytes).Replace('-', '').ToLowerInvariant()
}

function Assert-FieldPath([string]$Path) {
  if ($Path -notmatch '^[a-zA-Z]:[\\/]' -or $Path -match '["\r\n$%]') { throw '要求本地绝对路径' }
  $item = Get-Item -LiteralPath $Path -Force -ErrorAction Stop
  while ($null -ne $item) {
    if ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw '隔离路径禁止重解析点' }
    if ($item -is [IO.FileInfo]) { $item = $item.Directory } else { $item = $item.Parent }
  }
}

function Assert-FieldArtifact([string]$Path, [string]$Expected) {
  Assert-FieldPath $Path
  if ($Expected -notmatch '^[0-9a-fA-F]{64}$' -or (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash -ne $Expected) {
    throw '缺少候选构件 SHA-256 或与实际文件不符'
  }
}

function New-FieldRun([string]$JarPath, [int]$Port, [string]$Mode) {
  if ($null -ne $script:Field) { throw '禁止重复认领运行目录' }
  Assert-FieldPath $JarPath
  $jar = (Get-Item -LiteralPath $JarPath -ErrorAction Stop).FullName
  $java = Join-Path $env:JAVA_HOME 'bin/java.exe'
  $redis = $env:FIELD_SMOKE_REDIS_EXE
  if ($jar -notlike '*.jar' -or [IO.Path]::GetFileName($redis) -ine 'redis-server.exe') {
    throw '需要已核准的 Boot JAR 和独立 Redis 可执行文件，不接受服务或远端地址'
  }
  Assert-FieldPath $java
  Assert-FieldArtifact $jar $env:FIELD_SMOKE_JAR_SHA256
  Assert-FieldArtifact $redis $env:FIELD_SMOKE_REDIS_SHA256
  $parent = [Environment]::GetFolderPath('LocalApplicationData')
  Assert-FieldPath $parent
  $id = [Guid]::NewGuid().ToString('N')
  $root = Join-Path $parent "WangbinField-$id"
  $null = New-Item -Path $root -ItemType Directory -ErrorAction Stop
  Assert-FieldPath $root
  $sid = [Security.Principal.WindowsIdentity]::GetCurrent().User
  $acl = Get-Acl -LiteralPath $root
  $acl.SetAccessRuleProtection($true, $false)
  $acl.SetOwner($sid)
  $acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new($sid, 'FullControl', 'ContainerInherit,ObjectInherit', 'None', 'Allow'))
  Set-Acl -LiteralPath $root -AclObject $acl
  $check = Get-Acl -LiteralPath $root
  $rules = $check.GetAccessRules($true, $true, [Security.Principal.SecurityIdentifier])
  if (-not $check.AreAccessRulesProtected -or $check.GetOwner([Security.Principal.SecurityIdentifier]) -ne $sid -or
      $rules.Count -ne 1 -or $rules[0].IdentityReference -ne $sid) { throw '无法确认本轮私有目录 ACL' }
  $candidate = Join-Path $root 'candidate.jar'
  [IO.File]::Copy($jar, $candidate, $false)
  Assert-FieldArtifact $candidate $env:FIELD_SMOKE_JAR_SHA256
  [IO.File]::WriteAllText((Join-Path $root 'field.properties'), '')
  $http = Get-FieldFreePort $Port
  do { $cache = Get-FieldFreePort 0 } while ($cache -eq $http)
  $handler = [Net.Http.HttpClientHandler]::new()
  $handler.AllowAutoRedirect = $false
  $handler.UseProxy = $false
  $handler.UseCookies = $false
  $client = [Net.Http.HttpClient]::new($handler)
  $client.Timeout = [Threading.Timeout]::InfiniteTimeSpan
  $script:Field = @{
    Root = $root; RunId = $id; Mode = $Mode; Jar = $candidate; Java = $java; RedisExe = $redis
    Database = (Join-Path $root 'data/collector.db'); Guard = (Join-Path $root 'data.wangbin-installation')
    Port = $http; RedisPort = $cache; BaseUrl = "http://127.0.0.1:$http/collector"; Client = $client
    Token = (New-FieldSecret); StopToken = (New-FieldSecret); RedisSecret = (New-FieldSecret)
    Generation = 0; Boot = $null; Redis = $null; Ready = $false; Devices = @{}; Streams = @()
  }
  [Console]::Error.WriteLine("隔离目录=$root HTTP=$http Redis=$cache JAR-SHA256=$env:FIELD_SMOKE_JAR_SHA256")
}

function Get-FieldFreePort([int]$Port) {
  if ($Port -ne 0 -and ($Port -lt 1024 -or $Port -gt 65535)) { throw '要求非特权端口或 0' }
  $socket = [Net.Sockets.Socket]::new('InterNetwork', 'Stream', 'Tcp')
  try {
    $socket.ExclusiveAddressUse = $true
    $socket.Bind([Net.IPEndPoint]::new([Net.IPAddress]::Loopback, $Port))
    return $socket.LocalEndPoint.Port
  } finally { $socket.Dispose() }
}

function Get-FieldListeners([int]$Port) {
  Get-CimInstance -Namespace root/StandardCimv2 -ClassName MSFT_NetTCPConnection `
    -Filter "State=2 AND LocalPort=$Port" -ErrorAction Stop
}

function Assert-FieldOwner($Owner, [switch]$Listener) {
  if (-not $Owner -or $Owner.Process.HasExited) { throw '本轮子进程不存在' }
  $live = Get-Process -Id $Owner.Process.Id -ErrorAction Stop
  try {
    if ($live.StartTime.ToUniversalTime().Ticks -ne $Owner.Start -or $live.Path -ine $Owner.Exe -or $Owner.Process.HasExited) {
      throw '子进程身份发生变化'
    }
  } finally { $live.Dispose() }
  if (-not $Listener) {
    $identity = Get-CimInstance Win32_Process -Filter "ProcessId=$($Owner.Process.Id)" -ErrorAction Stop
    if ($identity.ParentProcessId -ne $PID -or -not $identity.CommandLine.Contains($Owner.RunId)) {
      throw '子进程父代或本轮命令行标识不匹配'
    }
  }
  if ($Listener) {
    $rows = @(Get-FieldListeners $Owner.Port)
    if ($rows.Count -ne 1 -or $rows[0].LocalAddress -cne '127.0.0.1' -or
        $rows[0].OwningProcess -ne $Owner.Process.Id -or $Owner.Process.HasExited) { throw '回环监听不属于本轮进程' }
  }
}

function Start-FieldChild([string]$Role, [string]$Exe, [string[]]$Arguments, [int]$Port, [hashtable]$Extra) {
  $f = $script:Field
  if ($f[$Role] -or @(Get-FieldListeners $Port).Count -ne 0) { throw '进程或端口已占用，拒绝复用' }
  $null = Get-FieldFreePort $Port
  $info = [Diagnostics.ProcessStartInfo]::new()
  $info.FileName = $Exe
  $info.Arguments = ($Arguments | ForEach-Object {
    if ($_ -match '["\r\n]' -or $_.EndsWith('\')) { throw '启动参数不合法' }
    '"' + $_ + '"'
  }) -join ' '
  $info.WorkingDirectory = $f.Root
  $info.CreateNoWindow = $true
  $info.UseShellExecute = $false
  $info.RedirectStandardInput = $true
  $info.RedirectStandardOutput = $true
  $info.RedirectStandardError = $true
  $info.EnvironmentVariables.Clear()
  $info.EnvironmentVariables['SystemRoot'] = $env:SystemRoot
  $info.EnvironmentVariables['WINDIR'] = $env:SystemRoot
  $info.EnvironmentVariables['PATH'] = Join-Path $env:SystemRoot 'System32'
  foreach ($key in 'USERPROFILE','LOCALAPPDATA','APPDATA','TEMP','TMP') { $info.EnvironmentVariables[$key] = $f.Root }
  foreach ($key in $Extra.Keys) { $info.EnvironmentVariables[$key] = $Extra[$key] }
  $child = [Diagnostics.Process]::Start($info)
  $owner = @{Process=$child; Exe=$Exe; Port=$Port; Start=$child.StartTime.ToUniversalTime().Ticks; RunId=$f.RunId}
  $f[$Role] = $owner
  [void]$child.Handle
  foreach ($channel in 'StandardOutput','StandardError') {
    $path = Join-Path $f.Root "$Role-$($f.Generation)-$channel.log"
    $stream = [IO.FileStream]::new($path, 'CreateNew', 'Write', 'ReadWrite', 1)
    $f.Streams += @{File=$stream; Copy=$child.$channel.BaseStream.CopyToAsync($stream); Path=$path}
    $owner[$channel] = $path
  }
  Assert-FieldOwner $owner
}

function Wait-FieldListener($Owner, [int]$Seconds) {
  $deadline = [DateTime]::UtcNow.AddSeconds($Seconds)
  do {
    Assert-FieldOwner $Owner
    if (@(Get-FieldListeners $Owner.Port).Count -gt 0) { Assert-FieldOwner $Owner -Listener; return }
    Start-Sleep -Milliseconds 300
  } while ([DateTime]::UtcNow -lt $deadline)
  throw '本轮进程监听超时'
}

function Start-FieldRedis {
  $f = $script:Field
  Assert-FieldArtifact $f.RedisExe $env:FIELD_SMOKE_REDIS_SHA256
  Start-FieldChild Redis $f.RedisExe @('-', '--port', "$($f.RedisPort)", '--dbfilename', "$($f.RunId).rdb") $f.RedisPort @{}
  # 独立进程即独立键空间。配置经标准输入送入，禁止加载现役配置、持久化和服务管理。
  $inputStream = $f.Redis.Process.StandardInput.BaseStream
  $config = "bind 127.0.0.1`nsave `"`"`nappendonly no`nrequirepass $($f.RedisSecret)`n"
  $bytes = [Text.Encoding]::ASCII.GetBytes($config)
  $inputStream.Write($bytes, 0, $bytes.Length)
  $inputStream.Close()
  Wait-FieldListener $f.Redis 20
  Invoke-FieldRedis
}

function Invoke-FieldRedis([switch]$Shutdown) {
  $f = $script:Field
  Assert-FieldOwner $f.Redis -Listener
  $tcp = [Net.Sockets.TcpClient]::new()
  try {
    $tcp.ReceiveTimeout = 3000
    $tcp.SendTimeout = 3000
    $tcp.Connect([Net.IPAddress]::Loopback, $f.RedisPort)
    Assert-FieldOwner $f.Redis -Listener
    $stream = $tcp.GetStream()
    $reader = [IO.StreamReader]::new($stream)
    foreach ($command in @("AUTH $($f.RedisSecret)", 'PING', 'DBSIZE')) {
      $bytes = [Text.Encoding]::ASCII.GetBytes("$command`r`n")
      $stream.Write($bytes, 0, $bytes.Length)
      $reply = $reader.ReadLine()
      if ($reply -cne $(if ($command -eq 'PING') { '+PONG' } elseif ($command -eq 'DBSIZE') { ':0' } else { '+OK' })) {
        throw '独立 Redis 认证、PING 或空库核对失败'
      }
      if ($Shutdown -and $command -eq 'PING') {
        $bytes = [Text.Encoding]::ASCII.GetBytes("SHUTDOWN NOSAVE`r`n")
        $stream.Write($bytes, 0, $bytes.Length)
        return
      }
    }
  } finally { $tcp.Dispose() }
}

function Invoke-FieldHttp([string]$Path, [string]$Method = 'GET', [hashtable]$Headers = @{},
                          [AllowNull()]$Json = $null, [int]$Seconds = 15, [switch]$Closing) {
  $f = $script:Field
  if ($Path -notmatch '^/[^/\\]' -or $Path -match '[\\#\r\n]') { throw '非法请求路径' }
  $uri = [Uri]($f.BaseUrl + $Path)
  if (-not $uri.AbsoluteUri.StartsWith($f.BaseUrl + '/', [StringComparison]::Ordinal)) { throw '拒绝跨源请求' }
  if (-not $Closing) { Assert-FieldOwner $f.Redis -Listener }
  Assert-FieldOwner $f.Boot -Listener
  $request = [Net.Http.HttpRequestMessage]::new([Net.Http.HttpMethod]::new($Method), $uri)
  $cancel = [Threading.CancellationTokenSource]::new([TimeSpan]::FromSeconds($Seconds))
  $response = $null
  try {
    foreach ($key in $Headers.Keys) { $request.Headers.Add([string]$key, [string]$Headers[$key]) }
    if ($null -ne $Json) { $request.Content = [Net.Http.StringContent]::new([string]$Json, [Text.Encoding]::UTF8, 'application/json') }
    $watch = [Diagnostics.Stopwatch]::StartNew()
    $response = $f.Client.SendAsync($request, $cancel.Token).GetAwaiter().GetResult()
    $body = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
    $watch.Stop()
    $requestId = ''
    if ($response.Headers.Contains('X-Request-Id')) { $requestId = $response.Headers.GetValues('X-Request-Id') -join ',' }
    return [pscustomobject]@{StatusCode=[int]$response.StatusCode; Body=$body; RequestId=$requestId
      ContentType=[string]$response.Content.Headers.ContentType; DurationMs=$watch.Elapsed.TotalMilliseconds}
  } finally {
    if ($response) { $response.Dispose() }
    $request.Dispose()
    $cancel.Dispose()
  }
}

function Start-FieldBoot([int]$TimeoutSeconds = 90) {
  $f = $script:Field
  Assert-FieldPath $f.Root
  if ($f.Boot -or $f.Devices.Count) { throw '上一轮尚未收尾' }
  if ($f.Generation -eq 0) {
    if ((Test-Path -LiteralPath (Join-Path $f.Root 'data')) -or (Test-Path -LiteralPath $f.Guard)) { throw '拒绝复用已有安装' }
    Start-FieldRedis
  } else { Assert-FieldDatabase }
  $f.Generation++
  Assert-FieldOwner $f.Redis -Listener
  Assert-FieldArtifact $f.Jar $env:FIELD_SMOKE_JAR_SHA256
  $scopes = @('VIEW')
  if ($f.Mode -in 'console','scale','device','extended') { $scopes += 'CONFIG_MANAGE' }
  if ($f.Mode -in 'device','extended') { $scopes += 'DEVICE_CONTROL' }
  if ($f.Mode -eq 'extended') { $scopes += @('ALARM_ACK','SECURITY_MANAGE') }
  $tokens = @{}
  $tokens[$f.Token] = 'field'
  $tokens[$f.StopToken] = 'closer'
  $settings = @{collector=@{auth=@{'ops-tokens'=$tokens; 'ops-scopes'=@{field=$scopes; closer=@('SECURITY_MANAGE')}}}}
  $extra = @{SPRING_APPLICATION_JSON=($settings | ConvertTo-Json -Compress -Depth 10); SPRING_DATA_REDIS_PASSWORD=$f.RedisSecret}
  $f.FileLog = Join-Path $f.Root "collector-$($f.Generation).log"
  # file 只为 ConfigSyncService 选择无远端 IO 的空来源；本地权威库由独立的 wangbin 属性决定。
  $arguments = @(
    "-Duser.home=$($f.Root)", "-Djava.io.tmpdir=$($f.Root)", '-Dfile.encoding=UTF-8', '-jar', $f.Jar,
    '--spring.config.location=file:./field.properties', '--spring.profiles.active=field',
    '--server.address=127.0.0.1', "--server.port=$($f.Port)", '--server.servlet.context-path=/collector',
    '--wangbin.config.persistence.mode=sqlite', '--wangbin.config.sqlite.enabled=true',
    "--wangbin.config.sqlite.database-path=$($f.Database)", '--collector.config.loader=file',
    '--collector.auth.enabled=true', '--collector.auth.allow-ip-authentication=false',
    '--collector.auth.access-rules[0].paths[0]=/actuator/shutdown', '--collector.auth.access-rules[0].required-scope=SECURITY_MANAGE',
    '--management.endpoints.web.exposure.include=health,metrics,prometheus,shutdown',
    '--management.endpoint.shutdown.access=unrestricted', '--management.endpoint.health.probes.enabled=true',
    '--spring.data.redis.host=127.0.0.1', "--spring.data.redis.port=$($f.RedisPort)", '--spring.data.redis.database=0',
    '--spring.data.redis.stream.enabled=false', "--spring.data.redis.stream.key=field:$($f.RunId):stream",
    '--collector.cache.type=local', '--telemetry.tdengine.enabled=false',
    '--collector.report.enabled=false', '--collector.report.mqtt.enabled=false', '--collector.report.outbox.enabled=false',
    '--collector.report.shadow.persistence-enabled=false', '--collector.alarm.state.enabled=false',
    "--logging.file.name=$($f.FileLog)", '--logging.access.high-risk-rules[0].method=POST',
    '--logging.access.high-risk-rules[0].pattern=/api/config/import'
  )
  if ($f.Mode -eq 'scale') { $arguments += @('--logging.access.enabled=false','--logging.level.com.wangbin.collector=ERROR') }
  Start-FieldChild Boot $f.Java $arguments $f.Port $extra
  $f.Boot.Process.StandardInput.Close()
  Wait-FieldListener $f.Boot $TimeoutSeconds
  $deadline = [DateTime]::UtcNow.AddSeconds($TimeoutSeconds)
  do {
    $probe = Invoke-FieldHttp '/actuator/health/readiness' -Seconds 5
    if ($probe.StatusCode -eq 200 -and ($probe.Body | ConvertFrom-Json).status -ceq 'UP') { $f.Ready = $true; break }
    Start-Sleep -Milliseconds 400
  } while ([DateTime]::UtcNow -lt $deadline)
  if (-not $f.Ready) { throw '就绪检查超时' }
  Assert-FieldDatabase
  if ((Invoke-FieldHttp '/api/config/devices').StatusCode -ne 401) { throw '匿名访问未被拒绝' }
  Assert-FieldEmpty
  [Console]::Error.WriteLine("SQLite=$($f.Database) 保护目录=$($f.Guard) 同步来源=file(空) 代次=$($f.Generation)")
}

function Assert-FieldDatabase {
  $f = $script:Field
  Assert-FieldPath $f.Database
  Assert-FieldPath $f.Guard
  if (-not [IO.Directory]::Exists($f.Guard) -or (Get-Item -LiteralPath $f.Database).Length -lt 100) { throw '缺少 SQLite 初始化证据' }
  $db = [IO.File]::Open($f.Database, 'Open', 'Read', 'ReadWrite')
  try {
    $header = New-Object byte[] 16
    if ($db.Read($header, 0, 16) -ne 16 -or [Text.Encoding]::ASCII.GetString($header) -cne "SQLite format 3`0") { throw 'SQLite 文件头不匹配' }
  } finally { $db.Dispose() }
}

function Get-FieldData($Response) {
  if ($Response.StatusCode -ne 200) { throw '配置请求 HTTP 状态异常，禁止重放' }
  $json = $Response.Body | ConvertFrom-Json -ErrorAction Stop
  if ($json.code -ne 200 -or $json.status -cne 'success' -or $null -eq $json.data) { throw '配置业务回执不成功' }
  return $json.data
}

function Get-FieldInventory {
  $list = Get-FieldData (Invoke-FieldHttp '/api/config/devices' -Headers @{'X-Collector-Token'=$script:Field.Token} -Seconds 120)
  if ($list.devices -isnot [array] -or $list.count -ne $list.devices.Length) { throw '设备清单不完整' }
  return $list
}

function Assert-FieldEmpty {
  if ((Get-FieldInventory).count -ne 0) { throw '隔离清单非空，禁止预删或复用' }
}

function Assert-FieldLocal($Data, [string]$Id) {
  if ($Data.deviceId -cne $Id -or $Data.configSource -cne 'local' -or $Data.temporaryConfig -isnot [bool] -or -not $Data.temporaryConfig) {
    throw '本地临时设备身份不符'
  }
}

function Assert-FieldRevision($Revision) {
  if (($Revision -isnot [int] -and $Revision -isnot [long]) -or $Revision -lt 0) { throw '缺少合法持久修订' }
}

function Confirm-FieldDevice([string]$Id, $Revision) {
  Assert-FieldRevision $Revision
  $response = Invoke-FieldHttp "/api/config/local/device/$Id" -Headers @{'X-Collector-Token'=$script:Field.Token} -Seconds 120
  $data = Get-FieldData $response
  Assert-FieldLocal $data $Id
  Assert-FieldLocal $data.bundle.device $Id
  Assert-FieldRevision $data.persistedRevision
  if ($data.bundle.connection.deviceId -cne $Id -or $data.persistedRevision -ne $Revision) { throw '连接身份或持久修订已变化' }
  return $data.persistedRevision
}

function Register-FieldDevice([string]$Id, $Response) {
  $data = Get-FieldData $Response
  Assert-FieldLocal $data $Id
  if ($data.saved -isnot [bool] -or -not $data.saved -or $data.started -isnot [bool] -or $data.started -or
      $data.startRequested -isnot [bool] -or $data.startRequested) { throw '未证明设备已保存且未启动' }
  $script:Field.Devices[$Id] = Confirm-FieldDevice $Id $data.persistedRevision
}

# 发送变更前移出可清理集合，只有新回执和定向详情一致时才恢复；冲突或提交不明绝不自动重试。
function Take-FieldRevision([string]$Id) {
  $owned = $script:Field.Devices
  if (-not $owned.ContainsKey($Id)) { throw '没有本轮创建设备的证据' }
  $revision = $owned[$Id]
  $owned.Remove($Id)
  return Confirm-FieldDevice $Id $revision
}

function Remove-FieldDevice([string]$Id) {
  $revision = Take-FieldRevision $Id
  $response = Invoke-FieldHttp "/api/config/local/device/${Id}?baseRevision=$revision" DELETE @{'X-Collector-Token'=$script:Field.Token} -Seconds 120
  Assert-FieldLocal (Get-FieldData $response) $Id
  $list = Get-FieldInventory
  if (@($list.devices | Where-Object { $_.deviceId -ceq $Id }).Count) { throw '删除后目标仍存在' }
}

function Stop-FieldChild([string]$Role) {
  $f = $script:Field
  $owner = $f[$Role]
  if (-not $owner) { return }
  $proc = $owner.Process
  $clean = $false
  try {
    Assert-FieldOwner $owner
    Assert-FieldOwner $owner -Listener
    if ($Role -eq 'Boot') {
      $reply = Invoke-FieldHttp '/actuator/shutdown' POST @{'X-Collector-Token'=$f.StopToken} -Closing
      if ($reply.StatusCode -ne 200) { throw '后端拒绝关闭' }
    } else { Invoke-FieldRedis -Shutdown }
    $clean = $proc.WaitForExit(45000) -and $proc.ExitCode -eq 0
  } finally {
    if (-not $proc.HasExited) {
      # 仅操作 Start 返回并持有的进程句柄；不按监听 PID、名称或进程树清场。
      Assert-FieldOwner $owner
      $proc.Kill()
      if (-not $proc.WaitForExit(10000)) { throw '子进程未退出' }
    }
    $f[$Role] = $null
    $proc.Dispose()
    if (@(Get-FieldListeners $owner.Port).Count) { throw '端口仍被使用，禁止处理其他监听者' }
  }
  if (-not $clean) { throw '子进程未正常退出' }
}

function Stop-FieldBoot {
  $script:Field.Ready = $false
  Stop-FieldChild Boot
}

function Close-FieldRun {
  $f = $script:Field
  if (-not $f) { return }
  $failed = $false
  if ($f.Ready) {
    try { Assert-FieldEmpty } catch { $failed = $true }
  }
  try { Stop-FieldBoot } catch { $failed = $true }
  try { Stop-FieldChild Redis } catch { $failed = $true }
  $f.Client.Dispose()
  foreach ($entry in $f.Streams) {
    try { if (-not $entry.Copy.Wait(5000)) { $failed = $true } } catch { $failed = $true } finally { $entry.File.Dispose() }
  }
  # 只输出固定的失败结果，不打印匹配行、日志尾或正在核对的凭据。
  try {
    $secrets = @($f.Token, $f.StopToken, $f.RedisSecret)
    foreach ($file in (Get-ChildItem -LiteralPath $f.Root -File -Filter '*.log')) {
      Assert-FieldPath $file.FullName
      if (Select-String -LiteralPath $file.FullName -Encoding UTF8 -SimpleMatch -Pattern $secrets -Quiet) { $failed = $true }
    }
  } catch { $failed = $true }
  # 保留独立目录和缺库保护证据供复核，不递归删除目录或未知文件。
  $f.Token = $f.StopToken = $f.RedisSecret = $null
  if ($failed -or $f.Devices.Count) { throw '本轮收尾未完成或发生强制终止，请保留现场核对' }
}

# 前端独立入口使用匿名管道，不接收服务地址、认证头或外部设备清单。
if ($FrontendBridge) {
  if (-not [Console]::IsInputRedirected -or -not [Console]::IsOutputRedirected) { throw '需要父进程管道' }
  [Console]::InputEncoding = [Text.UTF8Encoding]::new($false)
  [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
  $failed = $false
  try {
    New-FieldRun $env:FIELD_SMOKE_JAR 0 $FrontendBridge
    Start-FieldBoot
    $f = $script:Field
    $deviceId = "field_$($f.RunId)"
    $ownedPort = 0
    $local = "/api/config/local/device/$deviceId"
    [Console]::WriteLine((@{baseUrl=$f.BaseUrl; outputDir=$f.Root; deviceId=$deviceId} | ConvertTo-Json -Compress))
    while ($null -ne ($line = [Console]::ReadLine())) {
      if ($line.Length -gt 65536) { throw '请求过长' }
      $message = $line | ConvertFrom-Json
      $path = [string]$message.path
      $method = [string]$message.method
      if ($method -notin 'GET','POST','PUT','DELETE' -or $path -notmatch '^/(health$|api/|monitor/)' -or $path -match '\.\.') {
        throw '请求超出冒烟范围'
      }
      if ($method -ne 'GET') {
        if ($FrontendBridge -eq 'backend') { throw '只读入口禁止变更' }
        $op = "$method $path"
        $allowed = @("POST /api/device/$deviceId/start-local", "POST /api/device/$deviceId/stop")
        if ($FrontendBridge -eq 'extended') {
          $allowed += @("POST /api/ops/alarms/${deviceId}_synthetic_alarm/acknowledge", 'POST /api/ops/alarms/acknowledgements/query',
            "POST /api/shadow/$deviceId/desired", 'POST /api/ops/network/diagnose')
          if ($op -cmatch "^DELETE /api/shadow/$deviceId/desired\?fields=targetTemperature,mode&expectedVersion=[0-9]+$") {
            $allowed += $op
          }
          if ($op -ceq "POST /api/shadow/$deviceId/desired") {
            $shadow = $message.body | ConvertFrom-Json
            Assert-FieldRevision $shadow.expectedVersion
            if ($shadow.desired.mode -cne 'AUTO' -or $shadow.desired.targetTemperature -ne 321 -or
                @($shadow.desired.PSObject.Properties).Count -ne 2) { throw '期望属性超出冒烟范围' }
          }
        }
        if ($op -ceq 'POST /api/config/local/devices') {
          $payload = $message.body | ConvertFrom-Json
          Assert-FieldLocal $payload.device $deviceId
          if ($ownedPort -or $payload.overwrite -ne $false -or $payload.startAfterSave -ne $false -or $payload.baseRevision -ne 0 -or
              $payload.device.ipAddress -cne '127.0.0.1' -or $payload.device.protocolType -cne 'MODBUS_TCP' -or
              $payload.connection.deviceId -cne $deviceId -or $payload.connection.host -cne '127.0.0.1' -or
              $payload.connection.port -ne $payload.device.port -or $payload.device.port -lt 1024 -or $payload.device.port -gt 65535) {
            throw '创建设备目标不符合隔离约束'
          }
          $ownedPort = [int]$payload.device.port
        } elseif (-not $ownedPort -or ($op -cnotin $allowed -and $op -cnotmatch "^DELETE $local\?baseRevision=[0-9]+$" -and
            $op -cnotmatch "^PUT /api/config/device/$deviceId/(points|connection)\?baseRevision=[0-9]+$")) {
          throw '变更目标不属于本轮'
        }
        if ($op -cmatch '^PUT .+/connection\?') {
          $connection = $message.body | ConvertFrom-Json
          if ($connection.deviceId -cne $deviceId -or $connection.host -cne '127.0.0.1' -or $connection.port -ne $ownedPort) { throw '禁止转移连接' }
        }
        if ($op -ceq 'POST /api/ops/network/diagnose') {
          $probe = $message.body | ConvertFrom-Json
          if ($probe.deviceId -cne $deviceId -or $probe.target -cne '127.0.0.1' -or $probe.port -ne $ownedPort) { throw '禁止越界诊断' }
        }
        if ($op -match '/start-local$|/diagnose$') {
          $sim = @(Get-FieldListeners $ownedPort)
          $parent = (Get-CimInstance Win32_Process -Filter "ProcessId=$PID" -ErrorAction Stop).ParentProcessId
          if ($sim.Count -ne 1 -or $sim[0].OwningProcess -ne $parent -or $sim[0].LocalAddress -cne '127.0.0.1') { throw '模拟端不属于运行入口' }
        }
      }
      $headers = @{}
      if ($message.authenticated) { $headers['X-Collector-Token'] = $f.Token }
      $reply = Invoke-FieldHttp $path $method $headers $message.body 15
      [Console]::WriteLine((@{status=$reply.StatusCode; body=$reply.Body} | ConvertTo-Json -Compress))
    }
    Assert-FieldEmpty
  } catch {
    $failed = $true
    [Console]::Error.WriteLine("前端隔离通道失败，行号 $($_.InvocationInfo.ScriptLineNumber)")
  } finally {
    try { Close-FieldRun } catch { $failed = $true }
  }
  if ($failed) { exit 1 }
  exit 0
}
