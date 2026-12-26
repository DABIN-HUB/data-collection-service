#requires -Version 5.1
# 只由 Install-Backend.ps1 在核验自身、此文件、审批单和离线程序后导入。没有独立命令行入口。
# 沿用其受控 root、java、target、ticket 和只读摘要校验，绝不从普通用户目录加载代码。

function Invoke-BackendSc([string]$Arguments) {
  $system = [Environment]::SystemDirectory
  $start = [Diagnostics.ProcessStartInfo]::new((Join-Path $system 'sc.exe'), $Arguments)
  $start.WorkingDirectory = $system
  $start.UseShellExecute = $false
  $start.CreateNoWindow = $true
  $start.RedirectStandardOutput = $true
  $start.RedirectStandardError = $true
  $process = [Diagnostics.Process]::Start($start)
  try {
    $out = $process.StandardOutput.ReadToEndAsync()
    $err = $process.StandardError.ReadToEndAsync()
    if (-not $process.WaitForExit(10000) -or $process.ExitCode -ne 0 -or
        -not $out.Wait(1000) -or -not $err.Wait(1000)) { throw '服务控制结果不明' }
    return $out.Result.Trim()
  } finally { $process.Dispose() }
}

function Get-BackendDigest([byte[]]$Bytes) {
  $hash = [Security.Cryptography.SHA256]::Create()
  try { return [BitConverter]::ToString($hash.ComputeHash($Bytes)).Replace('-', '').ToLowerInvariant() }
  finally { $hash.Dispose() }
}

function Add-RuntimeDirectory([string]$Directory, [int]$Depth) {
  Assert-Protected $Directory
  if ($Depth -gt 24) { throw '运行库目录过深' }
  foreach ($entry in [IO.Directory]::EnumerateFileSystemEntries($Directory)) {
    if ($entry -ceq $approvalPath) { continue }
    if ($runtimeFiles.Count -ge 16384) { throw '运行库成员超限' }
    Assert-Protected $entry
    if ([IO.File]::GetAttributes($entry) -band [IO.FileAttributes]::Directory) {
      Add-RuntimeDirectory $entry ($Depth + 1)
    } else {
      $name = $entry.Substring($java.Length + 1).Replace('\','/')
      $item = Get-Item -LiteralPath $entry -Force
      $streams = @(Get-Item -LiteralPath $entry -Stream * -Force)
      if ($item.LinkType -or $item.Length -gt 1GB -or $name -match '[\x00-\x1f]' -or
          $streams.Count -ne 1 -or $streams[0].Stream -cne ':$DATA') { throw '运行库成员不安全' }
      $runtimeFiles.Add($name, (Get-FileHash -LiteralPath $entry -Algorithm SHA256).Hash.ToLowerInvariant())
    }
  }
}

function Assert-ServiceMaterials {
  Assert-Protected $vendor
  $policy = Read-Approved (Join-Path $vendor 'service-policy.json') $ticket.policySha256 16384 @(
    'format','sourceId','approvalId','version','use','winSwSha256','licenseSha256','noticeSha256',
    'authorizationSha256','javaTreeSha256','javaLicenseSha256')
  if ($policy.format -isnot [int] -and $policy.format -isnot [long]) { throw '策略格式无效' }
  if ($policy.format -ne 1 -or $policy.version -cne '2.12.0' -or $policy.use -cne 'APPROVED_BACKEND_SERVICE' -or
      $policy.sourceId -isnot [string] -or $policy.approvalId -isnot [string] -or
      $policy.sourceId -cnotmatch '\A[A-Za-z0-9._-]{1,100}\z' -or $policy.approvalId -cnotmatch '\A[A-Za-z0-9._-]{1,100}\z' -or
      $policy.javaLicenseSha256 -cne $approval.licenseSha256 -or $policy.javaTreeSha256 -isnot [string] -or
      $policy.javaTreeSha256 -cnotmatch $hex) { throw '缺少受信运行库来源和许可' }
  Assert-OfflineProgram $vendor @{
    'service-policy.json'=$ticket.policySha256; 'WinSW.exe'=$policy.winSwSha256; 'LICENSE.txt'=$policy.licenseSha256
    'NOTICE.txt'=$policy.noticeSha256; 'authorization.txt'=$policy.authorizationSha256
  }
  # 仅支持独立审核的原生 x64 包装器；历史原型的散列不能代替本次授权。
  $pe = [IO.BinaryReader]::new([IO.File]::OpenRead((Join-Path $vendor 'WinSW.exe')))
  try {
    if ($pe.ReadUInt16() -ne 0x5a4d) { throw '包装器格式不符' }
    $pe.BaseStream.Position = 60
    $pe.BaseStream.Position = $pe.ReadUInt32()
    if ($pe.ReadUInt32() -ne 0x4550 -or $pe.ReadUInt16() -ne 0x8664) { throw '包装器架构不符' }
  } finally { $pe.Dispose() }
  Assert-Artifact $approvalPath $parts[4] 16384
  $runtimeFiles = [Collections.Generic.SortedDictionary[string,string]]::new([StringComparer]::Ordinal)
  Add-RuntimeDirectory $java 0
  $list = [Text.StringBuilder]::new()
  foreach ($pair in $runtimeFiles.GetEnumerator()) { [void]$list.Append("$($pair.Key)`t$($pair.Value)`n") }
  if ((Get-BackendDigest ([Text.Encoding]::UTF8.GetBytes($list.ToString()))) -cne $policy.javaTreeSha256) {
    throw '运行库全量清单不符'
  }
  return $policy.winSwSha256
}

# 配置、工作区与日志必须由运维预置为各自独立的受保护 ACL。不改变 SQLite 目录和保护证据。
function Assert-DataAccess([string]$Path, [string]$Access) {
  $attributes = [IO.File]::GetAttributes($Path)
  if (($attributes -band [IO.FileAttributes]::ReparsePoint) -or
      ([bool]($attributes -band [IO.FileAttributes]::Directory) -ne ($Access -ne 'Read'))) { throw '数据路径不符' }
  $acl = Get-Acl -LiteralPath $Path
  $sidType = [Security.Principal.SecurityIdentifier]
  $admins = @('S-1-5-18','S-1-5-32-544')
  if (-not $acl.AreAccessRulesProtected -or -not $acl.AreAccessRulesCanonical -or
      $acl.GetOwner($sidType).Value -notin $admins) { throw '数据路径未受保护' }
  $seen = [Collections.Generic.HashSet[string]]::new()
  foreach ($rule in $acl.GetAccessRules($true, $true, $sidType)) {
    $principal = $rule.IdentityReference.Value
    $rights = if ($principal -eq $serviceSid) { $Access } else { 'FullControl' }
    $mask = [int]([Security.AccessControl.FileSystemRights]$rights) -bor 0x100000
    $inherit = if ($Access -eq 'Modify') { 3 } else { 0 }
    if (($principal -ne $serviceSid -and $principal -notin $admins) -or -not $seen.Add($principal) -or
        $rule.AccessControlType -ne 'Allow' -or $rule.PropagationFlags -ne 'None' -or
        [int]$rule.InheritanceFlags -ne $inherit -or [int]$rule.FileSystemRights -ne $mask) { throw '服务数据权限不匹配' }
  }
  if ($seen.Count -ne 3) { throw '缺少服务专属权限' }
}

function Assert-BackendData {
  if ($common -ine (Join-Path $drive.Name 'ProgramData') -or
      ([IO.File]::GetAttributes($common) -band [IO.FileAttributes]::ReparsePoint)) { throw '数据根不可信' }
  Assert-DataAccess $data 'ReadAndExecute'
  Assert-DataAccess $config 'Read'
  Assert-DataAccess $work 'Modify'
  Assert-DataAccess $logs 'Modify'
  Assert-Artifact $config $ticket.configSha256 1MB
}

function Get-JavaArguments([string]$PayloadId) {
  $jarFile = Join-Path $root "Backend-$PayloadId\collector.jar"
  $settings = $config.Replace('\','/')
  $sqlite = (Join-Path $work 'sqlite\collector.db').Replace('\','/')
  # 不接受外部 XML、启动参数或明文秘密。业务凭据只在批准的受限配置文件中。
  return ('-jar "{0}" --spring.profiles.active=prod --spring.config.location="classpath:/,file:{1}" ' +
    '--server.address=127.0.0.1 --server.port=9090 --server.servlet.context-path=/collector ' +
    '--collector.auth.enabled=true --spring.data.redis.host={2} --spring.data.redis.port={3} ' +
    '--wangbin.config.persistence.mode=sqlite --wangbin.config.sqlite.enabled=true ' +
    '--wangbin.config.sqlite.database-path="{4}" --management.endpoint.health.probes.enabled=true ' +
    '--management.endpoint.health.group.readiness.include=readinessState,redis') -f $jarFile,$settings,$ip,$port,$sqlite
}

function New-BackendXml([string]$Binding) {
  $payloadId = $Binding.Split('|')[0]
  $parameters = [Security.SecurityElement]::Escape((Get-JavaArguments $payloadId))
  # 激活归属与启动命令同一文件、同一次原子切换，不能留下新命令配旧 marker。
  $text = "<!--P26|$Binding--><service><id>$serviceName</id><name>$serviceName</name>" +
    "<executable>$javaExe</executable><arguments>$parameters</arguments><workingdirectory>$work</workingdirectory>" +
    "<logpath>$logs</logpath><log mode=`"roll-by-size`"><sizeThreshold>10240</sizeThreshold><keepFiles>5</keepFiles></log>" +
    '<startmode>Manual</startmode><stoptimeout>120 sec</stoptimeout><stopparentprocessfirst>true</stopparentprocessfirst>' +
    "<serviceaccount><domain>NT SERVICE</domain><user>$serviceName</user><allowservicelogon>false</allowservicelogon></serviceaccount></service>"
  return ,([Text.Encoding]::UTF8.GetBytes($text))
}

function Read-ActiveRelease([string]$XmlPin, [switch]$AllowDamagedJar) {
  $hosts = [IO.Directory]::GetFileSystemEntries($root, 'BackendHost*')
  if ($hosts.Length -ne 1 -or $hosts[0] -cne $hostDir) { throw '服务目录或中断状态不明' }
  Assert-OfflineProgram $hostDir @{'Backend.exe'=$winSwPin; 'Backend.xml'=$XmlPin}
  Assert-Artifact $xml $XmlPin 16384
  $match = [regex]::Match([IO.File]::ReadAllText($xml), '\A<!--P26\|([a-f0-9]{64}(?:\|[a-f0-9]{64}){5}\|(?:NONE|[a-f0-9]{64}))-->')
  if (-not $match.Success) { throw '缺少激活归属' }
  $binding = $match.Groups[1].Value
  $values = $binding.Split('|')
  $used = Join-Path $root ('Used-' + $values[5])
  Assert-Protected $used
  $operation = [IO.File]::ReadAllText($used)
  if (($values[6] -ceq 'NONE' -and $operation -cne 'REGISTER_SERVICE') -or
      ($values[6] -cne 'NONE' -and $operation -cnotin @('UPGRADE_SERVICE','ROLLBACK_SERVICE'))) { throw '缺少激活授权回执' }
  Assert-Artifact $used (Get-BackendDigest ([Text.Encoding]::ASCII.GetBytes($operation))) 64
  if ($values[3] -cne $ticket.policySha256 -or $values[4] -cne $ticket.configSha256 -or
      (Get-BackendDigest (New-BackendXml $binding)) -cne $XmlPin) { throw '激活归属、端点或完整启动参数变化' }
  $activeDir = Join-Path $root ('Backend-' + $values[0])
  Assert-Protected $activeDir
  $manifest = Read-Approved (Join-Path $activeDir 'payload.json') $values[0] 4194304
  $record = Read-Approved (Join-Path $activeDir 'candidate.json') $values[1] 4194304
  if ($manifest.serviceActivation -cne 'APPROVAL_REQUIRED' -or $manifest.servicePolicySha256 -cne $ticket.policySha256 -or
      $manifest.product -cne $payload.product -or $manifest.variant -cne 'with-backend' -or $manifest.platform -cne $payload.platform -or
      $record.artifacts.'payload.json' -cne $values[0] -or $record.jarSha256 -cne $manifest.server.sha256 -or
      $record.artifacts.'collector.jar' -cne $record.jarSha256 -or $record.schema -ne $report.schema) { throw '当前程序身份不符' }
  $activeJarPin = $record.jarSha256
  if ($activeJarPin -isnot [string] -or $activeJarPin -cnotmatch $hex) { throw '当前程序清单摘要无效' }
  if ($AllowDamagedJar) {
    # 只容许已有、受保护并可完整读出的损坏 JAR；缺件、权限异常和其他成员不符仍拒绝。
    $activeJarPin = Get-ProtectedArtifactDigest (Join-Path $activeDir 'collector.jar')
  }
  Assert-OfflineProgram $activeDir @{
    'payload.json'=$values[0]; 'candidate.json'=$values[1]; 'ownership.txt'=$values[2]; 'collector.jar'=$activeJarPin
    'LICENSE'=$record.artifacts.LICENSE; 'THIRD-PARTY-NOTICES.md'=$record.artifacts.'THIRD-PARTY-NOTICES.md'
  }
  if ($values[0] -ceq $id -and ($values[1] -cne $ticket.candidateSha256 -or $values[2] -cne $files['ownership.txt'])) {
    throw '当前程序与首装记录不符'
  }
  return [pscustomobject]@{ Id=$values[0]; Previous=$values[6]; Migrations=$record.migrations;
    DamagedJarPin=$(if ($activeJarPin -cne $record.jarSha256) { $activeJarPin }) }
}

function Assert-Transition($Active) {
  $change = Read-Approved (Join-Path $inbox 'transition.json') $ticket.transitionSha256 16384 @(
    'action','fromPayload','toPayload','activeXmlSha256','backupSha256','writeState','compatibility','damagedActiveJarSha256')
  if ($change.action -cne $ticket.action -or $change.fromPayload -cne $Active.Id -or $change.toPayload -cne $id -or
      $change.activeXmlSha256 -cne $ticket.activeXmlSha256 -or $Active.Id -ceq $id -or
      $change.backupSha256 -isnot [string] -or $change.backupSha256 -cnotmatch $hex -or
      $change.writeState -cne 'FROZEN_NO_NEW_WRITES' -or $change.compatibility -cne 'SAME_SCHEMA_APPROVED' -or
      ($ticket.action -ceq 'ROLLBACK_SERVICE' -and $Active.Previous -cne $id)) { throw '缺少停写、备份或兼容审批' }
  $damagedPin = $change.PSObject.Properties['damagedActiveJarSha256']
  if ($Active.DamagedJarPin) {
    if ($ticket.action -cne 'ROLLBACK_SERVICE' -or -not $damagedPin -or
        $damagedPin.Value -isnot [string] -or $damagedPin.Value -cne $Active.DamagedJarPin) {
      throw '活动 JAR 损坏状态未获本次独立回退批准'
    }
  } elseif ($damagedPin) { throw '活动 JAR 与已批准的损坏现场不符' }
  $before = @($Active.Migrations.PSObject.Properties)
  if ($before.Count -ne $report.schema -or @($report.migrations.PSObject.Properties).Count -ne $before.Count) { throw '结构不完整' }
  foreach ($migration in $before) {
    $name = $migration.Name
    if ($migration.Value -cnotmatch $hex -or $migration.Value -cne $report.migrations.$name) { throw '不支持跨结构自动切换' }
  }
}

function Get-BackendRecord {
  return Get-CimInstance Win32_Service -Filter "Name='$serviceName'" -OperationTimeoutSec 5
}

function Assert-ScmIdentity([switch]$Creating) {
  $record = Get-BackendRecord
  $image = '"' + $wrapper + '"'
  if (-not $record -or $record.PathName -ine $image -or $record.StartName -ine $account -or
      $record.StartMode -ne 'Manual' -or $record.Name -ine $serviceName) { throw '服务注册身份不匹配' }
  $key = [Microsoft.Win32.Registry]::LocalMachine.OpenSubKey("SYSTEM\CurrentControlSet\Services\$serviceName", $false)
  if (-not $key) { throw '无法读取服务配置' }
  try {
    if ($key.GetValue('Type') -ne 16 -or $key.GetValue('Start') -ne 3 -or $key.GetValue('ObjectName') -ine $account -or
        $key.GetValue('ImagePath', $null, 'DoNotExpandEnvironmentNames') -ine $image -or
        $key.GetValue('DependOnService') -or $key.GetValue('DependOnGroup') -or $key.GetValue('FailureActions') -or
        $key.GetValue('Environment') -or 'TriggerInfo' -in $key.GetSubKeyNames()) { throw '服务配置不受控' }
    if (-not $Creating -and $key.GetValue('ServiceSidType') -ne 1) { throw '服务 SID 未启用' }
  } finally { $key.Dispose() }
  if ($Creating) {
    if ($record.State -ne 'Stopped' -or $record.ProcessId -ne 0) { throw '注册期间状态改变' }
    return
  }
  if ([Security.Principal.NTAccount]::new($account).Translate([Security.Principal.SecurityIdentifier]).Value -ne $serviceSid) {
    throw '虚拟账号不符'
  }
  $security = [Security.AccessControl.RawSecurityDescriptor]::new((Invoke-BackendSc "sdshow $serviceName"))
  if (-not ($security.ControlFlags -band [Security.AccessControl.ControlFlags]::DiscretionaryAclProtected) -or
      $security.DiscretionaryAcl.Count -ne 2) { throw '服务访问控制不符' }
  $expected = @('S-1-5-18','S-1-5-32-544')
  foreach ($ace in $security.DiscretionaryAcl) {
    if ($ace.AceType -ne 'AccessAllowed' -or $ace.SecurityIdentifier.Value -notin $expected -or
        $ace.AceFlags -ne 'None' -or $ace.AccessMask -notin @(0x10000000,0xF01FF)) { throw '服务权限不符' }
    $expected = @($expected | Where-Object { $_ -ne $ace.SecurityIdentifier.Value })
  }
  return $record
}

function Assert-ProcessSid($Process) {
  $owner = Invoke-CimMethod -InputObject $Process -MethodName GetOwnerSid -OperationTimeoutSec 5
  if ($owner.ReturnValue -ne 0 -or $owner.Sid -ne $serviceSid) { throw '进程令牌身份不符' }
}

function Get-RunningIdentity($Record, [switch]$ForStop) {
  if ($Record.State -ne 'Running' -or $Record.ProcessId -le 0) { throw '服务未稳定运行' }
  $parentId = [int]$Record.ProcessId
  $parent = Get-CimInstance Win32_Process -Filter "ProcessId=$parentId" -OperationTimeoutSec 5
  $quoted = '"' + $wrapper + '"'
  if (-not $parent -or -not $parent.CreationDate -or $parent.ExecutablePath -ine $wrapper -or
      $parent.CommandLine -inotin @($quoted, ($quoted + ' //RS//' + $serviceName))) { throw '宿主进程身份不符' }
  Assert-ProcessSid $parent
  $child = $null
  foreach ($entry in Get-CimInstance Win32_Process -Filter "ParentProcessId=$parentId" -OperationTimeoutSec 5) {
    if (-not $entry.CreationDate -or $entry.CreationDate -lt $parent.CreationDate) { throw '子进程归属不明' }
    Assert-ProcessSid $entry
    if ($entry.ExecutablePath -ieq (Join-Path ([Environment]::SystemDirectory) 'conhost.exe')) { continue }
    if ($child -or $entry.ExecutablePath -ine $javaExe -or
        $entry.CommandLine -cne ('"' + $javaExe + '" ' + (Get-JavaArguments $id))) { throw 'Java 子进程不符' }
    $child = $entry
  }
  if (-not $child) { throw '未确认 Java 子进程' }
  $listeners = @(Get-CimInstance -Namespace root/StandardCimv2 -ClassName MSFT_NetTCPConnection -OperationTimeoutSec 5 `
    -Filter "State=2 AND (LocalPort=9090 OR OwningProcess=$($child.ProcessId) OR OwningProcess=$parentId)")
  if ($ForStop -and $listeners.Count -eq 0) {
    # 只放行已证明归属的宿主和 Java；端口查询失败或有外来监听均不能当作空闲。
    if (9090 -in @([Net.NetworkInformation.IPGlobalProperties]::GetIPGlobalProperties().GetActiveTcpListeners() |
        ForEach-Object { $_.Port })) { throw '端口状态不一致' }
  } elseif ($listeners.Count -ne 1 -or $listeners[0].LocalPort -ne 9090 -or $listeners[0].LocalAddress -cne '127.0.0.1' -or
      $listeners[0].OwningProcess -ne $child.ProcessId) { throw '未确认唯一回环监听' }
  $again = Get-BackendRecord
  if ($again.ProcessId -ne $parentId -or $again.State -ne 'Running' -or $again.PathName -ine $Record.PathName) { throw '服务进程变化' }
  foreach ($process in @($parent, $child)) {
    $check = Get-CimInstance Win32_Process -Filter "ProcessId=$($process.ProcessId)" -OperationTimeoutSec 5
    if (-not $check -or $check.CreationDate -ne $process.CreationDate -or $check.ParentProcessId -ne $process.ParentProcessId) {
      throw '宿主或 Java 进程变化'
    }
  }
  return "$parentId|$($parent.CreationDate.Ticks)|$($child.ProcessId)|$($child.CreationDate.Ticks)"
}

function Assert-OriginalProcessesExited([string]$Stamp) {
  $parts = $Stamp.Split('|')
  for ($i = 0; $i -lt $parts.Length; $i += 2) {
    $process = Get-CimInstance Win32_Process -Filter "ProcessId=$($parts[$i])" -OperationTimeoutSec 5
    if ($process -and (-not $process.CreationDate -or $process.CreationDate.Ticks -eq [long]$parts[$i + 1])) {
      throw '原服务进程尚未确认退出'
    }
  }
}

function Assert-Stopped($Record) {
  if ($Record.State -ne 'Stopped' -or $Record.ProcessId -ne 0) { throw '必须先受控停机' }
  Assert-NoConflict
  Assert-NoProcess
}

function Test-BackendReady {
  # 仅探测已确认监听归属的回环地址，不转发凭据，不跟随重定向，不输出响应正文。
  $request = [Net.HttpWebRequest]::Create('http://127.0.0.1:9090/collector/actuator/health/readiness')
  $request.Proxy = $null
  $request.AllowAutoRedirect = $false
  $request.KeepAlive = $false
  $request.Timeout = 2500
  $request.ReadWriteTimeout = 2500
  $response = $null
  try {
    $response = $request.GetResponse()
    if ([int]$response.StatusCode -ne 200 -or $response.ContentLength -gt 65536) { throw '就绪响应异常' }
    $stream = $response.GetResponseStream()
    $buffer = [byte[]]::new(65537)
    $length = 0
    $timer = [Diagnostics.Stopwatch]::StartNew()
    do {
      $count = $stream.Read($buffer, $length, $buffer.Length - $length)
      $length += $count
      if ($length -gt 65536 -or $timer.ElapsedMilliseconds -gt 3000) { throw '就绪响应超限' }
    } while ($count -gt 0)
    $health = [Text.Encoding]::UTF8.GetString($buffer, 0, $length) | ConvertFrom-Json
    return ($health.status -is [string] -and $health.status -ceq 'UP')
  } catch [Net.WebException] {
    $response = $_.Exception.Response
    if ($response -and [int]$response.StatusCode -ne 503) { throw '就绪端点不可用' }
    return $false
  } finally { if ($response) { $response.Dispose() } }
}

function Wait-BackendState([string]$State) {
  $deadline = [DateTime]::UtcNow.AddSeconds(150)
  do {
    $record = Get-BackendRecord
    if ($record.State -eq $State) {
      if ($State -eq 'Stopped') { Assert-Stopped (Assert-ScmIdentity); return }
      $ports = [Net.NetworkInformation.IPGlobalProperties]::GetIPGlobalProperties().GetActiveTcpListeners()
      if (9090 -in @($ports | ForEach-Object { $_.Port })) {
        $stamp = Get-RunningIdentity (Assert-ScmIdentity)
        if (Test-BackendReady) {
          if ((Get-RunningIdentity (Assert-ScmIdentity)) -cne $stamp) { throw '就绪探测期间进程变化' }
          return
        }
      }
    }
    Start-Sleep -Milliseconds 500
  } while ([DateTime]::UtcNow -lt $deadline)
  throw '服务状态未能在时限内核实'
}

function Register-BackendHost([byte[]]$Bytes, [string]$XmlPin) {
  Assert-NoBackend
  $stage = $hostDir + '.pending'
  [void](New-Item -ItemType Directory -Path $stage -ErrorAction Stop)
  Assert-Protected $stage
  [IO.File]::Copy((Join-Path $vendor 'WinSW.exe'), (Join-Path $stage 'Backend.exe'), $false)
  Write-NewBytes (Join-Path $stage 'Backend.xml') $Bytes
  Assert-OfflineProgram $stage @{'Backend.exe'=$winSwPin; 'Backend.xml'=$XmlPin}
  [IO.Directory]::Move($stage, $hostDir)
  [void](Read-ActiveRelease $XmlPin)
  Assert-NoConflict
  Assert-NoProcess
  Assert-NoBackendRegistration
  Assert-CurrentTicket
  # 只创建新服务，冲突时 create 失败即停。管理员不执行包装器，也不让其以系统身份启动。
  [void](Invoke-BackendSc ('create {0} type= own start= demand binPath= "\"{1}\"" obj= "{2}"' -f $serviceName,$wrapper,$account))
  Assert-ScmIdentity -Creating
  [void](Invoke-BackendSc "sidtype $serviceName unrestricted")
  Assert-ScmIdentity -Creating
  [void](Invoke-BackendSc ('sdset {0} "D:P(A;;GA;;;SY)(A;;GA;;;BA)"' -f $serviceName))
  Assert-Stopped (Assert-ScmIdentity)
}

function Invoke-BackendService {
  $serviceName = 'WangbinCollector-Backend'
  $account = 'NT SERVICE\' + $serviceName
  $sid = [regex]::Matches((Invoke-BackendSc "showsid $serviceName"), 'S-1-5-80-(?:\d+-){4}\d+')
  if ($sid.Count -ne 1) { throw '无法确定服务 SID' }
  $serviceSid = $sid[0].Value
  $vendor = Join-Path $root 'WinSW'
  $hostDir = Join-Path $root 'BackendHost'
  $wrapper = Join-Path $hostDir 'Backend.exe'
  $xml = Join-Path $hostDir 'Backend.xml'
  $javaExe = Join-Path $java 'bin\java.exe'
  $common = [Environment]::GetFolderPath('CommonApplicationData')
  $data = Join-Path $common $serviceName
  $config = Join-Path $data 'backend.properties'
  $work = Join-Path $data 'work'
  $logs = Join-Path $data 'logs'
  $winSwPin = Assert-ServiceMaterials
  Assert-BackendData
  $script:failure = 26
  $action = $ticket.action
  $switching = $action -cin @('UPGRADE_SERVICE','ROLLBACK_SERVICE')
  $rollback = $action -ceq 'ROLLBACK_SERVICE'
  $previous = 'NONE'
  if ($action -ceq 'REGISTER_SERVICE') {
    Assert-NoBackend
    Assert-NoConflict
  } else {
    $active = Read-ActiveRelease $ticket.activeXmlSha256 -AllowDamagedJar:$rollback
    $record = Assert-ScmIdentity
    if ($switching) {
      Assert-Transition $active
      $previous = $active.Id
    } elseif ($active.Id -cne $id) { throw '申请不属于当前服务' }
    if ($action -ceq 'STOP_SERVICE' -or ($action -ceq 'VERIFY_SERVICE' -and $record.State -eq 'Running')) {
      $processStamp = Get-RunningIdentity $record -ForStop:($action -ceq 'STOP_SERVICE')
    } else { Assert-Stopped $record }
    if ($action -ceq 'VERIFY_SERVICE') {
      if ($ConfirmPayload -or $ConfirmAction) { throw '只读核对不接受写确认' }
      Write-Output "已核对服务归属与状态：$($record.State)；未确认应用就绪。"
      return
    }
  }
  Confirm-Maintenance
  if (-not $ConfirmPayload) { return }
  $script:failure = 27
  Assert-BackendData
  Assert-OfflineProgram $target $files
  Assert-CurrentTicket
  if ($switching -or $action -ceq 'REGISTER_SERVICE') {
    $binding = @($id,$ticket.candidateSha256,$files['ownership.txt'],$ticket.policySha256,$ticket.configSha256,$ApprovalSha256,$previous) -join '|'
    $bytes = New-BackendXml $binding
    $newPin = Get-BackendDigest $bytes
    if ($switching) {
      $next = Join-Path $root ("Next-$ApprovalSha256.xml")
      $backup = Join-Path $root ("Previous-$ApprovalSha256.xml")
      if ([IO.Directory]::GetFileSystemEntries($root, [IO.Path]::GetFileName($backup)).Length) { throw '拒绝覆盖历史记录' }
      Write-NewBytes $next $bytes
      Assert-Artifact $next $newPin 16384
      Assert-Transition (Read-ActiveRelease $ticket.activeXmlSha256 -AllowDamagedJar:$rollback)
      Assert-Stopped (Assert-ScmIdentity)
      Assert-CurrentTicket
      [IO.File]::Replace($next, $xml, $backup)
      Assert-Artifact $backup $ticket.activeXmlSha256 16384
    } else { Register-BackendHost $bytes $newPin }
    if ((Read-ActiveRelease $newPin).Id -cne $id) { throw '切换未确认' }
    Assert-Stopped (Assert-ScmIdentity)
    Write-Output "已绑定 $id；服务保持停止。activeXmlSha256=$newPin"
    return
  }
  [void](Read-ActiveRelease $ticket.activeXmlSha256)
  $record = Assert-ScmIdentity
  if ($action -ceq 'STOP_SERVICE') {
    if ((Get-RunningIdentity $record -ForStop) -cne $processStamp) { throw '进程身份已变化' }
    Assert-CurrentTicket
    [void](Invoke-BackendSc "stop $serviceName")
    Wait-BackendState 'Stopped'
    Assert-OriginalProcessesExited $processStamp
    Write-Output '已确认服务停止、进程退出和端口释放；不代表已完成停写备份。'
    return
  }
  Assert-Stopped $record
  Assert-CurrentTicket
  if ($action -ceq 'START_SERVICE') {
    [void](Invoke-BackendSc "start $serviceName")
    Wait-BackendState 'Running'
    Write-Output '已确认 SCM、进程、回环监听和 readiness。尚未验收业务鉴权、采集和持久化。'
  } elseif ($action -ceq 'UNINSTALL_SERVICE') {
    [void](Invoke-BackendSc "delete $serviceName")
    $deadline = [DateTime]::UtcNow.AddSeconds(15)
    while (Get-BackendRecord) {
      if ([DateTime]::UtcNow -gt $deadline) { throw '服务仍在删除中' }
      Start-Sleep -Milliseconds 500
    }
    Assert-NoProcess
    Assert-NoConflict
    Assert-NoBackendRegistration
    Remove-VerifiedProgram $hostDir @{'Backend.exe'=$winSwPin; 'Backend.xml'=$ticket.activeXmlSha256}
    Assert-NoBackend
    Write-Output '已注销本产品服务并移除宿主，离线版本、配置和数据仍保留。'
  } else { throw '拒绝未知操作' }
}
