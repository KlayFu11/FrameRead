param([string]$Image = 'frameread-source:2026.10.26', [ValidateSet('probe','inspect','download')][string]$Mode = 'probe', [string]$Url = '', [int]$Seconds = 60, [string[]]$DnsServers = @('1.1.1.1','1.0.0.1'))
$ErrorActionPreference = 'Stop'
$taskDirectory = Join-Path ([IO.Path]::GetTempPath()) ('frameread-source-proof-' + [Guid]::NewGuid())
[IO.Directory]::CreateDirectory($taskDirectory) | Out-Null
$containerName = 'frameread-source-proof-' + [Guid]::NewGuid()
$request = @{mode=$Mode; url=$Url; deadline=[DateTimeOffset]::UtcNow.AddSeconds($Seconds).ToUnixTimeMilliseconds(); finalMaxBytes=2147483648; taskMaxBytes=6442450944; metadataMaxBytes=1048576; logMaxBytes=1048576; httpSeconds=30; attempts=3; deniedNetworks=@(); dnsServers=$DnsServers}
[IO.File]::WriteAllText((Join-Path $taskDirectory 'source-request.json'), ($request | ConvertTo-Json -Compress), [Text.UTF8Encoding]::new($false))
try {
    docker create --name $containerName --read-only --cap-drop ALL --cap-add NET_ADMIN --cap-add SYS_ADMIN --cap-add SETUID --cap-add SETGID --cap-add CHOWN --cap-add DAC_OVERRIDE --cap-add KILL --cap-add SYS_PTRACE --security-opt seccomp=unconfined --pids-limit 64 --memory 6g --cpus 2 --tmpfs /run:rw,nosuid,nodev,size=16m --tmpfs /tmp:rw,nosuid,nodev,size=16m --tmpfs /etc/netns:rw,nosuid,nodev,size=1m --tmpfs /work:rw,nosuid,nodev,size=4278190080 --mount "type=bind,source=$taskDirectory,target=/task" $Image | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Source runtime could not be created' }
    docker start --attach $containerName | Out-Null
    $stopped = docker inspect --format '{{.State.Running}}' $containerName
    if ($LASTEXITCODE -ne 0 -or $stopped -ne 'false') { throw 'Source runtime did not settle' }
    $result = Get-Content -LiteralPath (Join-Path $taskDirectory 'source-result.json') -Raw | ConvertFrom-Json
    $result | ConvertTo-Json -Depth 8
    if (-not $result.ok -or $result.boundary -ne 'netns-nftables-v1') { throw "Source runtime $Mode failed; evidence: $taskDirectory" }
    if ($Mode -eq 'download' -and (Get-Item -LiteralPath (Join-Path $taskDirectory $result.file)).Length -le 0) { throw 'Source file is empty' }
    Write-Output "Source runtime $Mode passed; evidence: $taskDirectory"
} finally {
    docker rm --force $containerName | Out-Null
}
