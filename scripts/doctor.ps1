[CmdletBinding()]
param([string]$JavaHome = $env:KNOWRIFT_JAVA_HOME)

$OutputEncoding = [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$ErrorActionPreference = 'Stop'
$arguments = @('doctor')
if ($JavaHome) { $arguments += @('--java-home', $JavaHome) }
& py.exe -3.12 -B -X utf8 (Join-Path $PSScriptRoot 'project.py') @arguments
exit $LASTEXITCODE
