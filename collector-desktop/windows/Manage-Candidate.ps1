#requires -Version 5.1
[CmdletBinding()]
param(
  [Parameter(Mandatory)][ValidateSet('InstallClient','InstallLocal','Verify','Remove','RemoveWithRequest')][string]$Action,
  [Parameter(Mandatory)][ValidateSet('A','B')][string]$Location,
  [Parameter(Mandatory)][ValidatePattern('\A[a-f0-9]{64}\z')][string]$PayloadSha256
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$script:failure = 11

# 始终从系统的已知文件夹和固定相对路径派生目标。拒绝未知路径和重解析跳转。
function Assert-PlainPath([string]$Path) {
  $current = [IO.Path]::GetFullPath($Path)
  if ($current -cne $Path -or $Path -notmatch '^[a-zA-Z]:\\') { throw '路径不规范' }
  while ($current) {
    if ([IO.File]::GetAttributes($current) -band [IO.FileAttributes]::ReparsePoint) { throw '路径包含重解析点' }
    $current = [IO.Path]::GetDirectoryName($current)
  }
}

function Get-Digest([string]$Path) {
  $entry = Get-Item -LiteralPath $Path -Force
  if ($entry.PSIsContainer -or $entry.LinkType -or $entry.Length -gt 1GB) { throw '拒绝链接或超限文件' }
  $streams = @(Get-Item -LiteralPath $Path -Stream * -Force)
  if ($streams.Count -ne 1 -or $streams[0].Stream -cne ':$DATA') { throw '拒绝未知数据流' }
  $file = [IO.File]::OpenRead($Path)
  $sha = [Security.Cryptography.SHA256]::Create()
  try {
    if ($file.Length -eq 0) { throw '空构件' }
    return [BitConverter]::ToString($sha.ComputeHash($file)).Replace('-', '').ToLowerInvariant()
  } finally { $file.Dispose(); $sha.Dispose() }
}

function Assert-Private([string]$Path, [switch]$SystemOwned) {
  $acl = Get-Acl -LiteralPath $Path
  $allowed = @('S-1-5-18', 'S-1-5-32-544')
  $owner = $acl.GetOwner([Security.Principal.SecurityIdentifier]).Value
  if ($SystemOwned) {
    $allowed += 'S-1-5-80-956008885-3418522649-1831038044-1853292631-2271478464'
    if ($owner -notin $allowed) { throw '受控目录所有者不可信' }
  } else {
    if ($owner -ne $script:userSid) { throw '非当前用户所有' }
    $allowed += $script:userSid
  }
  if (-not $acl.AreAccessRulesCanonical -or -not $acl.Access.Count) { throw '权限不明确' }
  $writes = [Security.AccessControl.FileSystemRights]'Write, Delete, DeleteSubdirectoriesAndFiles, ChangePermissions, TakeOwnership'
  foreach ($ace in $acl.GetAccessRules($true, $true, [Security.Principal.SecurityIdentifier])) {
    if ($ace.IdentityReference.Value -eq 'S-1-3-0' -and ($ace.PropagationFlags -band [Security.AccessControl.PropagationFlags]::InheritOnly)) { continue }
    if ($ace.AccessControlType -eq 'Allow' -and ([int]$ace.FileSystemRights -band ([int]$writes -bor 0x50000000)) -and
        $ace.IdentityReference.Value -notin $allowed) { throw '存在其他可写主体' }
  }
}

function Write-Exclusive([string]$File, [string]$Content) {
  $stream = [IO.File]::Open($File, [IO.FileMode]::CreateNew)
  try {
    $bytes = [Text.Encoding]::UTF8.GetBytes($Content)
    $stream.Write($bytes, 0, $bytes.Length)
    $stream.Flush($true)
  } finally { $stream.Dispose() }
}

function Get-TextDigest([string]$Text) {
  $sha = [Security.Cryptography.SHA256]::Create()
  try {
    return [BitConverter]::ToString($sha.ComputeHash([Text.Encoding]::UTF8.GetBytes($Text))).Replace('-', '').ToLowerInvariant()
  } finally { $sha.Dispose() }
}

function Assert-NoManagedRedis {
  # 仅判断产品服务名冲突，不读取配置或凭据，不据此认定外部实例归属。
  $services = [Microsoft.Win32.Registry]::LocalMachine.OpenSubKey('SYSTEM\CurrentControlSet\Services', $false)
  if ($null -eq $services) { throw '无法排除本产品服务冲突' }
  try {
    if ('WangbinCollector-Redis' -in $services.GetSubKeyNames()) { throw '已有受管服务注册' }
  } finally { $services.Dispose() }
}

function Assert-LocalInputs {
  $script:failure = 12
  $homeDir = Join-Path ([Environment]::GetFolderPath('ProgramFiles')) 'WangbinCollector\Java17'
  $record = Join-Path $homeDir 'approval.json'
  Assert-PlainPath $record
  foreach ($path in @([Environment]::GetFolderPath('ProgramFiles'), (Split-Path $homeDir), $homeDir, $record)) {
    Assert-Private $path -SystemOwned
  }
  $inputPath = Join-Path $PSScriptRoot 'approval.txt'
  Assert-PlainPath $inputPath
  Assert-Private $inputPath
  if (([IO.FileInfo]$inputPath).Length -gt 130) { throw '批准摘要过长' }
  $pin = [IO.File]::ReadAllText($inputPath, [Text.Encoding]::Unicode).ToLowerInvariant()
  if ($pin -notmatch '\A[a-f0-9]{64}\z' -or ([IO.FileInfo]$record).Length -gt 16384 -or
      (Get-Digest $record) -ne $pin) { throw '批准单不一致' }
  $text = [Text.UTF8Encoding]::new($false, $true).GetString([IO.File]::ReadAllBytes($record)).TrimStart([char]0xfeff)
  # 只允许固定的扁平标量；拒绝重复、转义键和额外字段，避免两个解释器产生不同批准语义。
  $field = '"([A-Za-z0-9]+)"\s*:\s*(?:"[A-Za-z0-9._-]+"|[0-9]+)'
  if ($text -cnotmatch ('\A\s*\{\s*' + $field + '(?:\s*,\s*' + $field + ')*\s*\}\s*\z')) { throw '批准单格式无效' }
  $allowed = @('format','payloadSha256','sourceId','approvalId','releaseSha256','javaSha256','jvmSha256',
               'modulesSha256','licenseSha256','redisAddress','redisPort','redisProbe')
  $keys = [Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
  foreach ($match in [regex]::Matches($text, $field)) {
    $key = $match.Groups[1].Value
    if ($key -cnotin $allowed -or -not $keys.Add($key)) { throw '批准单字段无效' }
  }
  $approval = $text | ConvertFrom-Json
  if ((Get-Digest $record) -ne $pin -or ($approval.format -isnot [int] -and $approval.format -isnot [long]) -or
      $approval.format -ne 1 -or $approval.payloadSha256 -isnot [string] -or
      $approval.payloadSha256 -cne $PayloadSha256 -or $approval.sourceId -isnot [string] -or $approval.approvalId -isnot [string] -or
      $approval.sourceId -notmatch '\A[A-Za-z0-9._-]{1,100}\z' -or $approval.approvalId -notmatch '\A[A-Za-z0-9._-]{1,100}\z') {
    throw '缺少受控来源或不是本候选的批准单'
  }
  $pins = @{
    'release' = $approval.releaseSha256; 'bin\java.exe' = $approval.javaSha256
    'bin\server\jvm.dll' = $approval.jvmSha256; 'lib\modules' = $approval.modulesSha256
    'LICENSE.txt' = $approval.licenseSha256
  }
  foreach ($name in $pins.Keys) {
    $file = Join-Path $homeDir $name
    Assert-PlainPath $file
    Assert-Private (Split-Path $file) -SystemOwned
    Assert-Private $file -SystemOwned
    if ($pins[$name] -isnot [string] -or $pins[$name] -cnotmatch '\A[a-f0-9]{64}\z' -or
        (Get-Digest $file) -cne $pins[$name]) { throw '运行库或许可摘要不符' }
  }
  $release = [IO.File]::ReadAllText((Join-Path $homeDir 'release'), [Text.Encoding]::UTF8)
  if ($release -notmatch '(?m)^JAVA_VERSION="17(?:\.[0-9]+)*"\r?$' -or
      $release -notmatch '(?m)^OS_ARCH="(?:amd64|x86_64)"\r?$' -or
      $release -notmatch '(?m)^OS_NAME="Windows"\r?$') { throw '需要 Windows x64 Java 17' }
  foreach ($name in @('bin\java.exe', 'bin\server\jvm.dll')) {
    $reader = [IO.BinaryReader]::new([IO.File]::OpenRead((Join-Path $homeDir $name)))
    try {
      if ($reader.ReadUInt16() -ne 0x5a4d) { throw '不是可执行文件' }
      $reader.BaseStream.Position = 60
      $reader.BaseStream.Position = $reader.ReadUInt32()
      if ($reader.ReadUInt32() -ne 0x4550 -or $reader.ReadUInt16() -ne 0x8664) { throw '架构不符' }
    } finally { $reader.Dispose() }
  }
  $script:failure = 13
  $listeners = [Net.NetworkInformation.IPGlobalProperties]::GetIPGlobalProperties().GetActiveTcpListeners()
  if (9090 -in @($listeners | ForEach-Object { $_.Port })) { throw '本地后端端口冲突' }
  # 旧批准单仅连接；只有独立授权的明文 Redis 协议探测能发送固定 PING，绝不发凭据。
  $probe = 'TCP_ONLY'
  if ($approval.PSObject.Properties['redisProbe']) { $probe = $approval.redisProbe }
  if ($probe -isnot [string] -or $probe -cnotin @('TCP_ONLY','PING')) { throw '外部探测授权无效' }
  $ip = [Net.IPAddress]::Parse([string]$approval.redisAddress)
  $port = $approval.redisPort
  if ($approval.redisAddress -isnot [string] -or $ip.AddressFamily -ne 'InterNetwork' -or
      $ip.ToString() -cne $approval.redisAddress -or $ip.GetAddressBytes()[0] -eq 0 -or $ip.GetAddressBytes()[0] -ge 224 -or
      ($port -isnot [long] -and $port -isnot [int]) -or $port -lt 1 -or $port -gt 65535) { throw '外部端点无效' }
  Assert-NoManagedRedis
  if ((Get-Digest $record) -cne $pin) { throw '批准单变化' }
  $client = [Net.Sockets.TcpClient]::new()
  $clock = [Diagnostics.Stopwatch]::StartNew()
  try {
    $attempt = $client.ConnectAsync($ip, [int]$port)
    if (-not $attempt.Wait(3000) -or -not $client.Connected -or $clock.ElapsedMilliseconds -ge 3000) { throw '外部端点不可达' }
    if ($probe -ceq 'PING') {
      $stream = $client.GetStream()
      $request = [Text.Encoding]::ASCII.GetBytes("*1`r`n`$4`r`nPING`r`n")
      $stream.WriteTimeout = [Math]::Max(1, 3000 - [int]$clock.ElapsedMilliseconds)
      $stream.Write($request, 0, $request.Length)
      foreach ($byte in [Text.Encoding]::ASCII.GetBytes("+PONG`r`n")) {
        $stream.ReadTimeout = [Math]::Max(1, 3000 - [int]$clock.ElapsedMilliseconds)
        if ($stream.ReadByte() -ne $byte -or $clock.ElapsedMilliseconds -ge 3000) { throw '未确认 PONG' }
      }
    }
  } finally { $client.Dispose() }
  return "$pin|$probe"
}

# 对每个目录逐层枚举且先校验再下降；任何额外文件、未知目录或缺项都拒绝。
function Assert-Inventory([string]$Folder, [string]$Prefix, [switch]$Installed) {
  Assert-PlainPath $Folder
  if ($Installed) { Assert-Private $Folder }
  foreach ($entry in [IO.Directory]::EnumerateFileSystemEntries($Folder)) {
    $key = $Prefix + [IO.Path]::GetFileName($entry)
    $attributes = [IO.File]::GetAttributes($entry)
    if ($attributes -band [IO.FileAttributes]::ReparsePoint) { throw '目录项是重解析点' }
    if ($attributes -band [IO.FileAttributes]::Directory) {
      if (-not $script:directories.Contains($key)) { throw '未知目录' }
      Assert-Inventory $entry ($key + '/') -Installed:$Installed
    } else {
      if (-not $script:expected.ContainsKey($key) -or -not $script:seen.Add($key)) { throw '未知或重复条目' }
      if ($Installed) { Assert-Private $entry }
      if ((Get-Digest $entry) -cne $script:expected[$key]) { throw '内容不一致' }
    }
  }
}

function Confirm-Tree([string]$Folder, [switch]$Installed) {
  $script:seen = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
  Assert-Inventory $Folder '' -Installed:$Installed
  if ($script:seen.Count -ne $script:expected.Count) { throw '文件不完整' }
}

function Invoke-Candidate {
  $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
  $script:userSid = $identity.User.Value
  if ($Action -cnotin @('InstallClient','InstallLocal','Verify','Remove','RemoveWithRequest') -or $Location -cnotin @('A','B') -or
      $PayloadSha256 -cnotmatch '\A[a-f0-9]{64}\z' -or -not [Environment]::Is64BitProcess -or
      [Runtime.InteropServices.RuntimeInformation]::OSArchitecture.ToString() -cne 'X64' -or
      [Security.Principal.WindowsPrincipal]::new($identity).IsInRole(
      [Security.Principal.WindowsBuiltInRole]::Administrator)) { throw '仅允许普通用户的 64 位进程' }
  $manifest = Join-Path $PSScriptRoot 'payload.json'
  Assert-PlainPath $manifest
  Assert-Private (Split-Path -Parent $PSScriptRoot)
  Assert-Private $PSScriptRoot
  Assert-Private $manifest
  Assert-PlainPath $PSCommandPath
  Assert-Private $PSCommandPath
  if (([IO.FileInfo]$manifest).Length -gt 4194304 -or (Get-Digest $manifest) -cne $PayloadSha256) { throw '随包清单摘要不符' }
  $payload = [IO.File]::ReadAllText($manifest, [Text.Encoding]::UTF8) | ConvertFrom-Json
  if ((Get-Digest $manifest) -cne $PayloadSha256 -or $payload.format -ne 1 -or $payload.product -cne 'com.wangbin.collector.desktop' -or
      $payload.platform -cne 'win32-x64' -or $payload.status -cne 'CANDIDATE' -or
      $null -ne $payload.signature -or $payload.run.repository -ine 'DABIN-HUB/data-collection-service' -or
      $payload.run.ci -cnotmatch '\A[1-9]\d*:[1-9]\d*\z' -or $payload.run.id -cnotmatch '\A[1-9]\d*\z' -or
      $payload.run.attempt -cnotmatch '\A[1-9]\d*\z' -or $payload.variant -cnotin @('desktop-only','with-backend') -or
      $payload.origin.modified -isnot [bool] -or $payload.origin.modified -or
      $payload.origin.revision -cnotmatch '\A[a-f0-9]{40}\z' -or
      (Get-Digest $PSCommandPath) -cne $payload.buildInputs.'collector-desktop/windows/Manage-Candidate.ps1') { throw '清单契约不符' }
  $serviceInput = $payload.buildInputs.PSObject.Properties['collector-desktop/windows/Backend-Service.ps1']
  if ($payload.serviceActivation -ceq 'APPROVAL_REQUIRED') {
    if ($payload.variant -cne 'with-backend' -or $payload.servicePolicySha256 -isnot [string] -or
        $payload.servicePolicySha256 -cnotmatch '\A[a-f0-9]{64}\z' -or -not $serviceInput -or
        $serviceInput.Value -cnotmatch '\A[a-f0-9]{64}\z') { throw '服务策略绑定不完整' }
  } elseif ($payload.serviceActivation -cne 'BLOCKED' -or $null -ne $payload.servicePolicySha256 -or $serviceInput) {
    throw '未知服务状态或多余服务材料'
  }
  if ($payload.variant -ceq 'with-backend') {
    if ($payload.server.path -cne 'server/collector.jar' -or $payload.server.sha256 -cnotmatch '\A[a-f0-9]{64}\z' -or
        $payload.buildInputs.'collector-desktop/windows/Install-Backend.ps1' -cnotmatch '\A[a-f0-9]{64}\z') { throw '后端清单不符' }
  } elseif ($null -ne $payload.server -or $Action -cin @('InstallLocal','RemoveWithRequest')) { throw '纯客户端不得申请后端维护' }
  $script:failure = 14
  $base = [Environment]::GetFolderPath('LocalApplicationData')
  Assert-PlainPath $base
  Assert-Private $base
  $drive = [IO.DriveInfo]::new([IO.Path]::GetPathRoot($base))
  if ($drive.DriveType -ne 'Fixed' -or $drive.DriveFormat -ne 'NTFS') { throw '需要本机固定 NTFS 卷' }
  $install = $Action -in @('InstallClient', 'InstallLocal')
  $versionDir = Join-Path $base ('Programs\WangbinCollector-Candidates\' + $PayloadSha256.Substring(0,20))
  $slot = Join-Path $versionDir $Location
  $removing = $slot + '.removing'
  $mode = $Action
  if (-not $install) {
    Assert-PlainPath $slot
    Assert-Private (Join-Path $base 'Programs')
    Assert-Private (Join-Path $base 'Programs\WangbinCollector-Candidates')
    Assert-Private $versionDir
    Assert-Private $slot
    $receipt = Join-Path $slot 'ownership.txt'
    Assert-PlainPath $receipt
    if (([IO.FileInfo]$receipt).Length -gt 512) { throw '无效归属记录' }
    Assert-Private $receipt
    $stored = [IO.File]::ReadAllText($receipt).Split('|')
    $mode = $stored[0]
    if ($mode -cnotin @('InstallClient','InstallLocal') -or ($mode -ceq 'InstallLocal' -and $payload.variant -cne 'with-backend') -or
        ($mode -ceq 'InstallClient' -and $stored.Length -ne 4) -or $stored[1] -cne $PayloadSha256 -or
        $stored[2] -cne $Location -or $stored[3] -cne $script:userSid) { throw '归属记录与当前用户、候选或槽位不符' }
  }
  $script:expected = [Collections.Generic.Dictionary[string,string]]::new([StringComparer]::Ordinal)
  $uniqueNames = [Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
  $script:directories = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
  $members = @($payload.files)
  if ($members.Count -gt 8192 -or 'server/collector.jar' -in $members.path) { throw '客户端清单不合法' }
  foreach ($key in @('client/数据采集工作台.exe','client/resources/app.asar','client/LICENSE.electron.txt',
      'client/LICENSES.chromium.html','LICENSE','THIRD-PARTY-NOTICES.md')) {
    if ($key -cnotin $members.path) { throw '缺少必要构件或声明' }
  }
  if ($mode -eq 'InstallLocal') { $members += $payload.server }
  foreach ($item in $members) {
    $name = [string]$item.path
    if ($name -cnotmatch '\A(?:client/.+|LICENSE|THIRD-PARTY-NOTICES\.md|server/collector\.jar)\z' -or
        $name -match '[\\:*?"<>|\x00-\x1f]|(?:^|/)\.|//|[. ](?:/|$)' -or
        -not $uniqueNames.Add($name) -or $item.sha256 -cnotmatch '\A[a-f0-9]{64}\z') { throw '非法成员' }
    $script:expected.Add($name, $item.sha256)
    while ($name.Contains('/')) {
      $name = $name.Substring(0, $name.LastIndexOf('/'))
      [void]$script:directories.Add($name)
    }
  }
  $source = Join-Path $PSScriptRoot 'source'
  $owner = "$mode|$PayloadSha256|$Location|$script:userSid"
  if ($install) {
    Confirm-Tree $source -Installed
    if ($drive.Name -ne [IO.Path]::GetPathRoot($source) -or $drive.AvailableFreeSpace -lt 64MB) { throw '临时目录卷或空间不符' }
    $parent = $base
    foreach ($part in @('Programs', 'WangbinCollector-Candidates', $PayloadSha256.Substring(0,20))) {
      $parent = Join-Path $parent $part
      [void][IO.Directory]::CreateDirectory($parent)
      Assert-PlainPath $parent
      Assert-Private $parent
    }
    if ([IO.Directory]::GetFileSystemEntries($versionDir, ($Location + '*')).Length) { throw '已存在同名槽位或中断现场' }
    if ($mode -eq 'InstallLocal') {
      if ($script:userSid -cnotmatch '\AS-1-5-21-(?:\d+-){3}\d+\z') { throw '本地申请须为可复核的用户 SID' }
      $claim = Assert-LocalInputs
    }
    $script:failure = 14
    # 同卷、无覆盖原子移动；已有槽位、锁定或跨卷一律停止，不复制到未知目录。
    [IO.File]::Copy($manifest, (Join-Path $source 'payload.json'), $false)
  }
  if ($mode -eq 'InstallLocal') {
    if (-not $install) {
      if ($stored.Length -ne 6 -or $stored[4] -cnotmatch '\A[a-f0-9]{64}\z' -or
          $stored[5] -cnotin @('TCP_ONLY','PING')) { throw '后端申请归属不明' }
      $claim = $stored[4] + '|' + $stored[5]
    }
    $owner += '|' + $claim
    $request = "$owner|$($payload.server.sha256)"
    if ($install) { Write-Exclusive (Join-Path $source 'server\backend-request.txt') $request }
    $script:expected.Add('server/backend-request.txt', (Get-TextDigest $request))
  }
  if ($install) { Write-Exclusive (Join-Path $source 'ownership.txt') $owner }
  $script:expected.Add('payload.json', $PayloadSha256)
  $script:expected.Add('ownership.txt', (Get-TextDigest $owner))
  if ($install) {
    Confirm-Tree $source -Installed
    Assert-PlainPath $versionDir
    Assert-Private $base
    Assert-Private (Join-Path $base 'Programs')
    Assert-Private (Join-Path $base 'Programs\WangbinCollector-Candidates')
    Assert-Private $versionDir
    if ([IO.Directory]::GetFileSystemEntries($versionDir, ($Location + '*')).Length) { throw '槽位发生变化' }
    [IO.Directory]::Move($source, $slot)
  }
  Assert-PlainPath $slot
  Assert-Private (Join-Path $base 'Programs')
  Assert-Private (Join-Path $base 'Programs\WangbinCollector-Candidates')
  Assert-Private $versionDir
  Confirm-Tree $slot -Installed
  if ($Action -cnotin @('Remove','RemoveWithRequest')) { return }
  if ($Action -ceq 'RemoveWithRequest' -and $mode -cne 'InstallLocal') { throw '没有可撤销的本地申请' }
  $script:failure = 15
  # 只移除完整匹配的成员。不递归删除，不强停进程，异常保留现场和用户数据。
  $paths = @($script:expected.Keys | Where-Object { $_ -notin @('ownership.txt','payload.json') }) + @('payload.json','ownership.txt')
  foreach ($name in $paths) {
    $path = Join-Path $slot ($name.Replace('/','\'))
    Assert-PlainPath $path
    Assert-Private $path
    if ([IO.File]::GetAttributes($path) -band [IO.FileAttributes]::ReadOnly) { throw '程序文件只读' }
    $handle = [IO.File]::Open($path, [IO.FileMode]::Open, [IO.FileAccess]::Read, [IO.FileShare]::None)
    $handle.Dispose()
  }
  # 完整预检后先摘下已核验槽位，避免中断时原入口仍指向残缺客户端。绝不覆盖或续删旧现场。
  Assert-PlainPath $versionDir
  Assert-Private $versionDir
  Confirm-Tree $slot -Installed
  if ($Action -ceq 'RemoveWithRequest') {
    # 先交接完整申请，再摘除槽位。申请只表明用户意图，绝不由普通用户直接触发管理员操作。
    $handoff = Join-Path $versionDir ("remove-$Location.txt")
    $intent = "REMOVE_OFFLINE|$request"
    Write-Exclusive $handoff $intent
    Assert-PlainPath $handoff
    Assert-Private $handoff
    if ((Get-Digest $handoff) -cne (Get-TextDigest $intent)) { throw '交接写入不完整' }
  }
  [IO.Directory]::Move($slot, $removing)
  $slot = $removing
  Confirm-Tree $slot -Installed
  foreach ($name in $paths) {
    $path = Join-Path $slot ($name.Replace('/','\'))
    Assert-PlainPath $path
    Assert-Private $path
    if ((Get-Digest $path) -cne $script:expected[$name]) { throw '卸载期间文件变化' }
    [IO.File]::Delete($path)
  }
  foreach ($dir in ($script:directories | Sort-Object Length -Descending)) {
    $path = Join-Path $slot ($dir.Replace('/','\'))
    Assert-PlainPath $path
    Assert-Private $path
    [IO.Directory]::Delete($path, $false)
  }
  Assert-PlainPath $slot
  Assert-Private $slot
  [IO.Directory]::Delete($slot, $false)
}

try {
  Invoke-Candidate
  [Console]::Out.Write("OK|$Action|$Location|$PayloadSha256")
  exit 0
} catch { exit $script:failure }
