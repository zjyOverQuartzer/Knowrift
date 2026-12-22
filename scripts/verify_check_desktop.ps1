# Dot-sourced after the isolated synthetic project and native file selection.
function Read-KnowriftCheck {
    $data = & py.exe -3.12 -B -X utf8 (Join-Path $PSScriptRoot 'verify_checks.py') read (Join-Path $workspace 'knowrift.sqlite3')
    if ($LASTEXITCODE -ne 0) { throw 'Isolated checkpoint read failed' }
    return ($data | ConvertFrom-Json)
}
function Find-KnowriftAnswer {
    Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
        $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Edit' -and
        $_.Current.Name -like '*文字作答*' -and $_.Current.IsEnabled
    } | Select-Object -First 1
}
function Test-KnowriftAnswer ([string]$Value) {
    $field = Find-KnowriftAnswer
    $field -and $field.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).Current.Value -eq $Value
}
$selected = @(Get-KnowriftReadyMaterials)[0]
$selected.GetCurrentPattern([System.Windows.Automation.TogglePattern]::Pattern).Toggle()
Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存资料范围' } 'save scope')
if ($VerifyHybrid) {
    $result.hybrid = 'NOT_RUN'
    try {
        $queryField = Wait-KnowriftUi {
            Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
                $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Edit' -and $_.Current.Name -like '*检索词*'
            } | Select-Object -First 1
        } 'search field'
        Select-KnowriftSearchMode '混合检索'
        $queryField.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).SetValue('地址空间')
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '搜索' } 'search submit')
        $null = Wait-KnowriftUi { Find-KnowriftText '结果绑定范围版本' } 'search response' 310
        $result.hybrid = if (Find-KnowriftText '关键词检索 · BM25 ·') { 'KEYWORD_ONLY' } elseif (Find-KnowriftText 'BM25 + BGE-M3') { 'HYBRID' } else { 'UNKNOWN' }
        if ($ExpectKeywordOnly) {
            if ($result.hybrid -ne 'KEYWORD_ONLY') { throw 'Expected keyword-only search fallback' }
            $null = Wait-KnowriftUi { Find-KnowriftText '本地向量模型不可用，仅显示关键词结果' } 'degradation gap notice' 3
            $result.degradation = 'KEYWORD_ONLY with visible gap and keyword results'
        }
        Save-KnowriftScreen '00-search.png'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '回看原文位置' } 'search result')
        $null = Wait-KnowriftUi { Find-KnowriftText '原文 · 同名资料.md' } 'original locator'
        $result.searchLocator = 'shown'
    } catch {
        $result.searchError = $_.ToString()
    }
}
if ($VerifyWorkspace) {
    $null = Wait-KnowriftUi { Find-KnowriftButton '开始日常检验' } 'saved materials'
    Save-KnowriftScreen '00-scope.png'
}
if ($VerifyInsights) {
    $hwnd = $script:app.MainWindowHandle
    [void][KnowriftPickerAutomation]::ShowWindow($hwnd, 9)
    if (![KnowriftPickerAutomation]::SetWindowPos($hwnd,[IntPtr]::Zero,0,0,850,670,0x14)) {
        throw 'Unable to resize desktop for the insight drawer check.'
    }
    try {
        $null = Wait-KnowriftUi { !(Find-KnowriftButton '关闭学习洞察') } 'inline panel collapsed after resize'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '学习洞察' } 'open narrow window drawer')
        $null = Wait-KnowriftUi { Find-KnowriftButton '关闭学习洞察' } 'drawer visible'
        Save-KnowriftScreen '00-compact-drawer.png'
        [void][KnowriftPickerAutomation]::SetForegroundWindow($hwnd)
        if ([KnowriftPickerAutomation]::GetForegroundWindow() -ne $hwnd) { throw 'Knowrift window is not foreground; skipped Escape input.' }
        [Windows.Forms.SendKeys]::SendWait('{ESC}')
        $null = Wait-KnowriftUi {
            $trigger = Find-KnowriftButton '学习洞察'
            if (!(Find-KnowriftButton '关闭学习洞察') -and $trigger -and $trigger.Current.HasKeyboardFocus) { $trigger }
        } 'Escape closed the drawer and returned focus'
        $result.steps += 'Resized to a narrow window, opened the insight drawer, and verified Escape returns focus.'
    } finally { [void][KnowriftPickerAutomation]::ShowWindow($hwnd, 3) }
}
[IO.File]::WriteAllText((Join-Path $workspace 'check-wait-material'), 'wait')
Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '开始日常检验' } 'start check')
$null = Wait-KnowriftUi { Find-KnowriftText '等待资料就绪' } 'waiting for material'
$waiting = Read-KnowriftCheck
if ($waiting.phase -ne 'WAITING' -or $waiting.elapsed -ne 0 -or $waiting.shown -ne 0 -or
    $waiting.questions -ne 0 -or $waiting.text) {
    throw 'Waiting check must not expose a stem, editor or clock'
}
if (Find-KnowriftAnswer) { throw 'Waiting check must not expose an answer editor' }
Save-KnowriftScreen '00-waiting.png'
Start-Sleep -Milliseconds 1300
$waitingAgain = Read-KnowriftCheck
if ($waitingAgain.phase -ne 'WAITING' -or $waitingAgain.elapsed -ne 0 -or $waitingAgain.shown -ne 0 -or
    $waitingAgain.questions -ne 0) { throw 'Waiting check started early' }
Remove-Item -LiteralPath (Join-Path $workspace 'check-wait-material') -ErrorAction Stop
$ready = Wait-KnowriftUi {
    $live = Read-KnowriftCheck
    if ($live.phase -ne 'WAITING' -and $live.questions -eq 2 -and $live.shown -eq 1 -and $live.elapsed -gt 0) { $live }
} 'material ready and clock resumed' 15
$result.waiting = [ordered]@{
    phase = $waiting.phase; elapsedMs = $waiting.elapsed; questions = $waiting.questions; shown = $waiting.shown
    readyPhase = $ready.phase; readyQuestions = $ready.questions; readyShown = $ready.shown; readyElapsedMs = $ready.elapsed
}
$field = Wait-KnowriftUi { Find-KnowriftAnswer } 'visible question and editor'
$checklistToggle = Find-KnowriftButton '检验清单与说明'
if ($checklistToggle) { Invoke-KnowriftButton $checklistToggle }
$null = Wait-KnowriftUi { Find-KnowriftText '线程共享边界' } 'two-item checklist'
if ($checklistToggle) { Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '检验清单与说明' } 'close checklist') }
$null = Wait-KnowriftUi { Find-KnowriftText '不同进程如何隔离各自的地址空间' } 'first question'
$null = Wait-KnowriftUi { (Read-KnowriftCheck).elapsed -gt 0 } 'first timed checkpoint'
$result.initial = Read-KnowriftCheck
Save-KnowriftScreen '01-check.png'
$text = '这是合成草稿 KN-721'
$field.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).SetValue($text)
$null = Wait-KnowriftUi { (Read-KnowriftCheck).text -eq $text } 'persisted text'
$result.typed = Read-KnowriftCheck
Save-KnowriftScreen '02-typed.png'
if ($VerifyEvidenceDuringPractice) {
    $hwnd = $script:app.MainWindowHandle
    [void][KnowriftPickerAutomation]::ShowWindow($hwnd, 9)
    if (![KnowriftPickerAutomation]::SetWindowPos($hwnd,[IntPtr]::Zero,0,0,850,670,0x14)) {
        throw 'Unable to resize Knowrift for the compact evidence check'
    }
    $null = Wait-KnowriftUi { !(Find-KnowriftButton '关闭学习洞察') } 'insights collapsed after resizing'
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '学习洞察' } 'open insights drawer')
    Invoke-KnowriftButton (Wait-KnowriftUi {
        Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
            $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Button' -and
            $_.Current.Name -like '查看资料主题依据 · *'
        } | Select-Object -First 1
    } 'select graph topic during practice')
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '打开资料原文' } 'open evidence during practice')
    $null = Wait-KnowriftUi { Find-KnowriftButton '关闭原文' } 'central evidence reader'
    $null = Wait-KnowriftUi { Find-KnowriftText '导入时保留的 Markdown 原始文本。' } 'topic opens the Markdown source instead of the first fragment'
    if (Find-KnowriftAnswer) { throw 'Practice editor should be hidden during preview' }
    Save-KnowriftScreen '03-practice-evidence.png'
    Invoke-KnowriftButton (Find-KnowriftButton '关闭原文')
    $null = Wait-KnowriftUi {
        $source = Find-KnowriftButton '打开资料原文'
        if ($source -and $source.Current.HasKeyboardFocus) { $source }
    } 'restore the previous source inside the drawer'
    Save-KnowriftScreen '04-return-to-insights.png'
    Invoke-KnowriftButton (Find-KnowriftButton '关闭学习洞察')
    $null = Wait-KnowriftUi { Test-KnowriftAnswer $text } 'same draft after viewing evidence'
    $null = Wait-KnowriftUi { Find-KnowriftText '不同进程如何隔离各自的地址空间' } 'same question after viewing evidence'
    if ((Read-KnowriftCheck).question -ne $result.typed.question) { throw 'Preview changed the active question' }
    $field = Find-KnowriftAnswer
    $field.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).SetValue($text + '，继续作答')
    $null = Wait-KnowriftUi { (Read-KnowriftCheck).text -eq ($text + '，继续作答') } 'can continue typing after preview'
    Save-KnowriftScreen '05-practice-draft-restored.png'
    Stop-KnowriftDesktop
    $result.steps += 'Opened evidence during practice in the compact window, restored the selected source and focus, and continued typing on the same question.'
    $result.state = 'PASS'
    return
}
if ($SubmitAnswer) {
    if ($EvaluationRun) {
        . (Join-Path $PSScriptRoot 'verify_evaluation_desktop.ps1')
        return
    }
    . (Join-Path $PSScriptRoot 'verify_answer_desktop.ps1')
    return
}
$field.SetFocus()
$null = Wait-KnowriftUi { $field.Current.HasKeyboardFocus } 'focused answer'
$writer = $field.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern)
$result.continuous = @()
$watch = [Diagnostics.Stopwatch]::StartNew()
$startSample = Read-KnowriftCheck
do {
    if (!$field.Current.HasKeyboardFocus -or !$field.Current.IsEnabled) { throw 'Answer lost keyboard focus' }
    # Do not refocus between writes. UI Automation targets this editor directly.
    $text += '7'
    $writer.SetValue($text)
    Start-Sleep -Milliseconds 650
    if (!$field.Current.HasKeyboardFocus -or !$field.Current.IsEnabled) { throw 'Answer lost focus after input' }
    if ($field.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).Current.Value -ne $text) {
        throw 'Draft lost or overwritten'
    }
    $live = Read-KnowriftCheck
    $result.continuous += [ordered]@{
        atMs = $watch.ElapsedMilliseconds
        focused = $field.Current.HasKeyboardFocus
        enabled = $field.Current.IsEnabled
        typedLength = $text.Length
        savedLength = $live.text.Length
        elapsedMs = $live.elapsed
        checkpoint = $live.cp
    }
    if ($live.question -ne $startSample.question -or $live.shown -ne 1 -or $live.cv -ne $startSample.cv -or
        $live.elapsed -lt $startSample.elapsed -or !$text.StartsWith($live.text)) { throw 'Invalid ongoing draft or clock' }
} while ($watch.ElapsedMilliseconds -lt 36500)
$result.continuousMs = $watch.ElapsedMilliseconds
$null = Wait-KnowriftUi { (Read-KnowriftCheck).text -eq $text } 'continuous typing persisted'
$result.afterContinuous = Read-KnowriftCheck
if (!$field.Current.HasKeyboardFocus -or ($result.afterContinuous.elapsed - $startSample.elapsed) -lt 35000) {
    throw 'Timed input interrupted during the 35 second window'
}
Save-KnowriftScreen '02b-continuous.png'
if (!(Test-KnowriftAnswer $text)) { throw 'Unexpected draft change' }
[System.Windows.Forms.SendKeys]::SendWait('^r')
Start-Sleep -Seconds 2
$null = Wait-KnowriftUi { Test-KnowriftAnswer $text } 'refresh recovery'
$result.refreshed = Read-KnowriftCheck
Save-KnowriftScreen '03-refreshed.png'
$core = @(Get-CimInstance Win32_Process -Filter "Name='java.exe' AND ParentProcessId=$($script:app.Id)" |
    Where-Object { $_.CommandLine.Contains('knowrift-core.jar') -and $_.CommandLine.Contains('--desktop-core') })
if ($core.Count -ne 1) { throw 'Cannot identify the isolated Java core' }
$result.corePid = $core[0].ProcessId
Stop-Process -Id $result.corePid -ErrorAction Stop
$null = Wait-KnowriftUi { Find-KnowriftButton '重试核心' } 'interrupted Java core'
$result.offline = Read-KnowriftCheck
Start-Sleep -Seconds 3
$result.offlineEnd = Read-KnowriftCheck
if ($result.offlineEnd.cp -ne $result.offline.cp) { throw 'Offline clock advanced' }
Save-KnowriftScreen '04-offline.png'
Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '重试核心' } 'retry core')
$null = Wait-KnowriftUi { Test-KnowriftAnswer $text } 'core recovery'
$result.recovered = Read-KnowriftCheck
if ($result.recovered.elapsed - $result.offlineEnd.elapsed -gt 1500) { throw 'Offline duration was charged' }
$null = Wait-KnowriftUi { (Read-KnowriftCheck).elapsed -gt $result.recovered.elapsed } 'resumed clock'
$result.final = Read-KnowriftCheck
if ($result.final.shown -ne 1 -or $result.final.answers -ne 0 -or $result.final.cv -ne $result.initial.cv -or
    $result.final.question -ne $result.initial.question -or $result.final.text -ne $text) { throw 'Unexpected restored position' }
Save-KnowriftScreen '05-recovered.png'
Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '返回项目' } 'leave check')
$saveExit = $null
try { $saveExit = Wait-KnowriftUi { Find-KnowriftButton '保存并退出' } 'end-check confirmation' 4 } catch {}
if ($saveExit) { Invoke-KnowriftButton $saveExit }
$null = Wait-KnowriftUi { Find-KnowriftButton '开始日常检验' } 'returned project'
$exitDeadline = [datetime]::UtcNow.AddSeconds(10)
do {
    $exited = Read-KnowriftCheck
    if ($exited.active_outbox -eq 0 -and $exited.open_attempts -eq 0) { break }
    Start-Sleep -Milliseconds 150
} while ([datetime]::UtcNow -lt $exitDeadline)
if ($exited.active_outbox -ne 0 -or $exited.open_attempts -ne 0) {
    throw 'Background work still active after leaving the check'
}
if ($exited.draft -ne 'SAVED') { throw 'Leaving the check did not close the draft cleanly' }
$result.exited = $exited
Start-Sleep -Milliseconds 1600
if ((Read-KnowriftCheck).cp -ne $result.exited.cp) { throw 'Clock advanced after leaving the check' }
$liveCore = @(Get-CimInstance Win32_Process -Filter "Name='java.exe' AND ParentProcessId=$($script:app.Id)" |
    Where-Object { $_.CommandLine.Contains('knowrift-core.jar') -and $_.CommandLine.Contains('--desktop-core') })
if ($liveCore.Count -ne 1) { throw 'Cannot identify the Java core before exit' }
$result.corePidBeforeExit = $liveCore[0].ProcessId
Stop-KnowriftDesktop
$gone = $false
for ($i = 0; $i -lt 80; $i++) {
    if (!(Get-Process -Id $result.corePidBeforeExit -ErrorAction SilentlyContinue)) { $gone = $true; break }
    Start-Sleep -Milliseconds 100
}
if (!$gone) { throw 'Java core remained after the desktop exited' }
try {
    $lockFile = [IO.File]::Open((Join-Path $workspace 'workspace.lock'), [IO.FileMode]::OpenOrCreate,
        [IO.FileAccess]::ReadWrite, [IO.FileShare]::None)
    $lockFile.Dispose()
} catch { throw 'Workspace lock was not released after exit' }
$result.resources = [ordered]@{
    pid = $result.corePidBeforeExit; exited = $true; lockReleased = $true
    activeOutbox = $exited.active_outbox; openAttempts = $exited.open_attempts; draft = $exited.draft
}
$result.state = 'PASS'
$result.steps += 'Waiting check held stem and clock until material ready, then resumed without a click'
$result.steps += 'Leaving check cancelled work; exit released Java core and workspace lock'
$result.steps += 'UIA native picker, typed text, Ctrl+R, core stop/retry, one receipt and no offline time'
$result.artifacts = @(Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $build 'knowrift.exe'),(Join-Path $build 'knowrift-core.jar'))
Write-Output "PASS M1-01.2 real EXE evidence $root"
