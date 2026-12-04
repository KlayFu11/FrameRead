[CmdletBinding()]
param(
    [string]$EnvFile = (Join-Path $PSScriptRoot '../.env')
)

$ErrorActionPreference = 'Stop'
if (-not (Test-Path -LiteralPath $EnvFile -PathType Leaf)) {
    throw "Local environment file not found: $EnvFile"
}

# 先完整解析，再设置当前进程；配置是数据，不能通过执行脚本来加载。
$values = [ordered]@{}
$lineNumber = 0
foreach ($rawLine in [IO.File]::ReadAllLines($EnvFile, [Text.Encoding]::UTF8)) {
    $lineNumber++
    $line = $rawLine.Trim()
    if ($line.Length -eq 0 -or $line.StartsWith('#')) { continue }
    if ($line -notmatch '^([A-Za-z_][A-Za-z0-9_]*)=(.*)$') {
        throw "Invalid environment assignment at line $lineNumber"
    }
    $name = $Matches[1]
    $value = $Matches[2]
    if ($value.StartsWith("'") -or $value.StartsWith('"')) {
        if ($value.Length -lt 2 -or $value[-1] -ne $value[0]) {
            throw "Unclosed environment value at line $lineNumber"
        }
        $value = $value.Substring(1, $value.Length - 2)
    }
    $values[$name] = $value
}

foreach ($entry in $values.GetEnumerator()) {
    [Environment]::SetEnvironmentVariable($entry.Key, $entry.Value, 'Process')
}
