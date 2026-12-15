[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Exe,
    [Parameter(Mandatory)][string]$Jar,
    [Parameter(Mandatory)][string]$Java,
    [Parameter(Mandatory)][string]$Sample,
    [Parameter(Mandatory)][string]$OutputDirectory
)
$OutputEncoding = [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$ErrorActionPreference = 'Stop'

# Resolve inputs before creating an immutable candidate directory.
$exePath = (Get-Item -LiteralPath $Exe).FullName
$jarPath = (Get-Item -LiteralPath $Jar).FullName
$javaPath = (Get-Item -LiteralPath $Java).FullName
$samplePath = (Get-Item -LiteralPath $Sample).FullName
if (Test-Path -LiteralPath $OutputDirectory) {
    throw "The candidate directory already exists: $OutputDirectory"
}
$candidate = (New-Item -ItemType Directory -Path $OutputDirectory).FullName
$package = (New-Item -ItemType Directory -Path (Join-Path $candidate 'Knowrift-Demo')).FullName
Copy-Item -LiteralPath $exePath -Destination (Join-Path $package 'knowrift.exe')
Copy-Item -LiteralPath $jarPath -Destination (Join-Path $package 'knowrift-core.jar')
Copy-Item -LiteralPath $samplePath -Destination (Join-Path $package '同名资料.md')
Copy-Item -LiteralPath (Join-Path $PSScriptRoot '快速演示.md') -Destination $package
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'Start-Knowrift-Demo.cmd') -Destination $package
$utf8 = [Text.UTF8Encoding]::new($false)
[IO.File]::WriteAllText((Join-Path $package 'dev-java.txt'), $javaPath + [Environment]::NewLine, $utf8)
$manifest = Get-ChildItem -LiteralPath $package -File | Sort-Object Name | ForEach-Object {
    '{0}  {1}' -f (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant(), $_.Name
}
[IO.File]::WriteAllLines((Join-Path $package 'SHA256SUMS.txt'), [string[]]$manifest, $utf8)
$archive = Join-Path $candidate 'Knowrift-Windows-Demo.zip'
Compress-Archive -LiteralPath $package -DestinationPath $archive
Get-FileHash -LiteralPath $archive -Algorithm SHA256
