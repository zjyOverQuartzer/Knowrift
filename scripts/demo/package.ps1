[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Exe,
    [Parameter(Mandatory)][string]$Jar,
    [Parameter(Mandatory)][string]$Java,
    [string]$Sample = (Join-Path $PSScriptRoot '同名资料.md'),
    [string]$LabSamples,
    [string]$RetrievalSamples,
    [string]$OcrSamples,
    [Parameter(Mandatory)][string]$OutputDirectory
)
$OutputEncoding = [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$ErrorActionPreference = 'Stop'

# Resolve inputs before creating an immutable candidate directory.
$exePath = (Get-Item -LiteralPath $Exe).FullName
$jarPath = (Get-Item -LiteralPath $Jar).FullName
$javaPath = (Get-Item -LiteralPath $Java).FullName
$samplePath = (Get-Item -LiteralPath $Sample).FullName
$fixture = Get-Content -LiteralPath (Join-Path $PSScriptRoot '同名资料.md') -Raw -Encoding utf8
$sampleText = Get-Content -LiteralPath $samplePath -Raw -Encoding utf8
if (($sampleText.Replace("`r`n", "`n").Trim()) -cne ($fixture.Replace("`r`n", "`n").Trim())) {
    throw 'The offline demo sample must match scripts/demo/同名资料.md.'
}
if (Test-Path -LiteralPath $OutputDirectory) {
    throw "The candidate directory already exists: $OutputDirectory"
}
$candidate = (New-Item -ItemType Directory -Path $OutputDirectory).FullName
$package = (New-Item -ItemType Directory -Path (Join-Path $candidate 'Knowrift-Demo')).FullName
Copy-Item -LiteralPath $exePath -Destination (Join-Path $package 'knowrift.exe')
Copy-Item -LiteralPath $jarPath -Destination (Join-Path $package 'knowrift-core.jar')
[IO.File]::WriteAllText((Join-Path $package '同名资料.md'), $fixture, [Text.UTF8Encoding]::new($false))
Copy-Item -LiteralPath (Join-Path $PSScriptRoot '快速演示.md') -Destination $package
[IO.File]::WriteAllText((Join-Path $package '栈.md'), "# 栈`n`n栈按后进先出的顺序取出元素。", [Text.UTF8Encoding]::new($false))
[IO.File]::WriteAllText((Join-Path $package '栈与队列.md'), "# 栈`n`n栈按后进先出的顺序取出元素。`n`n# 队列`n`n普通队列按先进先出的顺序取出元素。", [Text.UTF8Encoding]::new($false))
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'Start-Knowrift-Demo.cmd') -Destination $package
$utf8 = [Text.UTF8Encoding]::new($false)
[IO.File]::WriteAllText((Join-Path $package 'dev-java.txt'), $javaPath + [Environment]::NewLine, $utf8)
if ($RetrievalSamples) {
    Copy-Item -LiteralPath (Join-Path $RetrievalSamples 'K01.md') -Destination (Join-Path $package '分数与加法.md')
    Copy-Item -LiteralPath (Join-Path $RetrievalSamples 'K02.md') -Destination (Join-Path $package '团队讨论.md')
}
if ($LabSamples) {
    foreach ($name in @('D02.pdf','D03.pdf','D04.docx','D05.doc')) {
        Copy-Item -LiteralPath (Join-Path $LabSamples $name) -Destination $package
    }
}
if ($OcrSamples) {
    foreach ($name in @('图片识别演示.md','ocr-example.png','ocr-empty.png')) {
        Copy-Item -LiteralPath (Join-Path $OcrSamples $name) -Destination $package
    }
}
$manifest = Get-ChildItem -LiteralPath $package -File | Sort-Object Name | ForEach-Object {
    '{0}  {1}' -f (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant(), $_.Name
}
[IO.File]::WriteAllLines((Join-Path $package 'SHA256SUMS.txt'), [string[]]$manifest, $utf8)
$archive = Join-Path $candidate 'Knowrift-Windows-Demo.zip'
Compress-Archive -LiteralPath $package -DestinationPath $archive
Get-FileHash -LiteralPath $archive -Algorithm SHA256
