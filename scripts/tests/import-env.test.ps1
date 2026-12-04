$ErrorActionPreference = 'Stop'
$repoRoot = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../..'))
$loader = Join-Path $repoRoot 'scripts/import-env.ps1'
$fixtureRoot = Join-Path $repoRoot 'tmp/s0-preflight'
$fixtureDirectory = Join-Path $fixtureRoot ('env-loader-tests-' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $fixtureDirectory -Force | Out-Null
$encoding = [Text.UTF8Encoding]::new($false)
$variableNames = @('FR_S0_ENV_TEXT', 'FR_S0_ENV_URL', 'FR_S0_ENV_EMPTY', 'FR_S0_ENV_LITERAL')
$originalValues = @{}
foreach ($name in $variableNames) {
    $originalValues[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
}
$script:caseCount = 0

function Assert-Condition([bool]$Condition, [string]$Message) {
    if (-not $Condition) { throw $Message }
}

function Invoke-Case([string]$Name, [scriptblock]$Body) {
    & $Body
    $script:caseCount++
    Write-Host "PASS $Name"
}

function Write-Fixture([string]$Name, [string[]]$Lines) {
    $path = Join-Path $fixtureDirectory $Name
    [IO.File]::WriteAllText($path, ($Lines -join "`n"), $encoding)
    return $path
}

try {
    Invoke-Case 'quoted values, whitespace and equals signs are preserved' {
        $fixture = Write-Fixture 'quoted.env' @(
            '# comment', '  ', "FR_S0_ENV_TEXT='  literal text  '",
            'FR_S0_ENV_URL="http://127.0.0.1/path?a=b&c=d"'
        )
        & $loader -EnvFile $fixture
        Assert-Condition ($env:FR_S0_ENV_TEXT -ceq '  literal text  ') 'Quoted whitespace changed'
        Assert-Condition ($env:FR_S0_ENV_URL -ceq 'http://127.0.0.1/path?a=b&c=d') 'URL value changed'
    }
    Invoke-Case 'empty values override previous process values' {
        [Environment]::SetEnvironmentVariable('FR_S0_ENV_EMPTY', 'before', 'Process')
        $fixture = Write-Fixture 'empty.env' @('FR_S0_ENV_EMPTY=')
        & $loader -EnvFile $fixture
        $value = [Environment]::GetEnvironmentVariable('FR_S0_ENV_EMPTY', 'Process')
        Assert-Condition ($null -ne $value -and $value -ceq '') 'Empty value was removed instead of preserved'
    }
    Invoke-Case 'configuration values are data, never executed' {
        $literal = '$(throw "configuration must not execute")'
        $fixture = Write-Fixture 'literal.env' @('FR_S0_ENV_LITERAL=' + $literal)
        & $loader -EnvFile $fixture
        Assert-Condition ($env:FR_S0_ENV_LITERAL -ceq $literal) 'Configuration value was expanded'
    }
    Invoke-Case 'last duplicate key wins without returning configuration values' {
        $fixture = Write-Fixture 'duplicates.env' @('FR_S0_ENV_TEXT=first', 'FR_S0_ENV_TEXT=second')
        $output = @(& $loader -EnvFile $fixture)
        Assert-Condition ($env:FR_S0_ENV_TEXT -ceq 'second') 'Last key did not win'
        Assert-Condition ($output.Count -eq 0) 'Configuration data was written to the output stream'
    }
    Invoke-Case 'invalid syntax leaves the process environment unchanged' {
        [Environment]::SetEnvironmentVariable('FR_S0_ENV_TEXT', 'before', 'Process')
        $fixture = Write-Fixture 'invalid.env' @('FR_S0_ENV_TEXT=after', 'not-an-assignment')
        $rejected = $false
        try { & $loader -EnvFile $fixture } catch { $rejected = $true }
        Assert-Condition $rejected 'Invalid syntax was accepted'
        Assert-Condition ($env:FR_S0_ENV_TEXT -ceq 'before') 'Invalid file was partially applied'
    }
    Invoke-Case 'missing configuration file fails explicitly' {
        $rejected = $false
        try { & $loader -EnvFile (Join-Path $fixtureDirectory 'missing.env') } catch { $rejected = $true }
        Assert-Condition $rejected 'Missing file was accepted'
    }
    Write-Host "$script:caseCount tests passed"
} finally {
    foreach ($name in $variableNames) {
        [Environment]::SetEnvironmentVariable($name, $originalValues[$name], 'Process')
    }
    $safePrefix = [IO.Path]::GetFullPath($fixtureRoot).TrimEnd([IO.Path]::DirectorySeparatorChar) + [IO.Path]::DirectorySeparatorChar
    $resolvedFixtureDirectory = [IO.Path]::GetFullPath($fixtureDirectory)
    if (-not $resolvedFixtureDirectory.StartsWith($safePrefix, [StringComparison]::OrdinalIgnoreCase)) {
        throw 'Refusing to remove a fixture directory outside the task temporary directory'
    }
    Remove-Item -LiteralPath $resolvedFixtureDirectory -Recurse -Force
}
