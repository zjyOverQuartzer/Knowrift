[CmdletBinding()]
param(
    [string]$BuildDirectory,
    [string]$PythonHome = 'D:\python\python-3.12.10',
    [string]$JdkHome = 'D:\java\jdk-17',
    [switch]$DiagnoseMissingWebView
)

$OutputEncoding = [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$ErrorActionPreference = 'Stop'
$scriptRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$root = (Resolve-Path (Join-Path $scriptRoot '..')).Path
if (-not $BuildDirectory) { $BuildDirectory = Join-Path $root 'artifacts\M0-02\20261215-164220-188571' }
$runId = Get-Date -Format 'yyyyMMdd-HHmmss-fff'
$media = Join-Path $root "artifacts\M0-03\$runId\media"
$evidence = Split-Path $media -Parent
$logPath = Join-Path $evidence 'commands.log'
$manifestPath = Join-Path $evidence 'manifest.sha256'
$archivePath = Join-Path $evidence 'Knowrift-M0-03-preflight.zip'
$failure = $false
New-Item -ItemType Directory -Path $evidence -Force | Out-Null

function Record([string]$Text) {
    $Text | Tee-Object -FilePath $logPath -Append | Out-Null
}

function WriteUtf8Lines([string]$Path, [string[]]$Lines) {
    [System.IO.File]::WriteAllLines($Path, $Lines, [System.Text.UTF8Encoding]::new($false))
}

function Run([string]$Executable, [string[]]$Arguments, [string]$WorkingDirectory = $root) {
    $display = 'COMMAND ' + ("`"$Executable`" " + (($Arguments | ForEach-Object { if ($_ -match '[\s"]') { '"' + $_.Replace('"', '\"') + '"' } else { $_ } }) -join ' ')).Trim()
    Record $display
    $previousPreference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $previousLocation = Get-Location
    try {
        Set-Location -LiteralPath $WorkingDirectory
        $output = & $Executable @Arguments 2>&1
        $code = $LASTEXITCODE
    }
    finally {
        Set-Location -LiteralPath $previousLocation
        $ErrorActionPreference = $previousPreference
    }
    foreach ($line in $output) { Record ([string]$line) }
    Record "EXIT_CODE $code"
    return $code
}

function TreeBytes([string]$Path) {
    (Get-ChildItem -LiteralPath $Path -Recurse -File | Measure-Object -Property Length -Sum).Sum
}

function WebViewInventory {
    $locations = @(
        @{ Name = 'machine-x86'; Path = (Join-Path ${env:ProgramFiles(x86)} 'Microsoft\EdgeWebView\Application') },
        @{ Name = 'machine'; Path = (Join-Path $env:ProgramFiles 'Microsoft\EdgeWebView\Application') },
        @{ Name = 'user'; Path = (Join-Path $env:LOCALAPPDATA 'Microsoft\EdgeWebView\Application') }
    )
    $found = @()
    foreach ($location in $locations) {
        if (Test-Path -LiteralPath $location.Path) {
            foreach ($version in Get-ChildItem -LiteralPath $location.Path -Directory) {
                $runtime = Join-Path $version.FullName 'msedgewebview2.exe'
                if (Test-Path -LiteralPath $runtime) {
                    $found += [pscustomobject]@{ Scope = $location.Name; Version = $version.Name; Path = $runtime }
                }
            }
        }
    }
    return $found
}

function DiagnoseWebView([string[]]$Locations = @('machine-x86', 'machine', 'user')) {
    $all = @(WebViewInventory)
    $found = @($all | Where-Object { $Locations -contains $_.Scope })
    Record "WebView2_COUNT $($found.Count)"
    foreach ($entry in $found) { Record "WebView2 $($entry.Scope) $($entry.Version) $($entry.Path)" }
    if ($found.Count -eq 0) {
        Record 'MISSING_COMPONENT WebView2 Evergreen Runtime'
        Record "REPAIR_GUIDANCE $(Join-Path $media 'WEBVIEW2.txt')"
        return $false
    }
    return $true
}

function CopyPythonRuntime([string]$Source, [string]$Destination) {
    $excludeDirs = @('Doc', 'include', 'libs', 'tcl', 'Tools', 'Scripts', 'share', 'DLLs\test')
    New-Item -ItemType Directory -Path $Destination -Force | Out-Null
    foreach ($item in Get-ChildItem -LiteralPath $Source -Force) {
        if ($item.PSIsContainer -and ($excludeDirs -contains $item.Name)) { continue }
        if (-not $item.PSIsContainer -and ($item.Extension -in @('.dll', '.zip') -or $item.Name -in @('python.exe', 'LICENSE.txt'))) {
            Copy-Item -LiteralPath $item.FullName -Destination $Destination -Force
        }
        elseif ($item.PSIsContainer -and $item.Name -eq 'DLLs') {
            $targetDlls = Join-Path $Destination 'DLLs'
            New-Item -ItemType Directory -Path $targetDlls -Force | Out-Null
            Get-ChildItem -LiteralPath $item.FullName -File | Where-Object { ($_.Extension -in @('.pyd', '.dll')) -and $_.Name -notmatch '_test|_testcapi|_ctypes_test' } | Copy-Item -Destination $targetDlls
        }
        elseif ($item.PSIsContainer -and $item.Name -eq 'Lib') {
            $targetLib = Join-Path $Destination 'Lib'
            New-Item -ItemType Directory -Path $targetLib -Force | Out-Null
            foreach ($child in Get-ChildItem -LiteralPath $item.FullName -Force) {
                if ($child.Name -in @('test', 'tests', 'idlelib', 'tkinter', 'turtledemo', 'ensurepip', 'venv', 'distutils', '__pycache__', 'site-packages')) { continue }
                Copy-Item -LiteralPath $child.FullName -Destination $targetLib -Recurse -Force
            }
        }
    }
    WriteUtf8Lines (Join-Path $Destination 'pyvenv.cfg') @('home = .', 'include-system-site-packages = false', 'version = 3.12')
}

if ($DiagnoseMissingWebView) {
    New-Item -ItemType Directory -Path $media -Force | Out-Null
    WriteUtf8Lines (Join-Path $media 'WEBVIEW2.txt') @('fixture repair guidance')
    $script:logPath = Join-Path $evidence 'missing-webview-diagnostic.log'
    $script:media = $media
    [void](DiagnoseWebView @('fixture-none'))
    $hasMissingMessage = Select-String -LiteralPath $script:logPath -SimpleMatch 'MISSING_COMPONENT WebView2 Evergreen Runtime' -Quiet
    $hasRepairPath = Select-String -LiteralPath $script:logPath -SimpleMatch 'WEBVIEW2.txt' -Quiet
    if (-not $hasMissingMessage -or -not $hasRepairPath) {
        throw 'Missing WebView2 component diagnostic or repair path was not recorded'
    }
    Record 'RESULT PASS: missing-component branch produced diagnosis and repair-path reference.'
    exit 0
}

try {
    New-Item -ItemType Directory -Path $media -Force | Out-Null
    Record "runId=$runId"
    Record "workspace=$root"
    Record "baselineCommit=2304e66d7367baaf5981d1fc8617a286a513b32f"
    Record "pairedBuild=M0-02 20261215-164220-188571"
    Record "medium=preflight portable directory; not a release installer"

    $exeSource = Join-Path $BuildDirectory 'knowrift.exe'
    $jarSource = Join-Path $BuildDirectory 'knowrift-core.jar'
    foreach ($source in @($exeSource, $jarSource, (Join-Path $JdkHome 'bin\jlink.exe'), (Join-Path $PythonHome 'python.exe'))) {
        if (-not (Test-Path -LiteralPath $source -PathType Leaf)) { throw "Required input missing: $source" }
    }

    $components = Join-Path $media 'components'
    $runtime = Join-Path $media 'runtime'
    $python = Join-Path $media 'python'
    New-Item -ItemType Directory -Path $components -Force | Out-Null
    Copy-Item -LiteralPath $exeSource -Destination (Join-Path $media 'knowrift.exe')
    Copy-Item -LiteralPath $jarSource -Destination (Join-Path $media 'knowrift-core.jar')
    Copy-Item -LiteralPath (Join-Path $root 'workers\knowrift_worker') -Destination $components -Recurse
    Copy-Item -LiteralPath (Join-Path $root 'workers\pyproject.toml') -Destination $components
    Copy-Item -LiteralPath (Join-Path $root 'scripts\m003_protocol_probe.py') -Destination $media
    $jlink = Join-Path $JdkHome 'bin\jlink.exe'
    $modules = 'java.base,java.compiler,java.desktop,java.instrument,java.logging,java.management,java.naming,java.net.http,java.prefs,java.security.jgss,java.sql,java.xml,jdk.crypto.ec,jdk.crypto.mscapi,jdk.localedata'
    $jlinkCode = Run $jlink @('--add-modules', $modules, '--strip-debug', '--no-man-pages', '--no-header-files', '--compress=2', '--output', $runtime)
    if ($jlinkCode -ne 0) { throw "jlink failed with exit code $jlinkCode" }
    CopyPythonRuntime $PythonHome $python
    # jlink already copies module license notices into runtime\legal.
    Copy-Item -LiteralPath (Join-Path $PythonHome 'LICENSE.txt') -Destination $python
    @(
        'Knowrift M0-03 preflight directory; paired with M0-02 build 20261215-164220-188571.',
        'This is a disposable test medium, not the frozen single-entry installer or a release candidate.',
        'The bundled EXE starts its same-directory runtime\bin\java.exe. The bundled Python runtime runs the isolated worker protocol probe.',
        'The worker is not connected to the Java scheduler. The probe checks protocol framing and shutdown only.',
        'WebView2 is an installed Windows component, not bundled here. Missing runtime diagnostic and manual repair instructions are in WEBVIEW2.txt.'
    ) | ForEach-Object { [string]$_ } | ForEach-Object -Begin { $lines = [System.Collections.Generic.List[string]]::new() } -Process { $lines.Add($_) } -End { WriteUtf8Lines (Join-Path $media 'README.txt') $lines.ToArray() }
    @(
        'WebView2 preflight diagnosis',
        'The installed Evergreen Runtime is searched under Program Files (x86), Program Files, and the current user LocalAppData Microsoft\EdgeWebView\Application directories.',
        'If absent, install the Microsoft Edge WebView2 Evergreen Runtime using its official standalone installer on a network-connected machine, then transfer and run that signed installer on the offline test machine.',
        'Official download page: https://developer.microsoft.com/microsoft-edge/webview2/',
        'After installation, rerun scripts\m003_smoke.ps1. Record the runtime path and version. M0-03 does not bundle an installer because redistribution and signature acceptance remain unresolved; M6 must supply a verified repair path.'
    ) | ForEach-Object { [string]$_ } | ForEach-Object -Begin { $lines = [System.Collections.Generic.List[string]]::new() } -Process { $lines.Add($_) } -End { WriteUtf8Lines (Join-Path $media 'WEBVIEW2.txt') $lines.ToArray() }

    $runtimeJava = Join-Path $runtime 'bin\java.exe'
    $pythonExe = Join-Path $python 'python.exe'
    if ((Run $runtimeJava @('-version')) -ne 0) { throw 'Bundled JRE version probe failed' }
    if ((Run $runtimeJava @('-jar', (Join-Path $media 'knowrift-core.jar'), '--self-check')) -ne 0) { throw 'Bundled Java core self-check failed' }
    if ((Run $pythonExe @('-B', '-X', 'utf8', '-m', 'knowrift_worker', '--self-check') (Join-Path $media 'components')) -ne 0) { throw 'Bundled worker self-check failed' }
    if ((Run $pythonExe @('-B', '-X', 'utf8', (Join-Path $media 'm003_protocol_probe.py'), $pythonExe, (Join-Path $media 'components')) $media) -ne 0) { throw 'Bundled worker real protocol probe failed' }

    $hasWebViewRuntime = DiagnoseWebView
    if (-not $hasWebViewRuntime) {
        $failure = $true
    }

    $smokePath = Join-Path $root 'scripts\m003_smoke.ps1'
    if (-not (Test-Path -LiteralPath $smokePath)) { throw 'Missing independent GUI/core smoke script' }
    if ($env:M003_SKIP_GUI_SMOKE -eq '1') { Record 'GUI_SMOKE_SKIPPED_BY_REQUEST' }
    else {
        $smokeCode = Run 'pwsh.exe' @('-NoProfile', '-File', $smokePath, '-MediaDirectory', $media, '-EvidenceDirectory', $evidence) $root
        if ($smokeCode -ne 0) { $failure = $true }
    }

    $files = Get-ChildItem -LiteralPath $media -Recurse -File | Sort-Object FullName
    $records = foreach ($file in $files) {
        $hash = (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
        $relative = $file.FullName.Substring($media.Length + 1).Replace('\', '/')
        "${hash}  ${relative}  $($file.Length)"
    }
    WriteUtf8Lines $manifestPath ([string[]]$records)
    Compress-Archive -Path (Join-Path $media '*') -DestinationPath $archivePath -CompressionLevel Optimal -Force
    $archiveHash = (Get-FileHash -LiteralPath $archivePath -Algorithm SHA256).Hash.ToLowerInvariant()
    Record "MEDIA_PATH $media"
    Record "MEDIA_BYTES $(TreeBytes $media)"
    Record "ARCHIVE_PATH $archivePath"
    Record "ARCHIVE_BYTES $((Get-Item -LiteralPath $archivePath).Length)"
    Record "ARCHIVE_SHA256 $archiveHash"
    Record "MANIFEST_SHA256 $((Get-FileHash -LiteralPath $manifestPath -Algorithm SHA256).Hash.ToLowerInvariant())"
    if ($failure) {
        Record 'RESULT BLOCKED: missing required component or failed smoke; media remains available for diagnosis.'
        exit 2
    }
    Record 'RESULT PASS: development-machine preflight only; clean VM installation remains unverified.'
    exit 0
}
catch {
    Record "FAIL $($_.Exception.Message)"
    exit 1
}
