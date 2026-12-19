# Dot-sourced by verify_materials_desktop.ps1. Uses a JAR with no network sender.
function Initialize-KnowriftLongFixture {
    $script:fixtureHelper = Join-Path $PSScriptRoot 'verify_long_practice_fixture.py'
    $script:fixtureSample = Join-Path $root '长资料-合成栈与队列.md'
    & python -X utf8 $script:fixtureHelper seed $build $workspace $script:fixtureSample
    if ($LASTEXITCODE) { throw 'Could not prepare offline fixture' }
    $script:sharedLedger = Join-Path $originalLocalAppData 'KnowriftDemo/first-release-cny.jsonl'
    $script:sharedLedgerHash = (Get-FileHash -LiteralPath $script:sharedLedger).Hash
    $env:LOCALAPPDATA = (New-Item -ItemType Directory (Join-Path $root 'isolated-app-data')).FullName
    $env:KNOWRIFT_OFFLINE_MODEL_LOG = Join-Path $root 'offline-model-actions.txt'
    $ledgerDir = (New-Item -ItemType Directory (Join-Path $env:LOCALAPPDATA 'KnowriftDemo')).FullName
    $script:fixtureLedger = Join-Path $ledgerDir 'first-release-cny.jsonl'
    [IO.File]::WriteAllText($script:fixtureLedger, '{"id":"synthetic-opening-hold","reservedMicroCny":4800000}' + "`n", $utf8)

    Add-Type -AssemblyName System.Security.Cryptography.ProtectedData
    $fake = [Security.Cryptography.ProtectedData]::Protect(
        $utf8.GetBytes('knowrift-offline-fixture-key'), $null, [Security.Cryptography.DataProtectionScope]::CurrentUser)
    $dir = (New-Item -ItemType Directory (Join-Path $workspace 'credentials/dialogue') -Force).FullName
    [IO.File]::WriteAllBytes((Join-Path $dir (('ead1' * 8) + '.dpapi')), $fake)
    $result.model = 'OFFLINE FIXTURE'
}

function Open-KnowriftLongPractice {
    Select-KnowriftFile $script:fixtureSample 0
    $check = Wait-KnowriftUi {
        Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
            $_.Current.Name -like '长资料-合成栈与队列.md · *' -and $_.Current.IsEnabled -and
            $_.Current.ControlType.ProgrammaticName -eq 'ControlType.CheckBox'
        } | Select-Object -First 1
    } 'long material ready'
    $check.GetCurrentPattern([Windows.Automation.TogglePattern]::Pattern).Toggle()
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存资料范围' } 'save long scope')
    $radio = Wait-KnowriftUi {
        Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
            $_.Current.Name -like '*DeepSeek 练习*' -and $_.Current.ControlType.ProgrammaticName -eq 'ControlType.RadioButton'
        } | Select-Object -First 1
    } 'offline-backed model practice mode'
    $radio.GetCurrentPattern([Windows.Automation.SelectionItemPattern]::Pattern).Select()
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '开始日常检验' } 'start long practice')
}

function Test-KnowriftLongFixture {
    Open-KnowriftLongPractice
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '确认发送原文并出题' } 'extract stack section and generate question')
    $null = Wait-SyntheticModel { Find-KnowriftText '练习回答' } 'stack question'
    Set-SyntheticAnswer '练习回答' '栈按后进先出的顺序取出元素。'
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '确认发送回答并评价' } 'evaluate stack answer')
    $null = Wait-SyntheticModel { Find-KnowriftText '首答原判 · 回答正确' } 'stack evaluation'
    Save-KnowriftScreen '01-first-evaluation.png'
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存并退出' } 'save first evaluation')
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '继续此检验' } 'open next pending section')
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '确认发送原文并出题' } 'use last hold to extract queue points')
    $null = Wait-KnowriftUi { Find-KnowriftText '已暂停新的模型请求' } 'budget pause'
    if (Find-KnowriftButton '确认发送原文并出题') { throw 'Paid action remained enabled at the limit' }
    $actions = Get-Content -Encoding utf8 -LiteralPath $env:KNOWRIFT_OFFLINE_MODEL_LOG
    if (($actions -join ',') -ne 'EXTRACT_BATCH,QUESTION,EVALUATE,EXTRACT_BATCH' -or (Get-SyntheticBudget) -ne 5000000) {
        throw 'Budget did not stop at the extraction boundary'
    }
    Save-KnowriftScreen '02-budget-paused.png'
    $paused = & python -X utf8 $script:fixtureHelper verify $workspace $script:fixtureSample 2 1 1
    if ($LASTEXITCODE) { throw 'Invalid persisted budget pause state' }
    $result.paused = $paused | ConvertFrom-Json

    Stop-KnowriftDesktop
    Start-KnowriftDesktop
    $result.resumedProcessId = $script:app.Id
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton $project } 'reopen long project')
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '历史记录' } 'open long practice history')
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '继续此检验' } 'restore pending queue')
    $null = Wait-KnowriftUi { Find-KnowriftText '第 2 / 15 题' } 'same pending question after restart'
    $null = Wait-KnowriftUi { Find-KnowriftText '已暂停新的模型请求' } 'pause persisted through restart'
    if ((Get-Content -Encoding utf8 -LiteralPath $env:KNOWRIFT_OFFLINE_MODEL_LOG).Count -ne 4) {
        throw 'Opening history or restarting dispatched to the fixture sender'
    }
    Save-KnowriftScreen '03-resumed-without-budget.png'

    Stop-KnowriftDesktop
    # Release only the artificial opening hold, with the app stopped. Retain all test call rows.
    $fixtureRows = @(Get-Content -Encoding utf8 -LiteralPath $script:fixtureLedger)
    if (($fixtureRows[0] | ConvertFrom-Json).id -ne 'synthetic-opening-hold') { throw 'Expected artificial opening hold' }
    [IO.File]::WriteAllLines($script:fixtureLedger, [string[]]$fixtureRows[1..4], $utf8)
    Start-KnowriftDesktop
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton $project } 'open project after restoring synthetic headroom')
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '历史记录' } 'open long practice history again')
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '继续此检验' } 'return to pending queue')
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '确认发送原文并出题' } 'use saved queue points')
    $null = Wait-SyntheticModel { Find-KnowriftText '练习回答' } 'pending queue point generated'
    Set-SyntheticAnswer '练习回答' '普通队列的元素按先进先出的顺序取出。'
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '确认发送回答并评价' } 'evaluate the queue answer')
    $null = Wait-SyntheticModel { Find-KnowriftText '首答原判 · 回答正确' } 'restored queue evaluation'
    Save-KnowriftScreen '04-resumed-queue-evaluation.png'
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存并退出' } 'save again after resumed evaluation')
    $null = Wait-KnowriftUi { Find-KnowriftText '待续 13 题' } 'history after second save'
    Save-KnowriftScreen '05-history-after-second-save.png'
    $actions = Get-Content -Encoding utf8 -LiteralPath $env:KNOWRIFT_OFFLINE_MODEL_LOG
    if (($actions -join ',') -ne 'EXTRACT_BATCH,QUESTION,EVALUATE,EXTRACT_BATCH,QUESTION,EVALUATE') {
        throw 'Unexpected duplicate extraction or model dispatches'
    }
    Stop-KnowriftDesktop
    $verified = & python -X utf8 $script:fixtureHelper verify $workspace $script:fixtureSample 2 2 2
    if ($LASTEXITCODE) { throw 'Invalid restored database state' }
    $result.restored = $verified | ConvertFrom-Json
    $count = & python -X utf8 -c "import sqlite3,sys; c=sqlite3.connect(sys.argv[1]); print(c.execute('select count(*) from savepoint_record').fetchone()[0]); c.close()" (Join-Path $workspace 'knowrift.sqlite3')
    if ($LASTEXITCODE -or $count -ne 2) { throw 'Expected two independently committed savepoints' }
    $result.committedSavepoints = [int]$count
    if ((Get-FileHash -LiteralPath $script:sharedLedger).Hash -ne $script:sharedLedgerHash) { throw 'Real budget ledger changed' }
    $result.sharedLedgerUnchanged = $true
    $result.senderTasks = $actions
    $result.state = 'PASS'
}

function Initialize-KnowriftApprovedLongSections {
    if ($env:KNOWRIFT_APPROVED_BATCH -ne 'desktop-stack-queue-5cny') { throw 'Approved synthetic source and answers required' }
    $result.reservedBeforeMicroCny = Get-SyntheticBudget
    if ($result.reservedBeforeMicroCny -gt 4700000) { throw 'Less than 0.30 CNY available in the shared ledger' }
    $script:fixtureSample = Join-Path $root '长资料-合成栈与队列.md'
    $script:allowedSections = @(
        "# 栈`n`n栈按后进先出的顺序取出元素。",
        "# 队列`n`n普通队列按先进先出的顺序取出元素。"
    )
    $suffix = 1..20 | ForEach-Object { "## 本地保留练习 $_`n`n请在纸上写出栈的一次入栈和队列的一次入队，再分别对照对应规则核对操作顺序。" }
    [IO.File]::WriteAllText($script:fixtureSample, (($script:allowedSections + @($suffix)) -join "`n`n") + "`n", $utf8)
    $script:workspace = Join-Path ([IO.Path]::GetTempPath()) "Knowrift-ApprovedLong-$run"
    & python -X utf8 (Join-Path $PSScriptRoot 'verify_deepseek_snapshot.py') seed $workspace
    if ($LASTEXITCODE) { throw 'Unable to seed approved DeepSeek profile' }
    $script:fixtureHelper = Join-Path $PSScriptRoot 'verify_long_practice_fixture.py'
    $result.model = 'DeepSeek Flash'
    $result.authorizationScope = 'Only the two previously approved stack and queue excerpts and their corresponding synthetic answers'
}
function Assert-KnowriftApprovedSection ([int]$Index) {
    $null = Wait-KnowriftUi { Find-KnowriftText "第 $($Index+1) / 22 题" } 'one section per initial pending item'
    # This preview displays the full exact source passed to the question generator.
    $visible = Wait-KnowriftUi {
        Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
            $_.Current.Name.Replace("`r`n","`n").Trim() -ceq $script:allowedSections[$Index]
        } | Select-Object -First 1
    } "exact approved source excerpt $Index" 8
}
function Test-KnowriftApprovedLongSections {
    Open-KnowriftLongPractice
    $answers = @('栈中最后放入的元素最先取出，符合后进先出。','普通队列中最先进入的元素最先取出，符合先进先出。')
    foreach ($i in 0,1) {
        Assert-KnowriftApprovedSection $i
        # At most one EXTRACT_BATCH, one QUESTION and one EVALUATE per approved section.
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '确认发送原文并出题' } "approved section $i")
        $null = Wait-SyntheticModel { Find-KnowriftText '练习回答' } 'real model question'
        Set-SyntheticAnswer '练习回答' $answers[$i]
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '确认发送回答并评价' } "approved answer $i")
        $null = Wait-SyntheticModel { Find-KnowriftText '首答原判 · 回答正确' } 'real model evaluation'
        Save-KnowriftScreen "real-section-$($i+1).png"
        if ($i -eq 0) {
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存并退出' } 'save first real evaluation')
            $null = Wait-KnowriftUi { Find-KnowriftButton '继续此检验' } 'history after save'
            Stop-KnowriftDesktop
            Start-KnowriftDesktop
            $result.resumedProcessId = $script:app.Id
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton $project } 'open real model project')
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '历史记录' } 'open real model history')
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '继续此检验' } 'resume second approved section')
        }
    }
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存并退出' } 'save second real evaluation')
    $null = Wait-KnowriftUi { Find-KnowriftText '待续 20 题' } 'unshared long document sections remain pending'
    Save-KnowriftScreen 'real-history-pending.png'
    Stop-KnowriftDesktop
    $snapshot = & python -X utf8 (Join-Path $PSScriptRoot 'verify_deepseek_snapshot.py') verify $workspace $script:fixtureSample 2
    if ($LASTEXITCODE) { throw 'Real model evidence failed validation' }
    $result.validated = $snapshot | ConvertFrom-Json
    $json = & python -X utf8 $script:fixtureHelper verify $workspace $script:fixtureSample 2 2 2
    if ($LASTEXITCODE) { throw 'Real model section and citation validation failed' }
    $result.segmentEvidence = $json | ConvertFrom-Json
    if ((Get-SyntheticBudget) - $result.reservedBeforeMicroCny -ne 300000) { throw 'Unexpected number of real model reservations' }
    $result.state = 'PASS'
}

function Initialize-KnowriftApprovedLongReplay {
    if ($ReplayApprovedLongRun -notmatch '^\d{8}-\d{6}-\d{4}$') { throw 'Invalid approved long run ID' }
    $original = Join-Path ([IO.Path]::GetTempPath()) "Knowrift-ApprovedLong-$ReplayApprovedLongRun"
    $script:project = "合成资料验证 $ReplayApprovedLongRun"
    $script:workspace = Join-Path ([IO.Path]::GetTempPath()) "Knowrift-ApprovedReplay-$run"
    New-Item -ItemType Directory -Path $workspace | Out-Null
    Copy-Item -LiteralPath (Join-Path $original 'knowrift.sqlite3'),(Join-Path $original 'materials') -Destination $workspace -Recurse
    $result.reservedBeforeMicroCny = Get-SyntheticBudget
    $result.replayOf = $ReplayApprovedLongRun
    $result.model = 'Read-only replay of DeepSeek Flash results, no credentials copied'
}
function Test-KnowriftApprovedLongReplay {
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton $project } 'open prior real model project')
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '历史记录' } 'open existing real model history')
    $null = Wait-KnowriftUi { Find-KnowriftText '待续 20 题' } 'two real answers saved, 20 unshared sections pending'
    Save-KnowriftScreen '01-existing-deepseek-history.png'
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '继续此检验' } 'resume existing real model work')
    $null = Wait-KnowriftUi { Find-KnowriftText '第 3 / 22 题' } 'next pending item'
    Save-KnowriftScreen '02-existing-deepseek-resume.png'
    Stop-KnowriftDesktop
    if ((Get-SyntheticBudget) -ne $result.reservedBeforeMicroCny) { throw 'Budget changed during read-only replay' }
    $result.state = 'PASS'
}
