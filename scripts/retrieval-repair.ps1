#requires -Version 7.0
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidateRange(1, [long]::MaxValue)]
    [long]$MediaId,
    [string]$EnvFile = (Join-Path $PSScriptRoot '../.env'),
    [string]$Jar = (Join-Path $PSScriptRoot '../server/target/server-0.0.1-SNAPSHOT.jar'),
    [string]$JavaHome = $env:JAVA_HOME
)

$ErrorActionPreference = 'Stop'
& (Join-Path $PSScriptRoot 'import-env.ps1') -EnvFile $EnvFile
if (-not (Test-Path -LiteralPath $Jar -PathType Leaf)) {
    throw 'Packaged backend jar missing. Build the existing Maven package first.'
}
$taskJava = if ($JavaHome) { Join-Path $JavaHome 'bin/java.exe' } else { 'java' }
$taskArguments = @('-Dloader.main=com.example.server.service.RetrievalRepairCommand', '-cp', $Jar,
    'org.springframework.boot.loader.launch.PropertiesLauncher', "$MediaId")
& $taskJava @taskArguments
if ($LASTEXITCODE -ne 0) { throw 'Retrieval repair failed; inspect the persistent phase and diagnostic.' }
