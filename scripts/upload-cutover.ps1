[CmdletBinding()]
param(
    [switch]$Apply,
    [switch]$OldWritersDrained,
    [string]$EnvFile = (Join-Path $PSScriptRoot '../.env'),
    [string]$Jar = (Join-Path $PSScriptRoot '../server/target/server-0.0.1-SNAPSHOT.jar'),
    [string]$JavaHome = $env:JAVA_HOME
)

$ErrorActionPreference = 'Stop'
if ($Apply -and -not $OldWritersDrained) { throw 'Stop legacy upload admission, drain all old writers and mergers, then pass -OldWritersDrained.' }
& (Join-Path $PSScriptRoot 'import-env.ps1') -EnvFile $EnvFile
if (-not (Test-Path -LiteralPath $Jar -PathType Leaf)) { throw 'Packaged backend jar missing. Run the existing Maven package command first.' }
$java = if ($JavaHome) { Join-Path $JavaHome 'bin/java.exe' } else { 'java' }
[string[]]$arguments = if ($Apply) { @('--apply', '--old-writers-drained') } else { @('--inventory') }
& $java '-Dloader.main=com.example.server.service.LegacyUploadCutoverCommand' '-cp' $Jar 'org.springframework.boot.loader.launch.PropertiesLauncher' @arguments
if ($LASTEXITCODE -ne 0) { throw 'Legacy upload cutover rejected entries or failed. Preserve Redis and objects; inspect the local inventory.' }
