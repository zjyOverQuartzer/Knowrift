[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string]$MediaDirectory,
    [Parameter(Mandatory)] [string]$EvidenceDirectory
)

$OutputEncoding = [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$ErrorActionPreference = 'Stop'
$media = [System.IO.Path]::GetFullPath($MediaDirectory)
$evidence = [System.IO.Path]::GetFullPath($EvidenceDirectory)
New-Item -ItemType Directory -Path $evidence -Force | Out-Null
$log = Join-Path $evidence 'desktop-smoke.log'
$workspace = Join-Path $evidence '开发机 隔离工作区'
$app = $null
$code = 0
$marker = Join-Path $media 'dev-java.txt'
$markerCreated = $false

function Record([string]$Text) { $Text | Tee-Object -FilePath $log -Append }

try {
    Remove-Item -LiteralPath $workspace -Recurse -Force -ErrorAction SilentlyContinue
    New-Item -ItemType Directory -Path $workspace -Force | Out-Null
    if (-not (Test-Path -LiteralPath $marker)) {
        [System.IO.File]::WriteAllText($marker, (Join-Path $media 'runtime\bin\java.exe') + "`n", [System.Text.UTF8Encoding]::new($false))
        $markerCreated = $true
    }
    $env:KNOWRIFT_DEV_WORKSPACE = $workspace
    $exe = Join-Path $media 'knowrift.exe'
    Record "COMMAND `"$exe`""
    $app = Start-Process -FilePath $exe -PassThru -WorkingDirectory $media
    Record "APP_PID $($app.Id)"
    $deadline = [DateTime]::UtcNow.AddSeconds(30)
    $java = $null
    while ([DateTime]::UtcNow -lt $deadline) {
        $app.Refresh()
        if ($app.HasExited) { throw "Desktop exited early with code $($app.ExitCode)" }
        $java = Get-CimInstance Win32_Process -Filter "Name='java.exe' AND ParentProcessId=$($app.Id)" -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($java -and $app.MainWindowHandle -ne 0) { break }
        Start-Sleep -Milliseconds 250
    }
    if (-not $java) { throw 'Java core was not started by the desktop host before timeout' }
    if ($app.MainWindowHandle -eq 0) { throw 'Desktop main window did not become visible' }
    $javaPath = [System.IO.Path]::GetFullPath($java.ExecutablePath)
    $expectedJava = [System.IO.Path]::GetFullPath((Join-Path $media 'runtime\bin\java.exe'))
    Record "WINDOW_TITLE $($app.MainWindowTitle)"
    Record "JAVA_PID $($java.ProcessId)"
    Record "JAVA_PATH $javaPath"
    if (-not $javaPath.Equals($expectedJava, [StringComparison]::OrdinalIgnoreCase)) { throw 'Desktop did not launch the bundled JRE' }
    $database = Join-Path $workspace 'knowrift.sqlite3'
    $deadline = [DateTime]::UtcNow.AddSeconds(10)
    while (-not (Test-Path -LiteralPath $database) -and [DateTime]::UtcNow -lt $deadline) { Start-Sleep -Milliseconds 250 }
    if (-not (Test-Path -LiteralPath $database)) { throw 'Java core did not initialize the isolated workspace database' }
    Record "DATABASE_PATH $database"
    Record "DATABASE_BYTES $((Get-Item -LiteralPath $database).Length)"
    Record 'RESULT PASS GUI main window + bundled Java child + isolated database'
}
catch {
    $code = 1
    Record "FAIL $($_.Exception.Message)"
    if ($app -and -not $app.HasExited) {
        Get-CimInstance Win32_Process -Filter "Name='java.exe' AND ParentProcessId=$($app.Id)" -ErrorAction SilentlyContinue | ForEach-Object {
            Record "JAVA_STDOUT_DIAGNOSTICS not collected pid=$($_.ProcessId)"
        }
    }
}
finally {
    if ($app) {
        $app.Refresh()
        if (-not $app.HasExited) {
            [void]$app.CloseMainWindow()
            if (-not $app.WaitForExit(10000)) {
                Record 'APP_CLOSE_TIMEOUT terminating isolated smoke process'
                Stop-Process -Id $app.Id -Force -ErrorAction SilentlyContinue
                $app.WaitForExit()
                $code = 1
            }
        }
        Record "APP_EXIT_CODE $($app.ExitCode)"
    }
    Remove-Item Env:\KNOWRIFT_DEV_WORKSPACE -ErrorAction SilentlyContinue
    if ($markerCreated) { Remove-Item -LiteralPath $marker -Force -ErrorAction SilentlyContinue }
}
exit $code
