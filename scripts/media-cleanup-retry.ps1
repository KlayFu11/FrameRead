[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidateRange(1, [long]::MaxValue)]
    [long]$MediaId,
    [string]$EnvFile = (Join-Path $PSScriptRoot '../.env'),
    [string]$Jar = (Join-Path $PSScriptRoot '../server/target/server-0.0.1-SNAPSHOT.jar'),
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$SettledCandidateToken,
    [switch]$ConfirmNoLateWrite
)

$ErrorActionPreference = 'Stop'
& (Join-Path $PSScriptRoot 'import-env.ps1') -EnvFile $EnvFile
if (-not (Test-Path -LiteralPath $Jar -PathType Leaf)) {
    throw 'Packaged backend jar missing. Run the existing Maven package command first.'
}
$java = if ($JavaHome) { Join-Path $JavaHome 'bin/java.exe' } else { 'java' }
$commandArguments = @('-Dloader.main=com.example.server.service.MediaCleanupCommand', '-cp', $Jar, 'org.springframework.boot.loader.launch.PropertiesLauncher', "$MediaId")
if ($SettledCandidateToken) {
    if (-not $ConfirmNoLateWrite) { throw 'Candidate settlement requires evidence that the remote writer cannot produce a late write; pass -ConfirmNoLateWrite only after verifying that evidence.' }
    $commandArguments += @('--confirm-no-late-write', $SettledCandidateToken)
} elseif ($ConfirmNoLateWrite) { throw '-ConfirmNoLateWrite requires -SettledCandidateToken.' }
& $java @commandArguments
if ($LASTEXITCODE -ne 0) { throw 'Cleanup retry failed; inspect the local command diagnostic.' }
