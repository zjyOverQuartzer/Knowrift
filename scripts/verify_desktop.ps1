[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$BuildDirectory,
    [Parameter(Mandatory)][string]$EvidenceDirectory
)

$OutputEncoding = [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes

$build = (Resolve-Path -LiteralPath $BuildDirectory).Path
$evidence = (New-Item -ItemType Directory -Path $EvidenceDirectory -Force).FullName
$root = (New-Item -ItemType Directory -Path (Join-Path $evidence ([guid]::NewGuid().ToString('N')))).FullName
$java = (Get-Content -LiteralPath (Join-Path $build 'dev-java.txt') -Raw -Encoding UTF8).Trim()
$jdkBin = Split-Path -Parent $java
$oldWorkspace = $env:KNOWRIFT_DEV_WORKSPACE
$processes = [System.Collections.Generic.List[System.Diagnostics.Process]]::new()

function Wait-KnowriftCondition ([scriptblock]$Check, [string]$Message, [int]$Seconds = 20) {
    $deadline = [DateTime]::UtcNow.AddSeconds($Seconds)
    do {
        if (& $Check) { return }
        Start-Sleep -Milliseconds 160
    } while ([DateTime]::UtcNow -lt $deadline)
    throw $Message
}

function Get-KnowriftElements ($Process) {
    $Process.Refresh()
    if ($Process.HasExited -or $Process.MainWindowHandle -eq [IntPtr]::Zero) { return }
    try {
        $window = [System.Windows.Automation.AutomationElement]::FromHandle($Process.MainWindowHandle)
        $window.FindAll([System.Windows.Automation.TreeScope]::Descendants,
            [System.Windows.Automation.Condition]::TrueCondition)
    } catch [System.Windows.Automation.ElementNotAvailableException] {}
}

function Test-KnowriftText ($Process, [string]$Label) {
    return [bool](@(Get-KnowriftElements $Process | Where-Object {$_.Current.Name -eq $Label}).Count)
}

function Start-KnowriftWindow ([string]$Executable) {
    # This is the actual visible application window under UI Automation.
    $process = Start-Process -FilePath $Executable -PassThru
    $processes.Add($process)
    return $process
}

function Stop-KnowriftWindow ($Process) {
    if (!$Process.CloseMainWindow() -or !$Process.WaitForExit(15000) -or $Process.ExitCode -ne 0) {
        throw 'Desktop did not close normally'
    }
}

function Get-KnowriftChild ($Process) {
    $children = @(Get-CimInstance Win32_Process -Filter "ParentProcessId=$($Process.Id) AND Name='java.exe'")
    if ($children.Count -ne 1) { throw "Expected one Java core, got $($children.Count)" }
    $child = Get-Process -Id $children[0].ProcessId
    # Open the actual process handle while Java is alive so ExitCode remains available after it exits.
    $null = $child.Handle
    return $child
}

function Invoke-KnowriftRetry ($Process) {
    $button = Get-KnowriftElements $Process | Where-Object {
        $_.Current.Name -eq '重试核心' -and
        $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Button'
    } | Select-Object -First 1
    if (!$button) { throw 'Missing restart button' }
    $button.GetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern).Invoke()
}

try {
    $env:KNOWRIFT_DEV_WORKSPACE = Join-Path $root '工作区 A'
    $production = Join-Path $build 'knowrift.exe'
    $app = Start-KnowriftWindow $production
    Wait-KnowriftCondition { Test-KnowriftText $app '工作区已就绪，暂无项目。' } 'Production workspace did not open'
    $core = Get-KnowriftChild $app
    $processes.Add($core)
    $db = Join-Path $env:KNOWRIFT_DEV_WORKSPACE 'knowrift.sqlite3'
    if (!(Test-Path -LiteralPath $db)) { throw 'Missing isolated database' }
    'PASS real EXE/JAR: empty workspace and isolated database'

    $second = Start-KnowriftWindow $production
    Wait-KnowriftCondition { Test-KnowriftText $second '此工作区已在另一个知隙窗口中打开。' } 'Second instance was not blocked'
    Stop-KnowriftWindow $second
    'PASS second instance: same workspace rejected'

    $core.Kill()
    Wait-KnowriftCondition { Test-KnowriftText $app '核心服务已退出，可以重新启动。' } 'Core failure missing from UI'
    Invoke-KnowriftRetry $app
    Wait-KnowriftCondition { Test-KnowriftText $app '工作区已就绪，暂无项目。' } 'Core restart failed'
    $replacement = Get-KnowriftChild $app
    $processes.Add($replacement)
    if ($replacement.Id -eq $core.Id) { throw 'Core was not replaced' }
    Stop-KnowriftWindow $app
    if (!$replacement.WaitForExit(5000)) { throw 'Core did not exit' }
    if ($replacement.ExitCode -ne 0) { throw "Core exited with code $($replacement.ExitCode)" }
    'PASS core failure, user retry, new process, normal EOF shutdown'

    $fixture = (New-Item -ItemType Directory -Path (Join-Path $root 'fixture')).FullName
    $fixtureClasses = (New-Item -ItemType Directory -Path (Join-Path $fixture 'classes')).FullName
    Copy-Item -LiteralPath $production,(Join-Path $build 'dev-java.txt') -Destination $fixture
    Copy-Item -LiteralPath (Join-Path $build 'knowrift-core.jar') -Destination (Join-Path $fixture 'actual-core.jar')
    & (Join-Path $jdkBin 'javac.exe') -encoding UTF-8 -d $fixtureClasses (Join-Path $PSScriptRoot 'fixtures\JobProbe.java')
    if ($LASTEXITCODE) { throw 'Could not compile Job fixture' }
    $fixtureJar = Join-Path $fixture 'knowrift-core.jar'
    & (Join-Path $jdkBin 'jar.exe') --create --file $fixtureJar --main-class JobProbe -C $fixtureClasses .
    if ($LASTEXITCODE) { throw 'Could not package Job fixture' }

    $control = Start-Process -FilePath $java -ArgumentList ('-jar "{0}" --hold' -f $fixtureJar) -WindowStyle Hidden -PassThru
    $processes.Add($control)
    $pidFile = Join-Path $fixture 'job-processes.txt'
    $env:KNOWRIFT_DEV_WORKSPACE = Join-Path $root '工作区 B'
    $wrapped = Start-KnowriftWindow (Join-Path $fixture 'knowrift.exe')
    Wait-KnowriftCondition { Test-KnowriftText $wrapped '工作区已就绪，暂无项目。' } 'Job fixture did not start'
    $inside = @(Get-Content -LiteralPath $pidFile -Encoding UTF8 | ForEach-Object {Get-Process -Id ([int]$_)})
    if ($inside.Count -ne 3) { throw 'Missing Job fixture members' }
    foreach ($member in $inside) { $processes.Add($member) }
    $inside[0].Kill()
    Wait-KnowriftCondition { Test-KnowriftText $wrapped '核心服务已退出，可以重新启动。' } 'Wrapped core failure missing'
    foreach ($member in $inside) {
        if (!$member.WaitForExit(5000)) { throw 'Core crash left a Job member' }
    }
    $control.Refresh()
    if ($control.HasExited) { throw 'Unrelated Java process was terminated' }
    'PASS Java parent crash: all 3 Job processes exited, unrelated Java stayed alive'

    Invoke-KnowriftRetry $wrapped
    Wait-KnowriftCondition { Test-KnowriftText $wrapped '工作区已就绪，暂无项目。' } 'Wrapped core restart failed'
    $inside = @(Get-Content -LiteralPath $pidFile -Encoding UTF8 | ForEach-Object {Get-Process -Id ([int]$_)})
    if ($inside.Count -ne 3) { throw 'Missing restarted fixture members' }
    foreach ($member in $inside) { $processes.Add($member) }
    $wrapped.Kill()
    foreach ($member in $inside) {
        if (!$member.WaitForExit(5000)) { throw 'Host crash left a Job member' }
    }
    $control.Refresh()
    if ($control.HasExited) { throw 'Unrelated Java process was terminated on host crash' }
    'PASS Tauri crash: all 3 Job processes exited, unrelated Java stayed alive'

    $bad = (New-Item -ItemType Directory -Path (Join-Path $root 'bad-handshake')).FullName
    Copy-Item -LiteralPath $production,(Join-Path $build 'dev-java.txt') -Destination $bad
    Copy-Item -LiteralPath $fixtureJar -Destination (Join-Path $bad 'knowrift-core.jar')
    # No actual-core.jar, so the stand-in exits without a valid readiness frame.
    $env:KNOWRIFT_DEV_WORKSPACE = Join-Path $root '工作区 C'
    $failed = Start-KnowriftWindow (Join-Path $bad 'knowrift.exe')
    Wait-KnowriftCondition {
        (Test-KnowriftText $failed '核心启动握手失败，请核对桌面与核心版本。') -or
        (Test-KnowriftText $failed '核心服务已退出，可以重新启动。')
    } 'Invalid handshake did not surface a startup error'
    Stop-KnowriftWindow $failed
    'PASS incomplete startup handshake shown as an error'
} finally {
    $env:KNOWRIFT_DEV_WORKSPACE = $oldWorkspace
    foreach ($process in $processes) {
        try {
            if (!$process.HasExited) {
                $process.Kill()
                [void]$process.WaitForExit(5000)
            }
        } finally {
            $process.Dispose()
        }
    }
}
