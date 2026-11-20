[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
$repoRoot = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
$version = 'RELEASE.2025-09-07T16-13-09Z'
$image = "frameread/minio:$version"
$cacheDirectory = Join-Path $repoRoot 'runtime/s0-tools/minio'
$binary = Join-Path $cacheDirectory 'minio'
$expectedHash = '7c5bd8512c6e966455b1d198209358b2d191c77a83ab377c4073281065fb855f'
New-Item -ItemType Directory -Path $cacheDirectory -Force | Out-Null

# 使用官方同版本发布资产；摘要来自该 GitHub release 的公开资产元数据。
if (-not (Test-Path -LiteralPath $binary) -or (Get-FileHash -LiteralPath $binary -Algorithm SHA256).Hash -ine $expectedHash) {
    $download = Join-Path $cacheDirectory 'minio.download'
    $uri = "https://github.com/minio/minio/releases/download/$version/minio.linux-amd64.$version"
    # 续用已下载的公开资产，避免慢连接中断后重下整个二进制。
    & curl.exe --location --fail --silent --show-error --connect-timeout 10 --max-time 300 --speed-time 30 --speed-limit 1024 --continue-at - --output $download $uri
    if ($LASTEXITCODE -ne 0) { throw 'The official MinIO asset download did not complete; its partial file can be resumed' }
    if ((Get-FileHash -LiteralPath $download -Algorithm SHA256).Hash -ine $expectedHash) {
        throw 'The official MinIO binary checksum did not match the pinned release asset'
    }
    Move-Item -LiteralPath $download -Destination $binary -Force
}
Write-Host 'Official MinIO release binary SHA-256 verified.'

& docker build --tag $image --file (Join-Path $repoRoot 'docker/minio/Dockerfile') $cacheDirectory
if ($LASTEXITCODE -ne 0) { throw 'Local MinIO container build failed' }
& docker run --rm $image --version
if ($LASTEXITCODE -ne 0) { throw 'Local MinIO version verification failed' }
Write-Host "Use MINIO_IMAGE=$image in the local .env file."
