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
        $queryField.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).SetValue('地址空间')
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '搜索' } 'search submit')
        $null = Wait-KnowriftUi { Find-KnowriftText '结果绑定范围版本' } 'search response' 310
        $result.hybrid = if (Find-KnowriftText '仅关键词检索') { 'KEYWORD_ONLY' } elseif (Find-KnowriftText 'BM25 + BGE-M3') { 'HYBRID' } else { 'UNKNOWN' }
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
Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '开始日常检验' } 'start check')
$field = Wait-KnowriftUi { Find-KnowriftAnswer } 'visible question and editor'
$null = Wait-KnowriftUi { Find-KnowriftText '线程共享边界' } 'two-item checklist'
$null = Wait-KnowriftUi { Find-KnowriftText '不同进程如何隔离各自的地址空间' } 'first question'
$null = Wait-KnowriftUi { (Read-KnowriftCheck).elapsed -gt 0 } 'first timed checkpoint'
$result.initial = Read-KnowriftCheck
Save-KnowriftScreen '01-check.png'
$text = '这是合成草稿 KN-721'
$field.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).SetValue($text)
$null = Wait-KnowriftUi { (Read-KnowriftCheck).text -eq $text } 'persisted text'
$result.typed = Read-KnowriftCheck
Save-KnowriftScreen '02-typed.png'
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
$result.exited = Read-KnowriftCheck
Start-Sleep -Milliseconds 1600
if ((Read-KnowriftCheck).cp -ne $result.exited.cp) { throw 'Clock advanced after leaving the check' }
Stop-KnowriftDesktop
$result.state = 'PASS'
$result.steps += 'UIA native picker, typed text, Ctrl+R, core stop/retry, one receipt and no offline time'
$result.artifacts = @(Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $build 'knowrift.exe'),(Join-Path $build 'knowrift-core.jar'))
Write-Output "PASS M1-01.2 real EXE evidence $root"
