#requires -Version 5.1
[CmdletBinding()]
param(
  [Parameter(Mandatory)][ValidatePattern('\A[a-f0-9]{64}\z')][string]$ApprovalSha256,
  [ValidatePattern('\A[a-f0-9]{64}\z')][string]$ConfirmPayload,
  [ValidateSet('REMOVE_OFFLINE','REGISTER_SERVICE','START_SERVICE','STOP_SERVICE','UPGRADE_SERVICE',
               'ROLLBACK_SERVICE','UNINSTALL_SERVICE')][string]$ConfirmAction
)

# 运维独立核准。服务操作必须绑定动作，不接受路径或任意命令。
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$script:failure = 21
$hex = '\A[a-f0-9]{64}\z'

function Assert-Protected([string]$Path) {
  $trusted = @('S-1-5-18','S-1-5-32-544','S-1-5-80-956008885-3418522649-1831038044-1853292631-2271478464')
  if ([IO.File]::GetAttributes($Path) -band [IO.FileAttributes]::ReparsePoint) { throw '拒绝链接' }
  $acl = Get-Acl -LiteralPath $Path
  if ($acl.GetOwner([Security.Principal.SecurityIdentifier]).Value -notin $trusted -or
      -not $acl.AreAccessRulesCanonical -or -not $acl.Access.Count) { throw '不明确的归属' }
  $writes = [Security.AccessControl.FileSystemRights]'Write, Delete, DeleteSubdirectoriesAndFiles, ChangePermissions, TakeOwnership'
  foreach ($ace in $acl.GetAccessRules($true, $true, [Security.Principal.SecurityIdentifier])) {
    if ($ace.IdentityReference.Value -eq 'S-1-3-0' -and ($ace.PropagationFlags -band [Security.AccessControl.PropagationFlags]::InheritOnly)) { continue }
    if ($ace.AccessControlType -eq 'Allow' -and ([int]$ace.FileSystemRights -band ([int]$writes -bor 0x50000000)) -and
        $ace.IdentityReference.Value -notin $trusted) { throw '存在非受控写权限' }
  }
}

function Get-ProtectedArtifactDigest([string]$Path, [long]$Limit = 1GB) {
  Assert-Protected $Path
  $item = Get-Item -LiteralPath $Path -Force
  $streams = @(Get-Item -LiteralPath $Path -Stream * -Force)
  if ($item.PSIsContainer -or $item.LinkType -or $streams.Count -ne 1 -or $streams[0].Stream -cne ':$DATA' -or
      $item.Length -le 0 -or $item.Length -gt $Limit) { throw '文件类型、链接、数据流或大小不符' }
  return (Get-FileHash -LiteralPath $Path -Algorithm SHA256 -ErrorAction Stop).Hash.ToLowerInvariant()
}

function Assert-Artifact([string]$Path, $Pin, [long]$Limit = 1GB) {
  if ($Pin -isnot [string] -or $Pin -cnotmatch $hex -or (Get-ProtectedArtifactDigest $Path $Limit) -cne $Pin) {
    throw '文件与独立批准不符'
  }
}

function Read-Approved([string]$Path, $Pin, [long]$Limit, [string[]]$Keys) {
  Assert-Artifact $Path $Pin $Limit
  $text = [Text.UTF8Encoding]::new($false, $true).GetString([IO.File]::ReadAllBytes($Path)).TrimStart([char]0xfeff)
  if ($Keys) {
    $field = '"([A-Za-z0-9]+)"\s*:\s*(?:"[A-Za-z0-9._-]+"|[0-9]+)'
    if ($text -cnotmatch ('\A\s*\{\s*' + $field + '(?:\s*,\s*' + $field + ')*\s*\}\s*\z')) { throw '批准单格式无效' }
    $seen = [Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
    foreach ($match in [regex]::Matches($text, $field)) {
      $key = $match.Groups[1].Value
      if ($key -cnotin $Keys -or -not $seen.Add($key)) { throw '批准单字段无效' }
    }
  }
  $value = $text | ConvertFrom-Json
  Assert-Artifact $Path $Pin $Limit
  return $value
}

function Assert-OfflineProgram([string]$Folder, [hashtable]$Files) {
  Assert-Protected $Folder
  $entries = [IO.Directory]::GetFileSystemEntries($Folder)
  if ($entries.Length -ne $Files.Count) { throw '程序成员不符' }
  foreach ($entry in $entries) {
    if ([IO.Path]::GetFileName($entry) -cnotin $Files.Keys) { throw '程序成员名不符' }
  }
  foreach ($name in $Files.Keys) { Assert-Artifact (Join-Path $Folder $name) $Files[$name] }
}

function Assert-CurrentTicket {
  Assert-Artifact (Join-Path $inbox 'offline.json') $ApprovalSha256 16384
  if ([DateTimeOffset]::UtcNow.ToUnixTimeSeconds() -ge $ticket.expires) { throw '审批过期' }
}

function Write-NewBytes([string]$Path, [byte[]]$Bytes) {
  $stream = [IO.File]::Open($Path, [IO.FileMode]::CreateNew)
  try { $stream.Write($Bytes, 0, $Bytes.Length); $stream.Flush($true) } finally { $stream.Dispose() }
}

function Confirm-Maintenance {
  Assert-CurrentTicket
  if (-not $ConfirmPayload -and -not $ConfirmAction) {
    Write-Output "仅预览：$($ticket.action) $id；没有执行任何变更。"
    return
  }
  if ($ConfirmPayload -cne $id -or $ConfirmAction -cne $ticket.action) { throw '须分别确认目标和本次动作' }
  # 一次性消费服务和移除授权，失败也不得持原票重试。
  Write-NewBytes (Join-Path $root ('Used-' + $ApprovalSha256)) ([Text.Encoding]::ASCII.GetBytes($ticket.action))
}

function Remove-VerifiedProgram([string]$Folder, [hashtable]$Members) {
  Assert-OfflineProgram $Folder $Members
  foreach ($name in $Members.Keys) {
    $handle = [IO.File]::Open((Join-Path $Folder $name), 'Open', 'Read', 'None')
    $handle.Dispose()
  }
  $detached = $Folder + '.removing'
  [IO.Directory]::Move($Folder, $detached)
  Assert-OfflineProgram $detached $Members
  foreach ($name in $Members.Keys) {
    $path = Join-Path $detached $name
    Assert-Protected $detached
    Assert-Artifact $path $Members[$name]
    [IO.File]::Delete($path)
  }
  [IO.Directory]::Delete($detached, $false)
}

function Install-OfflineProgram {
  $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
  if (-not [Environment]::Is64BitProcess -or [Runtime.InteropServices.RuntimeInformation]::OSArchitecture.ToString() -cne 'X64' -or
      -not [Security.Principal.WindowsPrincipal]::new($identity).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    throw '仅限已独立批准的管理员，不请求提升权限'
  }
  $programs = [Environment]::GetFolderPath('ProgramFiles')
  $root = Join-Path $programs 'WangbinCollector'
  $inbox = Join-Path $root 'BackendInbox'
  $java = Join-Path $root 'Java17'
  $drive = [IO.DriveInfo]::new([IO.Path]::GetPathRoot($programs))
  if ($drive.DriveType -ne 'Fixed' -or $drive.DriveFormat -ne 'NTFS' -or
      $programs -ine (Join-Path $drive.Name 'Program Files') -or $PSScriptRoot -ine $inbox -or
      $PSCommandPath -ine (Join-Path $inbox 'Install-Backend.ps1')) { throw '必须从固定的受控收件目录执行' }
  foreach ($entry in @($programs, $root, $inbox, $java)) { Assert-Protected $entry }
  $ticket = Read-Approved (Join-Path $inbox 'offline.json') $ApprovalSha256 16384 @(
    'action','payloadSha256','operatorSid','machine','expires','candidateSha256','requestSha256','originalApprovalSha256',
    'removalSha256','policySha256','configSha256','activeXmlSha256','transitionSha256')
  $id = $ticket.payloadSha256
  $now = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
  $serviceAction = $ticket.action -cin @('REGISTER_SERVICE','VERIFY_SERVICE','START_SERVICE','STOP_SERVICE',
                                        'UPGRADE_SERVICE','ROLLBACK_SERVICE','UNINSTALL_SERVICE')
  if ($ticket.action -isnot [string] -or $id -isnot [string] -or
      (-not $serviceAction -and $ticket.action -cnotin @('INSTALL_OFFLINE','RESUME_OFFLINE','VERIFY_OFFLINE','REMOVE_OFFLINE')) -or
      $id -cnotmatch $hex -or $ticket.operatorSid -isnot [string] -or $ticket.operatorSid -cne $identity.User.Value -or
      $ticket.machine -isnot [string] -or $ticket.machine -ine [Environment]::MachineName -or
      ($ticket.expires -isnot [long] -and $ticket.expires -isnot [int]) -or
      $ticket.expires -le $now -or $ticket.expires -gt ($now + 86400)) { throw '不是本次授权' }
  $fresh = $ticket.action -ceq 'INSTALL_OFFLINE'
  $verify = $ticket.action -ceq 'VERIFY_OFFLINE'
  $remove = $ticket.action -ceq 'REMOVE_OFFLINE'
  $extra = @()
  if ($remove) { $extra += 'removalSha256' }
  if ($serviceAction) {
    $extra += @('policySha256','configSha256')
    if ($ticket.action -cne 'REGISTER_SERVICE') { $extra += 'activeXmlSha256' }
    if ($ticket.action -cin @('UPGRADE_SERVICE','ROLLBACK_SERVICE')) { $extra += 'transitionSha256' }
  }
  foreach ($key in @('removalSha256','policySha256','configSha256','activeXmlSha256','transitionSha256')) {
    if ($key -cin $extra) {
      if ($ticket.$key -isnot [string] -or $ticket.$key -cnotmatch $hex) { throw '缺少操作绑定' }
    } elseif ($ticket.PSObject.Properties[$key]) { throw '多余的操作绑定' }
  }
  if ($ConfirmAction -and -not ($serviceAction -or $remove)) { throw '不允许交叉确认' }
  $original = $ApprovalSha256
  if ($fresh) {
    if ($ticket.PSObject.Properties['originalApprovalSha256']) { throw '首装不得引用旧授权' }
  } else {
    $original = $ticket.originalApprovalSha256
    if ($original -isnot [string] -or $original -cnotmatch $hex -or $original -ceq $ApprovalSha256) { throw '缺少原始审批绑定' }
  }
  $script:failure = 22
  $payload = Read-Approved (Join-Path $inbox 'payload.json') $id 4194304
  $report = Read-Approved (Join-Path $inbox 'candidate.json') $ticket.candidateSha256 4194304
  Assert-Artifact $PSCommandPath $payload.buildInputs.'collector-desktop/windows/Install-Backend.ps1' 1MB
  if ($payload.product -cne 'com.wangbin.collector.desktop' -or $payload.platform -cne 'win32-x64' -or $payload.variant -cne 'with-backend' -or
      $payload.run.id -cnotmatch '\A[1-9]\d*\z' -or $payload.run.attempt -cnotmatch '\A[1-9]\d*\z' -or
      $payload.format -ne 1 -or $payload.status -cne 'CANDIDATE' -or
      $payload.run.repository -ine 'DABIN-HUB/data-collection-service' -or $payload.run.ci -cnotmatch '\A[1-9]\d*:[1-9]\d*\z' -or
      $null -ne $payload.signature -or $null -ne $report.signature -or $report.status -cne 'CANDIDATE' -or $report.format -ne 1 -or
      $report.origin.modified -isnot [bool] -or $report.origin.modified -or $report.origin.lockSha256 -cne $payload.origin.lockSha256 -or
      $report.origin.sourceSha256 -cne $payload.origin.sourceSha256 -or $report.origin.webSha256 -cne $payload.origin.webSha256 -or
      $payload.origin.modified -isnot [bool] -or $payload.origin.modified -or $payload.server.path -cne 'server/collector.jar' -or
      $payload.origin.revision -cnotmatch '\A[a-f0-9]{40}\z' -or $report.origin.revision -cne $payload.origin.revision -or
      $report.artifacts.'payload.json' -cne $id -or $report.schema -ne 3 -or $report.jarSha256 -cne $payload.server.sha256 -or
      $report.artifacts.'collector.jar' -cne $report.jarSha256 -or
      $report.artifacts.'Install-Backend.ps1' -cne $payload.buildInputs.'collector-desktop/windows/Install-Backend.ps1') { throw '候选来源不匹配' }
  $helperKey = 'collector-desktop/windows/Backend-Service.ps1'
  if ($payload.serviceActivation -ceq 'APPROVAL_REQUIRED') {
    if ($payload.servicePolicySha256 -isnot [string] -or $payload.servicePolicySha256 -cnotmatch $hex -or
        $payload.buildInputs.$helperKey -cnotmatch $hex -or
        $report.artifacts.'Backend-Service.ps1' -cne $payload.buildInputs.$helperKey) { throw '服务入口摘要不匹配' }
  } elseif ($payload.serviceActivation -cne 'BLOCKED' -or $serviceAction -or $null -ne $payload.servicePolicySha256 -or
            $payload.buildInputs.PSObject.Properties[$helperKey] -or $report.artifacts.PSObject.Properties['Backend-Service.ps1']) {
    throw '未获服务资格'
  }
  $requestPath = Join-Path $inbox 'backend-request.txt'
  Assert-Artifact $requestPath $ticket.requestSha256 512
  $parts = [IO.File]::ReadAllText($requestPath).Split('|')
  if ($parts.Length -ne 7 -or $parts[0] -cne 'InstallLocal' -or $parts[1] -cne $id -or
      $parts[2] -cnotin @('A','B') -or $parts[3] -cnotmatch '\AS-1-5-21-(?:\d+-){3}\d+\z' -or
      $parts[5] -cnotin @('TCP_ONLY','PING') -or $parts[6] -cne $report.jarSha256) { throw '安装申请不匹配' }
  $approvalPath = Join-Path $java 'approval.json'
  $approval = Read-Approved $approvalPath $parts[4] 16384 @('format','payloadSha256','sourceId','approvalId',
    'releaseSha256','javaSha256','jvmSha256','modulesSha256','licenseSha256','redisAddress','redisPort','redisProbe')
  $probe = 'TCP_ONLY'
  if ($approval.PSObject.Properties['redisProbe']) { $probe = $approval.redisProbe }
  $ip = [Net.IPAddress]::Parse([string]$approval.redisAddress)
  $port = $approval.redisPort
  if ($approval.payloadSha256 -isnot [string] -or $approval.payloadSha256 -cne $id -or
      ($approval.format -isnot [int] -and $approval.format -isnot [long]) -or $approval.format -ne 1 -or
      $probe -isnot [string] -or $probe -cne $parts[5] -or $approval.redisAddress -isnot [string] -or
      $approval.sourceId -isnot [string] -or $approval.approvalId -isnot [string] -or
      $ip.AddressFamily -ne 'InterNetwork' -or $ip.ToString() -cne $approval.redisAddress -or
      $ip.GetAddressBytes()[0] -eq 0 -or $ip.GetAddressBytes()[0] -ge 224 -or
      ($port -isnot [long] -and $port -isnot [int]) -or $port -lt 1 -or $port -gt 65535 -or
      $approval.sourceId -notmatch '\A[A-Za-z0-9._-]{1,100}\z' -or $approval.approvalId -notmatch '\A[A-Za-z0-9._-]{1,100}\z') { throw '运行库批准不匹配' }
  foreach ($dir in @('bin','bin\server','lib')) { Assert-Protected (Join-Path $java $dir) }
  $pins = @{'release'=$approval.releaseSha256; 'bin\java.exe'=$approval.javaSha256; 'bin\server\jvm.dll'=$approval.jvmSha256
            'lib\modules'=$approval.modulesSha256; 'LICENSE.txt'=$approval.licenseSha256}
  foreach ($name in $pins.Keys) { Assert-Artifact (Join-Path $java $name) $pins[$name] }
  # 普通用户申请不是可信证明，运维端独立核对两个 PE 的真实架构。
  foreach ($name in @('bin\java.exe', 'bin\server\jvm.dll')) {
    $reader = [IO.BinaryReader]::new([IO.File]::OpenRead((Join-Path $java $name)))
    try {
      if ($reader.ReadUInt16() -ne 0x5a4d) { throw '不是可执行文件' }
      $reader.BaseStream.Position = 60
      $reader.BaseStream.Position = $reader.ReadUInt32()
      if ($reader.ReadUInt32() -ne 0x4550 -or $reader.ReadUInt16() -ne 0x8664) { throw '架构不符' }
    } finally { $reader.Dispose() }
  }
  $release = [IO.File]::ReadAllText((Join-Path $java 'release'))
  if ($release -notmatch '(?m)^JAVA_VERSION="17(?:\.[0-9]+)*"\r?$' -or $release -notmatch '(?m)^OS_NAME="Windows"\r?$' -or
      $release -notmatch '(?m)^OS_ARCH="(?:amd64|x86_64)"\r?$') { throw '运行库标识不符' }
  # 收件目录中的申请与审批包含操作主体，不复制到程序发布目录。
  $files = @{'payload.json'=$id; 'candidate.json'=$ticket.candidateSha256; 'collector.jar'=$report.jarSha256}
  foreach ($name in @('LICENSE','THIRD-PARTY-NOTICES.md')) {
    $license = @($payload.files | Where-Object { $_.path -ceq $name })
    if ($license.Count -ne 1 -or $license[0].sha256 -cne $report.artifacts.$name) { throw '许可凭据不匹配' }
    $files[$name] = $license[0].sha256
  }
  foreach ($name in $files.Keys) { Assert-Artifact (Join-Path $inbox $name) $files[$name] }
  $script:failure = 23
  if (-not $serviceAction) { Assert-NoConflict }
  $target = Join-Path $root ('Backend-' + $id)
  $pending = $target + '.pending'
  $existing = [IO.Directory]::GetFileSystemEntries($root, ('Backend-' + $id + '*'))
  # 只保存摘要，不携带个人信息或授权文件。恢复须重新审批并匹配首装绑定，绝不接管同名目录。
  $receipt = [Text.Encoding]::ASCII.GetBytes("INSTALL_OFFLINE|$id|$original|$($ticket.candidateSha256)|$($ticket.requestSha256)")
  $hash = [Security.Cryptography.SHA256]::Create()
  try { $files['ownership.txt'] = [BitConverter]::ToString($hash.ComputeHash($receipt)).Replace('-', '').ToLowerInvariant() }
  finally { $hash.Dispose() }
  if ($fresh) {
    if ($existing.Length) { throw '已存在目标或中断现场' }
  } else {
    $expected = if ($ticket.action -ceq 'RESUME_OFFLINE') { $pending } else { $target }
    if ($existing.Length -ne 1 -or $existing[0] -cne $expected) { throw '目标或中断现场不唯一' }
    Assert-OfflineProgram $expected $files
    if ($remove) {
      $handoff = Join-Path $inbox 'backend-removal.txt'
      Assert-Artifact $handoff $ticket.removalSha256 1024
      if ([IO.File]::ReadAllText($handoff) -cne ('REMOVE_OFFLINE|' + ($parts -join '|'))) { throw '卸载交接与首装申请不匹配' }
      Assert-NoBackend
      Confirm-Maintenance
      if (-not $ConfirmPayload) { return }
      $script:failure = 28
      Assert-NoConflict
      Assert-NoBackend
      Assert-CurrentTicket
      Remove-VerifiedProgram $target $files
      Write-Output "已移除离线程序 $id；未删除配置或业务数据。"
      return
    }
    if ($serviceAction) {
      $script:failure = 25
      if ($ticket.policySha256 -cne $payload.servicePolicySha256) { throw '审批策略与候选不符' }
      $helper = Join-Path $inbox 'Backend-Service.ps1'
      Assert-Artifact $helper $payload.buildInputs.$helperKey 1MB
      . $helper
      Invoke-BackendService
      return
    }
    if ($verify) {
      if ($ConfirmPayload) { throw '只读核对不接受写入确认' }
      Write-Output "离线程序归属与内容已核对：$target；未变更程序、服务或业务数据。"
      return
    }
  }
  if ($drive.AvailableFreeSpace -lt (([IO.FileInfo](Join-Path $inbox 'collector.jar')).Length + 128MB)) { throw '空间不足' }
  if (-not $ConfirmPayload) { Write-Output "仅预览：$($ticket.action) $target；确认前另核对原件、依赖和审批。"; return }
  if ($ConfirmPayload -cne $id) { throw '确认不匹配' }
  $script:failure = 24
  if ($fresh) {
    [void](New-Item -ItemType Directory -Path $pending -ErrorAction Stop)
    Assert-Protected $pending
    Write-NewBytes (Join-Path $pending 'ownership.txt') $receipt
    foreach ($name in $files.Keys) {
      if ($name -cne 'ownership.txt') { [IO.File]::Copy((Join-Path $inbox $name), (Join-Path $pending $name), $false) }
    }
  }
  foreach ($entry in @($programs, $root, $inbox, $java)) { Assert-Protected $entry }
  Assert-Artifact (Join-Path $inbox 'offline.json') $ApprovalSha256 16384
  Assert-Artifact $requestPath $ticket.requestSha256 512
  Assert-Artifact $approvalPath $parts[4] 16384
  foreach ($name in $pins.Keys) { Assert-Artifact (Join-Path $java $name) $pins[$name] }
  Assert-OfflineProgram $pending $files
  Assert-NoConflict
  if ([DateTimeOffset]::UtcNow.ToUnixTimeSeconds() -ge $ticket.expires) { throw '审批过期' }
  [IO.Directory]::Move($pending, $target)
  Assert-OfflineProgram $target $files
  Write-Output "离线程序已核对：$target；未注册、切换或运行服务。"
}

function Assert-NoBackendRegistration {
  $key = [Microsoft.Win32.Registry]::LocalMachine.OpenSubKey('SYSTEM\CurrentControlSet\Services', $false)
  if ($null -eq $key) { throw '无法确认服务缺席' }
  try {
    if ('WangbinCollector-Backend' -in $key.GetSubKeyNames()) { throw '须先独立卸载后端服务' }
  } finally { $key.Dispose() }
  if (Get-CimInstance Win32_Service -Filter "Name='WangbinCollector-Backend'" -OperationTimeoutSec 5) { throw '服务仍存在' }
}

function Assert-NoBackend {
  Assert-NoBackendRegistration
  if ([IO.Directory]::GetFileSystemEntries($root, 'BackendHost*').Length) { throw '宿主仍存在' }
  Assert-NoProcess
}

function Assert-NoProcess {
  foreach ($process in Get-CimInstance Win32_Process -Filter "Name='Backend.exe' OR Name='java.exe' OR Name='javaw.exe'" -OperationTimeoutSec 5) {
    if (-not $process.ExecutablePath -or -not $process.CommandLine -or
        $process.ExecutablePath.StartsWith(($root + '\'), [StringComparison]::OrdinalIgnoreCase) -or
        $process.CommandLine.IndexOf(($root + '\Backend-'), [StringComparison]::OrdinalIgnoreCase) -ge 0) { throw '仍有相关进程或身份不明' }
  }
}

function Assert-NoConflict {
  $services = [Microsoft.Win32.Registry]::LocalMachine.OpenSubKey('SYSTEM\CurrentControlSet\Services', $false)
  if ($null -eq $services) { throw '无法核对服务名冲突' }
  try {
    if ('WangbinCollector-Redis' -in $services.GetSubKeyNames()) { throw '已有受管服务注册' }
  } finally { $services.Dispose() }
  if (9090 -in @([Net.NetworkInformation.IPGlobalProperties]::GetIPGlobalProperties().GetActiveTcpListeners() | ForEach-Object { $_.Port })) {
    throw '端口冲突'
  }
}

try {
  $mutex = [Threading.Mutex]::new($false, 'Global\WangbinCollector-Backend-Maintenance')
  try {
    if (-not $mutex.WaitOne(0)) { throw '存在并行维护' }
    try { Install-OfflineProgram } finally { $mutex.ReleaseMutex() }
  } finally { $mutex.Dispose() }
  exit 0
} catch {
  [Console]::Error.WriteLine('后端维护未确认。保留现场，核对授权、材料、服务及目录状态，不自动重试或还原数据。')
  exit $script:failure
}
