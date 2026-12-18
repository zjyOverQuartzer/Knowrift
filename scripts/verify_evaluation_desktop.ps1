# M1-01.4 two-question real EXE path; dot-sourced by verify_materials_desktop.ps1.
function Find-CheckButton([string]$Name) {
    $label = switch ($Name) {
        'retry-evaluation' { '重试评价'; break }
        'next-question' { '下一题'; break }
        default { $Name }
    }
    Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
        $_.Current.IsEnabled -and $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Button' -and
        ($_.Current.AutomationId -eq $Name -or $_.Current.Name -eq $label -or $_.Current.Name -eq $Name -or
         ($Name -eq 'next-question' -and $_.Current.Name -eq '继续追问'))
    } | Select-Object -First 1
}
function Current-AnswerSnapshot {
    $data = & py.exe -3.12 -B -X utf8 (Join-Path $PSScriptRoot 'verify_evaluation_snapshot.py') counts (Join-Path $workspace 'knowrift.sqlite3')
    if ($LASTEXITCODE -ne 0) { throw 'Evaluation snapshot count query failed.' }
    return ($data | ConvertFrom-Json)
}
function Wait-CheckText([string]$Value,[string]$Label) { $null = Wait-KnowriftUi { Find-KnowriftText $Value } $Label }
function Type-CheckAnswer([string]$Value) {
    $field = Wait-KnowriftUi { Find-KnowriftAnswer } 'answer editor'
    $field.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).SetValue($Value)
}
function Find-KnowriftSummary {
    Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
        $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Edit' -and
        $_.Current.Name -eq '编辑总结'
    } | Select-Object -First 1
}
function Read-KnowriftSummary {
    $field = Find-KnowriftSummary
    if ($field) { $field.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).Current.Value }
}
function Wait-AnswerCount([int]$Count) {
    $null = Wait-KnowriftUi {
        $snapshot = Current-AnswerSnapshot
        $snapshot.counts.answer -eq $Count
    } "accepted answer $Count"
}
function Wait-CheckPhase([string]$Phase,[int]$Answers) {
    $null = Wait-KnowriftUi {
        $check = & py.exe -3.12 -B -X utf8 (Join-Path $PSScriptRoot 'verify_checks.py') read (Join-Path $workspace 'knowrift.sqlite3')
        if ($LASTEXITCODE -ne 0) { throw 'Daily-check state query failed.' }
        $state = $check | ConvertFrom-Json
        $state.phase -eq $Phase -and $state.answers -eq $Answers
    } "daily-check phase $Phase with $Answers accepted answers"
}

$firstAnswer = if ($VerifyHints) { '进程拥有独立的地址空间。' } elseif ($VerifyLocalFeedback) { '进程有地址空间。' } else { '进程各有独立的地址空间。' }
$secondAnswer = if ($VerifyLocalFeedback) { '同一进程内的线程各有独立的地址空间。' } else { '同一进程内的线程共享地址空间。' }
try {
    $null = Wait-KnowriftUi { Find-KnowriftAnswer } 'first question editor'
    Wait-CheckText '第 1 / 2 题' 'first main question progress'
    $null = Wait-KnowriftUi { Find-KnowriftButton '确认提交' } 'first submission enabled'
    $result.steps += 'Entered first synthetic question from the original project and daily check flow.'
    Save-KnowriftScreen '01-first-question.png'
    if ($VerifyHints) {
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-CheckButton '查看提示' } 'request text hint')
        Wait-CheckText '已查看提示，本题计为辅助作答' 'text hint confirmed'
        Save-KnowriftScreen '01a-shown-hint.png'
    }

    Type-CheckAnswer $firstAnswer
    $submit = Wait-KnowriftUi {
        if ((Read-KnowriftCheck).text -eq $firstAnswer -and (Find-KnowriftText '文字已保存')) {
            Find-CheckButton '确认提交'
        }
    } 'first answer persisted and submission enabled'
    Invoke-KnowriftButton $submit
    Wait-AnswerCount 1
    Wait-CheckText '回答已接收' 'first answer accepted'
    Wait-CheckText '评价未完成' 'first evaluation failed and retry is available'
    $snapshot = Current-AnswerSnapshot
    if ($snapshot.counts.answer -ne 1 -or $snapshot.counts.attempt -ne 1 -or $snapshot.counts.evaluation -ne 0) {
        throw 'First answer was not accepted as a single answer before evaluation retry.'
    }
    Save-KnowriftScreen '02-first-answer-failed.png'

    if ($SaveAndHistory) {
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '返回项目' } 'exit after first answer')
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存并退出' } 'save the incomplete session')
        $null = Wait-KnowriftUi { Find-KnowriftButton '历史记录' } 'project after saving the first answer'
        Stop-KnowriftDesktop
        Start-KnowriftDesktop
        $result.resumedProcessId = $script:app.Id
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton $project } 'reopen project after intermediate save')
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '历史记录' } 'open incomplete history')
        if ($VerifySummary) {
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '只读查看' } 'read intermediate savepoint')
            Wait-CheckText $firstAnswer 'original first answer at intermediate savepoint'
            $null = Wait-KnowriftUi {
                $markdown = Read-KnowriftSummary
                if ($markdown -and $markdown.Contains($firstAnswer) -and
                    !$markdown.Contains($secondAnswer)) {
                    $markdown
                } elseif (!$markdown) {
                    $refresh = Find-KnowriftButton '刷新总结状态'
                    if ($refresh) { Invoke-KnowriftButton $refresh }
                }
            } 'intermediate Markdown preserves only the first answer'
            Save-KnowriftScreen '02a-intermediate-savepoint.png'
        }
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '继续此检验' } 'continue from saved first answer')
        $null = Wait-KnowriftUi { Find-CheckButton 'retry-evaluation' } 'retry available on continued answer'
        $result.steps += 'Saved the first accepted answer, restarted the desktop and continued from history.'
    }

    Invoke-KnowriftButton (Wait-KnowriftUi { Find-CheckButton 'retry-evaluation' } 'retry evaluation action')
    $null = Wait-KnowriftUi { Find-KnowriftText '逐要点评价已完成' } 'retried evaluation feedback'
    if ($VerifyHints) { Wait-CheckText '请在追问中不看提示' 'assisted correct answer needs independent verification' }
    elseif ($VerifyLocalFeedback) { Wait-CheckText '回答不完整' 'first answer needs more detail' }
    $snapshot = Current-AnswerSnapshot
    if ($snapshot.counts.retry_receipt -ne 1 -or $snapshot.counts.attempt -ne 2 -or $snapshot.counts.evaluation -ne 1) {
        throw 'Retry did not create exactly one receipt, successor attempt and evaluation.'
    }
    $null = Wait-KnowriftUi { Find-CheckButton 'next-question' } 'manual progression action'
    Save-KnowriftScreen '03-first-evaluation-complete.png'

    if ($VerifyLocalFeedback) {
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-CheckButton 'next-question' } 'enabled progression button')
        Wait-CheckText '请补充：不同进程的地址空间是什么关系？' 'first follow-up question'
        Wait-CheckText '第 1 / 2 题' 'follow-up keeps main question progress'
        Wait-CheckText '本题前面的问答' 'follow-up context'
        Wait-CheckText $firstAnswer 'prior confirmed answer in follow-up'
        $result.steps += 'Follow-up retained its original confirmed answer within question one after resuming.'
        Wait-CheckPhase 'ANSWERING' 1
        Save-KnowriftScreen '03a-first-follow-up.png'
        Type-CheckAnswer '进程各有独立的地址空间。'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-CheckButton '确认提交' } 'first follow-up submission')
        Wait-AnswerCount 2
        Wait-CheckText '要点已覆盖' 'first follow-up covered'
        if ($VerifyHints) { Wait-CheckText '独立作答' 'unassisted follow-up' }
        $null = Wait-KnowriftUi { Find-CheckButton 'next-question' } 'first follow-up progression'
    }
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-CheckButton 'next-question' } 'enabled progression button')
    $null = Wait-KnowriftUi { Find-KnowriftText '同一进程内的线程共享什么？' } 'second question visible'
    Wait-CheckText '第 2 / 2 题' 'second main question progress'
    if (Find-KnowriftText '本题前面的问答') { throw 'The previous main question appeared in the new question.' }
    Wait-CheckPhase 'ANSWERING' $(if ($VerifyLocalFeedback) { 2 } else { 1 })
    $field = Wait-KnowriftUi { Find-KnowriftAnswer } 'second question editor unlocked'
    if ($field.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).Current.IsReadOnly) {
        throw 'Second question editor remained locked by the previous answer receipt.'
    }
    Save-KnowriftScreen '04-second-question.png'

    Type-CheckAnswer $secondAnswer
    $null = Wait-KnowriftUi { (Read-KnowriftCheck).text -eq $secondAnswer } 'second answer draft persisted'
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-CheckButton '确认提交' } 'second answer saved')
    Wait-AnswerCount $(if ($VerifyLocalFeedback) { 3 } else { 2 })
    Wait-CheckText '回答已接收' 'second answer accepted'
    Wait-CheckText '逐要点评价已完成' 'second evaluation feedback'
    if ($VerifyLocalFeedback) { Wait-CheckText '存在关键错误' 'second answer incorrect' }
    if ($VerifyInsights) {
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '学习洞察' } 'open study insights')
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '学习盲点' } 'open blind spots')
        $spot = Wait-KnowriftUi {
            Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
                $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Button' -and
                    $_.Current.Name -like '答错*线程*'
            } | Select-Object -First 1
        } 'current scope incorrect answer'
        Save-KnowriftScreen '04b-blind-spots.png'
        Invoke-KnowriftButton $spot
        Wait-CheckText '评价依据' 'evidence tab loaded'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '打开资料原文' } 'open original from evidence')
        Wait-CheckText '资料原文' 'source reader opened'
        Save-KnowriftScreen '04c-evidence.png'
        $close = Find-KnowriftButton '关闭学习洞察'
        if ($close) { Invoke-KnowriftButton $close }
        $result.steps += 'Found the current-scope incorrect answer in learning insights and opened source evidence.'
    }
    $null = Wait-KnowriftUi { Find-CheckButton 'next-question' } 'final completion action'
    if ($VerifyLocalFeedback) {
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-CheckButton 'next-question' } 'enabled progression button')
        Wait-CheckText '请再判断：同一进程中的线程如何使用地址空间？' 'second follow-up question'
        Wait-CheckPhase 'ANSWERING' 3
        Save-KnowriftScreen '04a-second-follow-up.png'
        Type-CheckAnswer '同一进程内的线程共享地址空间。'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-CheckButton '确认提交' } 'second follow-up submission')
        Wait-AnswerCount 4
        Wait-CheckText '要点已覆盖' 'second follow-up covered'
        $null = Wait-KnowriftUi { Find-CheckButton 'next-question' } 'second follow-up progression'
    }
    $beforeFinalProgress = Current-AnswerSnapshot
    if ($beforeFinalProgress.counts.answer -ne $(if ($VerifyLocalFeedback) { 4 } else { 2 }) -or $beforeFinalProgress.counts.advancement -ne $(if ($VerifyLocalFeedback) { 3 } else { 1 })) {
        throw 'Second answer must be accepted before final completion.'
    }
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-CheckButton 'next-question' } 'enabled progression button')
    $null = Wait-KnowriftUi { Find-KnowriftText '两题检验已完成' } 'both questions finished'
    if (Find-CheckButton 'retry-evaluation') { throw 'Retry appeared after completed second answer.' }
    if (Find-CheckButton 'next-question') { throw 'Progress action remained after the final question.' }
    Save-KnowriftScreen '05-two-questions-complete.png'

    if ($SaveAndHistory) {
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '返回项目' } 'exit completed check')
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存并退出' } 'confirm save')
        $null = Wait-KnowriftUi { Find-KnowriftButton '历史记录' } 'saved project opened'
        Stop-KnowriftDesktop
        Start-KnowriftDesktop
        $result.restartedProcessId = $script:app.Id
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton $project } 'reopen persisted project')
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '历史记录' } 'open history')
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '只读查看' } 'open finished savepoint')
        Wait-CheckText $firstAnswer 'first saved answer after restart'
        Wait-CheckText $secondAnswer 'second saved answer after restart'
        if ($VerifyLocalFeedback) {
            Wait-CheckText '进程各有独立的地址空间。' 'first follow-up after restart'
            Wait-CheckText '同一进程内的线程共享地址空间。' 'second follow-up after restart'
        }
        if ($VerifySummary) {
            $generated = Wait-KnowriftUi {
                $markdown = Read-KnowriftSummary
                if ($markdown -and $markdown.Contains($firstAnswer) -and
                    $markdown.Contains($secondAnswer)) {
                    $markdown
                } elseif (!$markdown) {
                    $refresh = Find-KnowriftButton '刷新总结状态'
                    if ($refresh) { Invoke-KnowriftButton $refresh }
                }
            } 'generated Markdown includes both answers'
            Save-KnowriftScreen '07-generated-summary.png'
            if ($VerifyHints -and (!$generated.Contains('辅助作答') -or !$generated.Contains('独立作答'))) {
                throw 'Missing hint history in summary'
            }
            if ($VerifyLocalFeedback -and ((!$VerifyHints -and !$generated.Contains('回答不完整')) -or !$generated.Contains('存在关键错误'))) {
                throw 'Missing evaluation labels in the final summary'
            }
            $edited = $generated.TrimEnd() + [Environment]::NewLine + [Environment]::NewLine + '演示编辑记录 KN-721'
            (Find-KnowriftSummary).GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).SetValue($edited)
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存总结' } 'save edited Markdown')
            Wait-CheckText '总结已保存在本机' 'summary edit confirmed'
            Save-KnowriftScreen '08-edited-summary.png'
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '返回项目' } 'return from history')
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '历史记录' } 'open history again')
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '只读查看' } 'reopen edited savepoint')
            $null = Wait-KnowriftUi { (Read-KnowriftSummary) -like '*演示编辑记录 KN-721*' } 'edited summary reloaded'
            $result.steps += 'Generated local Markdown with both original answers, saved an edit, and reopened it from history.'
        }
        Save-KnowriftScreen '06-finished-savepoint-history.png'
        $result.steps += 'Saved the completed session, restarted the desktop, and read both original answers from history.'
    }

    Stop-KnowriftDesktop
    $db = Join-Path $workspace 'knowrift.sqlite3'
    $snapshotArgs = @($db, (Join-Path $root 'evaluation-snapshot.json'))
    if ($SaveAndHistory) { $snapshotArgs += '--save-history' }
    if ($VerifyLocalFeedback) { $snapshotArgs += '--local-feedback' }
    if ($VerifyHints) { $snapshotArgs += '--hints' }
    & py.exe -3.12 -B -X utf8 (Join-Path $PSScriptRoot 'verify_evaluation_snapshot.py') @snapshotArgs
    if ($LASTEXITCODE -ne 0) { throw 'Final two-question SQLite verification failed.' }
    $result.snapshot = Get-Content -LiteralPath (Join-Path $root 'evaluation-snapshot.json') -Raw -Encoding UTF8 | ConvertFrom-Json
    if ($VerifySummary) {
        $copies = @(Get-ChildItem -LiteralPath (Join-Path $workspace 'materials') -Filter '*.md' -File |
            Get-FileHash -Algorithm SHA256)
        if ($copies.Count -ne 1 -or $copies[0].Hash -ne $before[0].Hash) {
            throw 'The managed Markdown copy differs from the imported demo sample'
        }
        $result.materialCopy = $copies[0]
        $storedEdits = @(Get-ChildItem -LiteralPath $workspace -Recurse -File -Filter '*.md' | Where-Object {
            (Get-Content -LiteralPath $_.FullName -Raw -Encoding UTF8) -like '*演示编辑记录 KN-721*'
        })
        if ($storedEdits.Count -ne 1) { throw 'Expected one managed Markdown file with the persisted edit' }
        $result.editedMarkdown = Get-FileHash -LiteralPath $storedEdits[0].FullName -Algorithm SHA256
    }
    if ($VerifyLocalFeedback) {
        $result.steps += 'Verified two main answers, one evaluation retry and two corrected follow-ups in order.'
    } else {
        $result.steps += 'Accepted two answers, retried the first evaluation once, advanced manually, and ended after question two.'
    }
    $result.artifacts = @(Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $build 'knowrift.exe'),(Join-Path $build 'knowrift-core.jar'))
    $result.state = 'PASS'
    Write-Output "PASS M1-01.4 two-question real EXE evidence $root"
} catch {
    $result.state = 'FAIL'
    $result.error = $_.ToString()
    if ($script:app -and !$script:app.HasExited) {
        try {
            Save-KnowriftScreen 'evaluation-failure.png'
            Get-KnowriftElements (Get-KnowriftWindow) | ForEach-Object {
                '{0} {1} [{2}]' -f $_.Current.ControlType.ProgrammaticName,$_.Current.Name,$_.Current.AutomationId
            } | Set-Content -LiteralPath (Join-Path $root 'evaluation-failure-uia.txt') -Encoding UTF8
        } catch {}
    }
    throw
}
