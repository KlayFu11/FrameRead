[CmdletBinding()]
param(
    [string]$JavaHome,
    [string]$NodeDirectory,
    [string]$FfmpegDirectory,
    [string]$OcrCommand,
    [switch]$StartBackend
)

$ErrorActionPreference = 'Stop'
$repoRoot = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
Push-Location $repoRoot
try {
    & (Join-Path $PSScriptRoot 'import-env.ps1')
    if (-not $JavaHome) { $JavaHome = $env:JAVA_HOME }
    if (-not $FfmpegDirectory) { $FfmpegDirectory = $env:FFMPEG_DIR }
    if (-not $OcrCommand) { $OcrCommand = $env:OCR_COMMAND }
    $toolDirectories = @()
    if ($JavaHome) {
        $env:JAVA_HOME = $JavaHome
        $toolDirectories += Join-Path $JavaHome 'bin'
    }
    if ($NodeDirectory) { $toolDirectories += $NodeDirectory }
    if ($FfmpegDirectory) {
        $env:FFMPEG_DIR = $FfmpegDirectory
        $toolDirectories += $FfmpegDirectory
    }
    if ($OcrCommand -and [IO.Path]::IsPathRooted($OcrCommand)) {
        $toolDirectories += Split-Path -Parent $OcrCommand
    }
    if ($OcrCommand) { $env:OCR_COMMAND = $OcrCommand }
    foreach ($directory in $toolDirectories) {
        if (-not (Test-Path -LiteralPath $directory -PathType Container)) {
            throw "Tool directory not found: $directory"
        }
        $env:PATH = $directory + [IO.Path]::PathSeparator + $env:PATH
    }
    foreach ($command in @('docker', 'java', 'node', 'ffmpeg', 'ffprobe')) {
        if (-not (Get-Command $command -ErrorAction SilentlyContinue)) {
            throw "Missing required command: $command"
        }
    }
    if (-not (Get-Command $env:OCR_COMMAND -ErrorAction SilentlyContinue)) {
        throw 'Missing OCR command; configure OCR_COMMAND or -OcrCommand'
    }
    foreach ($name in @('DB_PASSWORD', 'MYSQL_ROOT_PASSWORD', 'REDIS_PASSWORD', 'MINIO_SECRET_KEY', 'QDRANT_API_KEY')) {
        $value = [Environment]::GetEnvironmentVariable($name, 'Process')
        if ([string]::IsNullOrWhiteSpace($value) -or $value.StartsWith('change-')) {
            throw "Set a non-example value for $name in .env"
        }
    }
    $llmKey = [Environment]::GetEnvironmentVariable('LLM_API_KEY', 'Process')
    if ($null -eq $llmKey) { $llmKey = $env:SILICONFLOW_API_KEY }
    if ([string]::IsNullOrWhiteSpace($llmKey)) { throw 'Configure LLM_API_KEY or SILICONFLOW_API_KEY in .env' }
    if (-not (Test-Path -LiteralPath 'mysql/data/mysql') -and $env:DB_USERNAME -ne $env:MYSQL_APP_USER) {
        throw 'DB_USERNAME and MYSQL_APP_USER must match for a fresh database'
    }
    $javaVersion = (& java -version 2>&1 | Out-String)
    if ($LASTEXITCODE -ne 0 -or $javaVersion -notmatch 'version "(\d+)') { throw 'Cannot determine the JDK version' }
    if ([int]$Matches[1] -lt 21) { throw 'JDK 21 or newer is required' }
    $nodeVersion = & node --version
    if ($LASTEXITCODE -ne 0 -or $nodeVersion -notmatch '^v(\d+)') { throw 'Cannot determine the Node.js version' }
    if ([int]$Matches[1] -lt 22) { throw 'Node.js 22 or newer is required' }

    function Invoke-Compose([string[]]$CommandArguments) {
        & docker compose --env-file .env @CommandArguments
        if ($LASTEXITCODE -ne 0) { throw "Docker Compose failed: $($CommandArguments[0])" }
    }

    function Wait-Health([string]$Name, [string]$Uri, [hashtable]$Headers = @{}) {
        $deadline = [DateTime]::UtcNow.AddSeconds(120)
        do {
            try {
                $response = Invoke-WebRequest -UseBasicParsing -Uri $Uri -Headers $Headers -TimeoutSec 5
                if ($response.StatusCode -eq 200) {
                    Write-Host "$Name is ready"
                    return
                }
            } catch {
                # 启动窗口内仅重试健康探针；期限届满后明确失败。
            }
            Start-Sleep -Seconds 2
        } while ([DateTime]::UtcNow -lt $deadline)
        throw "$Name did not become ready within the startup deadline"
    }

    & docker info --format '{{.ServerVersion}}'
    if ($LASTEXITCODE -ne 0) { throw 'Docker Engine is unavailable' }
    Invoke-Compose -CommandArguments @('config', '--quiet')
    # RocketMQ 命名卷首次创建时需提供镜像使用的 uid 3000 写入权限。
    Invoke-Compose -CommandArguments @('run', '--rm', '--no-deps', '--user', 'root', '--entrypoint', 'sh', 'rmqbroker', '-c',
        'mkdir -p /home/rocketmq/store /home/rocketmq/logs && chown -R 3000:3000 /home/rocketmq/store /home/rocketmq/logs')
    Invoke-Compose -CommandArguments @('up', '--wait', '--wait-timeout', '120')
    Wait-Health -Name 'Qdrant' -Uri ($env:QDRANT_URL.TrimEnd('/') + '/healthz') -Headers @{'api-key' = $env:QDRANT_API_KEY}
    Wait-Health -Name 'MinIO' -Uri ($env:MINIO_ENDPOINT.TrimEnd('/') + '/minio/health/live')

    $brokerReady = $false
    for ($attempt = 0; $attempt -lt 30; $attempt++) {
        $routing = & docker compose --env-file .env exec -T rmqbroker sh -c '$ROCKETMQ_HOME/bin/mqadmin clusterList -n rmqnamesrv:9876' 2>$null
        if ($LASTEXITCODE -eq 0 -and ($routing -join "`n").Contains('broker-a')) {
            $brokerReady = $true
            break
        }
        Start-Sleep -Seconds 2
    }
    if (-not $brokerReady) { throw 'RocketMQ broker registration did not complete' }
    $analysisTopic = if ($env:ROCKETMQ_ANALYSIS_TOPIC) { $env:ROCKETMQ_ANALYSIS_TOPIC } else { 'video-analysis-topic' }
    $failureTopic = if ($env:ROCKETMQ_ANALYSIS_DEAD_TOPIC) { $env:ROCKETMQ_ANALYSIS_DEAD_TOPIC } else { 'video-analysis-dead-topic' }
    foreach ($topic in @($analysisTopic, $failureTopic)) {
        Invoke-Compose -CommandArguments @('exec', '-T', 'rmqbroker', 'sh', '-c',
            '$ROCKETMQ_HOME/bin/mqadmin updateTopic -n rmqnamesrv:9876 -c DefaultCluster -t "$1"', 'sh', $topic)
    }
    Invoke-Compose -CommandArguments @('ps')
    Write-Host 'Infrastructure is ready.'
    if ($StartBackend) {
        Push-Location (Join-Path $repoRoot 'server')
        try {
            & './mvnw.cmd' spring-boot:run
            if ($LASTEXITCODE -ne 0) { throw 'Backend process failed' }
        } finally { Pop-Location }
    } else {
        Write-Host 'Use -StartBackend to start the backend after infrastructure checks.'
    }
} finally { Pop-Location }
