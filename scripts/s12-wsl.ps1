[CmdletBinding()]
param([Parameter(Mandatory)][ValidateSet('hold', 'status', 'release')][string]$Action)

$ErrorActionPreference = 'Stop'
$checkout = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
$common = & git -C $checkout rev-parse --git-common-dir
if ($LASTEXITCODE -ne 0) { throw 'Run from the FrameRead Git checkout' }
if (-not [IO.Path]::IsPathRooted($common)) { $common = Join-Path $checkout $common }
$state = Join-Path ([IO.Directory]::GetParent([IO.Path]::GetFullPath($common)).FullName) 'runtime/s12-wsl-holder.json'
$systemWsl = Join-Path $env:SystemRoot 'System32/wsl.exe'
$packageWsl = Join-Path $env:ProgramFiles 'WSL/wsl.exe'
$allowedWslPaths = @($systemWsl, $packageWsl)
$wsl = if (Test-Path -LiteralPath $packageWsl -PathType Leaf) { $packageWsl } else { $systemWsl }
$arguments = '-d FrameRead-S12 -u root -- /bin/sleep infinity'

function Get-OwnedHolder {
    if (-not (Test-Path -LiteralPath $state)) { return $null }
    $record = Get-Content -LiteralPath $state -Raw | ConvertFrom-Json
    $candidate = Get-Process -Id $record.pid -ErrorAction SilentlyContinue
    if (-not $candidate) { return $null }
    $expectedExecutable = if ($record.executable) { $record.executable } else { $systemWsl }
    if ($allowedWslPaths -inotcontains $expectedExecutable -or
        $candidate.StartTime.ToUniversalTime().Ticks.ToString() -ne $record.startedUtcTicks -or
        $candidate.Path -ine $expectedExecutable) {
        return $null
    }
    $native = Get-CimInstance Win32_Process -Filter "ProcessId=$($candidate.Id)"
    if (-not $native.CommandLine -or -not $native.CommandLine.Trim().EndsWith($arguments, [StringComparison]::Ordinal)) {
        return $null
    }
    return $candidate
}

function Stop-OwnedHolderTree([Diagnostics.Process]$ParentProcess) {
    # System32 入口可能转发到已安装的 WSL 客户端，二者均属于这条持有调用。
    $children = @(Get-CimInstance Win32_Process -Filter "ParentProcessId=$($ParentProcess.Id)")
    $ownedChildren = @()
    foreach ($native in $children) {
        # Windows 隐藏控制台由系统随客户端退出回收，不向 conhost 发送信号。
        if ($native.ExecutablePath -ieq (Join-Path $env:SystemRoot 'System32/conhost.exe')) { continue }
        if ($allowedWslPaths -inotcontains $native.ExecutablePath -or -not $native.CommandLine -or
            -not $native.CommandLine.Trim().EndsWith($arguments, [StringComparison]::Ordinal)) {
            throw 'An unrecognized holder child exists; retained the identity record and sent no signal'
        }
        $child = Get-Process -Id $native.ProcessId -ErrorAction SilentlyContinue
        if ($child) {
            if ($child.Path -ine $native.ExecutablePath -or
                $child.StartTime.ToUniversalTime().ToString('yyyyMMddHHmmssffffff') -ne
                    $native.CreationDate.ToUniversalTime().ToString('yyyyMMddHHmmssffffff')) {
                throw 'Holder child identity changed; retained the record and sent no signal'
            }
            $ownedChildren += $child
        }
    }
    foreach ($child in $ownedChildren) {
        Stop-Process -InputObject $child
        if (-not $child.WaitForExit(10000)) { throw 'The owned forwarding child did not exit; retained the record' }
    }
    $ParentProcess.Refresh()
    if (-not $ParentProcess.HasExited) { Stop-Process -InputObject $ParentProcess }
    if (-not $ParentProcess.WaitForExit(10000)) { throw 'The owned WSL holder did not exit; retained its identity record' }
}

$mutex = [Threading.Mutex]::new($false, 'Local\FrameRead-S12-holder')
$locked = $false
$temporaryState = $null
try {
    try { $locked = $mutex.WaitOne(30000) }
    catch [Threading.AbandonedMutexException] { $locked = $true }
    if (-not $locked) { throw 'Another S12 holder operation did not finish within 30 seconds' }
    $holder = Get-OwnedHolder
    switch ($Action) {
        'hold' {
            if (-not $holder) {
                $holder = Start-Process -FilePath $wsl -ArgumentList $arguments -WindowStyle Hidden -PassThru
                try {
                    Start-Sleep -Milliseconds 500
                    $holder.Refresh()
                    if ($holder.HasExited) { throw 'The dedicated WSL holder exited before becoming ready' }
                    New-Item -ItemType Directory -Path (Split-Path -Parent $state) -Force | Out-Null
                    $temporaryState = "$state.$([guid]::NewGuid().ToString('N')).tmp"
                    @{ pid = $holder.Id; startedUtcTicks = $holder.StartTime.ToUniversalTime().Ticks.ToString(); executable = $wsl } |
                        ConvertTo-Json | Set-Content -LiteralPath $temporaryState -Encoding utf8
                    if (Test-Path -LiteralPath $state) { [IO.File]::Replace($temporaryState, $state, [NullString]::Value) }
                    else { [IO.File]::Move($temporaryState, $state) }
                    if (-not (Get-OwnedHolder)) { throw 'The WSL holder identity could not be verified' }
                } catch {
                    # 创建失败时仅回收刚返回的自身 Process 句柄，避免留下未登记持有会话。
                    if (-not $holder.HasExited) { Stop-OwnedHolderTree $holder }
                    throw
                }
            }
            Write-Output "FrameRead-S12 session held by Windows PID $($holder.Id)"
        }
        'status' {
            if (-not $holder) { Write-Error 'No matching owned WSL holder is running'; exit 1 }
            Write-Output "FrameRead-S12 holder identity matches Windows PID $($holder.Id)"
        }
        'release' {
            if (-not $holder) { Write-Error 'Holder identity does not match; no process was stopped'; exit 1 }
            Stop-OwnedHolderTree $holder
            Remove-Item -LiteralPath $state
            Write-Output 'Released the owned WSL session; idle shutdown may now stop the dedicated distribution'
        }
    }
} finally {
    if ($temporaryState -and (Test-Path -LiteralPath $temporaryState)) { Remove-Item -LiteralPath $temporaryState }
    if ($locked) { $mutex.ReleaseMutex() }
    $mutex.Dispose()
}
