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
    if ($VerifyInsights) {
        Wait-CheckText '本轮进度' 'left practice rail on wide screen'
        Wait-CheckText '当前题' 'current question in rail'
        $null = Wait-KnowriftUi { Find-KnowriftButton '关闭学习洞察' } 'right inspector open by default on wide screen'
    }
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
    if ($SaveAfterEvaluation) {
        $database = Join-Path $workspace 'knowrift.sqlite3'
        function Read-EvaluatedPosition([string]$DraftState) {
            $code = "import sqlite3,sys,json; c=sqlite3.connect(sys.argv[1]); print(c.execute('SELECT position_json FROM draft WHERE state=? ORDER BY rowid DESC LIMIT 1',(sys.argv[2],)).fetchone()[0]); c.close()"
            $position = & py.exe -3.12 -B -X utf8 -c $code $database $DraftState
            if ($LASTEXITCODE) { throw 'Failed to read evaluated position' }
            $position | ConvertFrom-Json
        }
        $beforeSave = Read-EvaluatedPosition 'ACTIVE'
        if (!$beforeSave.adoptedEvaluationId) { throw 'Test did not reach an adopted evaluation' }
        Save-KnowriftScreen '05-before-intermediate-save.png'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '返回项目' } 'leave evaluated second question')
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存并退出' } 'save before next action')
        $null = Wait-KnowriftUi { Find-KnowriftButton '历史记录' } 'project after evaluated save'
        $savedPosition = Read-EvaluatedPosition 'SAVED'
        $counts = (Current-AnswerSnapshot).counts
        if ($counts.savepoint_record -ne 1 -or $counts.op_receipt -ne 1 -or $counts.answer -ne 3 -or
            $savedPosition.questionId -ne $beforeSave.questionId -or
            $savedPosition.adoptedEvaluationId -ne $beforeSave.adoptedEvaluationId) {
            throw 'Intermediate save does not match the evaluated draft.'
        }
        Stop-KnowriftDesktop
        Start-KnowriftDesktop
        $result.resumedProcessId = $script:app.Id
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton $project } 'reopen project after evaluated save')
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '历史记录' } 'open evaluated history')
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '继续此检验' } 'continue the saved evaluation')
        Wait-CheckText '存在关键错误' 'same evaluation after restart'
        Wait-CheckText '第 2 / 2 题' 'same main question after restart'
        $restoredPosition = Read-EvaluatedPosition 'ACTIVE'
        if ($restoredPosition.questionId -ne $beforeSave.questionId -or
            $restoredPosition.answerId -ne $beforeSave.answerId -or
            $restoredPosition.adoptedEvaluationId -ne $beforeSave.adoptedEvaluationId) {
            throw 'The resumed position changed question, answer or adopted evaluation.'
        }
        Save-KnowriftScreen '06-resumed-evaluation.png'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-CheckButton 'next-question' } 'advance the saved answer')
        Wait-CheckText '请再判断：同一进程中的线程如何使用地址空间？' 'follow-up after restarting'
        $code = "import sqlite3,sys; c=sqlite3.connect(sys.argv[1]); print(c.execute('SELECT count(*) FROM advancement WHERE qid=?',(sys.argv[2],)).fetchone()[0]); c.close()"
        $advanceCount = & py.exe -3.12 -B -X utf8 -c $code $database $beforeSave.questionId
        if ($LASTEXITCODE -or $advanceCount -ne 1 -or (Current-AnswerSnapshot).counts.answer -ne 3) {
            throw 'Evaluated answer or progression was duplicated.'
        }
        Save-KnowriftScreen '07-advanced-once.png'
        Stop-KnowriftDesktop
        $result.savedQuestion = $beforeSave.questionId
        $result.steps += 'Saved an evaluated answer before progression, restarted from history, recovered the same question, answer and evaluation, and advanced exactly once.'
        $result.state = 'PASS'
        return
    }
    if ($VerifyGraphRetest) {
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-CheckButton 'next-question' } 'record the second answer and enter its follow-up')
        Wait-CheckText '请再判断：同一进程中的线程如何使用地址空间？' 'thread follow-up'
        Type-CheckAnswer '不会'
        $null = Wait-KnowriftUi { (Read-KnowriftCheck).text -eq '不会' } 'saved decline'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-CheckButton '确认提交' } 'submit the decline')
        Wait-CheckText '逐要点评价已完成' 'decline evaluated'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-CheckButton 'next-question' } 'finish with the blind spot unresolved')
        Wait-CheckText '两题检验已完成' 'first round ended'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '返回项目' } 'leave the active practice')
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存并退出' } 'save the incorrect answer')
        $null = Wait-KnowriftUi { Find-KnowriftButton '历史记录' } 'project after saving'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '待复测' } 'filter graph for unresolved points')
        Wait-CheckText '查看知识点依据 · 线程共享边界 · 待复测' 'the thread point is the visible match'
        if (Find-KnowriftText '查看知识点依据 · 进程地址空间') { throw 'Filter showed a resolved point' }
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '全屏图谱' } 'expand graph')
        $null = Wait-KnowriftUi { Find-KnowriftButton '退出全屏' } 'expanded graph'
        $null = Wait-KnowriftUi {
            $window = Get-KnowriftWindow
            Get-KnowriftElements $window | Where-Object {
                $_.Current.Name -eq '全屏知识图谱' -and
                $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Window' -and
                $_.Current.BoundingRectangle.Width -ge (0.9 * $window.Current.BoundingRectangle.Width)
            } | Select-Object -First 1
        } 'graph dialog covers the window'
        Start-Sleep -Milliseconds 850
        Save-KnowriftScreen '04-graph-fullscreen.png'
        Invoke-KnowriftButton (Find-KnowriftButton '退出全屏')
        Wait-CheckText '查看知识点依据 · 线程共享边界 · 待复测' 'filter remains after exiting fullscreen'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '未检验' } 'filter for untested concepts')
        Wait-CheckText '未找到符合筛选条件的知识点' 'empty state for untested concepts'
        Invoke-KnowriftButton (Wait-KnowriftUi {
            Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
                $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Button' -and $_.Current.Name -like '学习盲点*'
            } | Select-Object -First 1
        } 'open blind spot cards')
        foreach ($label in '我的回答','遗漏或答错的点','资料原句',$secondAnswer,'同一进程的线程共享地址空间。') {
            Wait-CheckText $label "card shows $label"
        }
        Save-KnowriftScreen '05-blind-spot-comparison.png'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '复测这条' } 'start the selected local retest')
        Wait-CheckText '第 1 / 1 题' 'single item retest'
        Wait-CheckText '同一进程中有两个线程，请具体说明它们的地址空间关系。' 'retest question matches the selected thread concept'
        Save-KnowriftScreen '06-single-retest.png'
        $retestAnswer = '同一进程内的线程共享地址空间。'
        Type-CheckAnswer $retestAnswer
        $null = Wait-KnowriftUi { (Read-KnowriftCheck).text -eq $retestAnswer } 'retest draft saved'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-CheckButton '确认提交' } 'submit selected retest')
        Wait-CheckText '要点已覆盖' 'retest result'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-CheckButton 'next-question' } 'finish the single retest')
        Wait-CheckText '单题复测已完成' 'single item complete'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '返回项目' } 'return after retest')
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存并退出' } 'save retest')
        Invoke-KnowriftButton (Wait-KnowriftUi {
            Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
                $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Button' -and $_.Current.Name -like '学习盲点*'
            } | Select-Object -First 1
        } 'reopen cards after retest')
        Wait-CheckText '已纠正' 'card marked as fixed'
        Wait-CheckText $secondAnswer 'original incorrect answer retained'
        Save-KnowriftScreen '07-retest-resolved.png'
        Stop-KnowriftDesktop
        $result.steps += 'Verified status filters and fullscreen, compared original evidence, completed one local retest, and confirmed the original wrong answer was retained.'
        $result.state = 'PASS'
        return
    }
    if ($VerifyInsights) {
        if (!(Find-KnowriftButton '关闭学习洞察')) {
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '学习洞察' } 'open study insights')
        }
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '学习盲点' } 'open blind spots')
        $spot = Wait-KnowriftUi {
            Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
                $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Button' -and
                    $_.Current.Name -eq '查看依据'
            } | Select-Object -First 1
        } 'current scope incorrect answer'
        Save-KnowriftScreen '04b-blind-spots.png'
        Invoke-KnowriftButton $spot
        Wait-CheckText '评价依据' 'evidence tab loaded'
        Invoke-KnowriftButton (Wait-KnowriftUi {
            (Find-KnowriftButton '定位到原文第 5 行') ?? (Find-KnowriftButton '打开资料原文')
        } 'open original from evidence')
        Wait-CheckText '资料原文' 'source reader opened'
        Save-KnowriftScreen '04c-evidence.png'
        Invoke-KnowriftButton (Find-KnowriftButton '关闭原文')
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
        if ($VerifyProjectOutput) {
            $latestOutput = Join-Path $projectOutput '学习总结.md'
            $null = Wait-KnowriftUi { Test-Path -LiteralPath $latestOutput -PathType Leaf } 'automatic Markdown export'
        }
        Stop-KnowriftDesktop
        Start-KnowriftDesktop
        $result.restartedProcessId = $script:app.Id
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton $project } 'reopen persisted project')
        if ($VerifyProjectOutput) {
            $null = Wait-KnowriftUi { Find-KnowriftButton '打开知隙输出' } 'folder binding survives restart'
        }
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
            if ($VerifyProjectOutput) {
                Wait-CheckText '总结已写入项目的「知隙输出」' 'summary edit exported'
                $null = Wait-KnowriftUi { (Get-Content -LiteralPath $latestOutput -Raw -Encoding utf8).Contains('演示编辑记录 KN-721') } 'updated project Markdown'
                $exportFolder = Join-Path $projectOutput '导出'
                $latestHash = (Get-FileHash -LiteralPath $latestOutput).Hash
                $matchingVersion = @(Get-ChildItem -LiteralPath $exportFolder -Filter '*-v2.md' | Where-Object { (Get-FileHash -LiteralPath $_.FullName).Hash -eq $latestHash })
                if ($matchingVersion.Count -ne 1) { throw 'Missing matching version 2 export' }
                $versionOne = $matchingVersion[0].FullName -replace '-v2\.md$', '-v1.md'
                if (!(Test-Path -LiteralPath $versionOne -PathType Leaf)) { throw 'Missing original version of the same savepoint' }
                if ((Get-FileHash -LiteralPath (Join-Path $projectFolder '原有资料.md')).Hash -ne $originalHash) { throw 'Original changed' }
                $result.steps += 'Selected a Windows folder, auto-exported Markdown, retained the binding after restart and wrote the edit without modifying the original.'
            } else {
                Wait-CheckText '总结已保存在本机' 'summary edit confirmed'
            }
            Save-KnowriftScreen '08-edited-summary.png'
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '返回项目' } 'return from history')
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '历史记录' } 'open history again')
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '只读查看' } 'reopen edited savepoint')
            $null = Wait-KnowriftUi { (Read-KnowriftSummary) -like '*演示编辑记录 KN-721*' } 'edited summary reloaded'
            if ($VerifyProjectOutput) {
                $externalText = '合成外部改稿，必须保留'
                [IO.File]::WriteAllText($latestOutput,$externalText,[Text.UTF8Encoding]::new($false))
                $secondEdit = $edited + [Environment]::NewLine + '演示编辑记录 KN-722'
                (Find-KnowriftSummary).GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).SetValue($secondEdit)
                Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存总结' } 'save second edited Markdown')
                Wait-CheckText '已保留你修改的「学习总结.md」' 'external edit preserved'
                if ((Get-Content -LiteralPath $latestOutput -Raw -Encoding utf8) -ne $externalText) { throw 'External edit was overwritten' }
                $versionThree = $matchingVersion[0].FullName -replace '-v2\.md$', '-v3.md'
                if (!(Get-Content -LiteralPath $versionThree -Raw -Encoding utf8).Contains('演示编辑记录 KN-722')) { throw 'Missing version 3 contents' }
                Save-KnowriftScreen '09-preserved-external-summary.png'
                $result.steps += 'Preserved the externally edited latest file and wrote the new in-app edit to version 3.'
            }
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
        $editMarker = if ($VerifyProjectOutput) { '*演示编辑记录 KN-722*' } else { '*演示编辑记录 KN-721*' }
        $storedEdits = @(Get-ChildItem -LiteralPath $workspace -Recurse -File -Filter '*.md' | Where-Object {
            (Get-Content -LiteralPath $_.FullName -Raw -Encoding UTF8) -like $editMarker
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
