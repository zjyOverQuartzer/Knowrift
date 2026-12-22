param()
function Find-M3Material([string]$Name) {
    Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
        $_.Current.Name -like "$Name · *" -and $_.Current.IsEnabled -and
        $_.Current.ControlType.ProgrammaticName -eq 'ControlType.CheckBox'
    } | Select-Object -First 1
}
function Wait-M3Worker([int]$Parent) {
    Wait-KnowriftUi {
        $inventory = @(Get-CimInstance Win32_Process)
        $tree = @($Parent)
        do {
            $next = @($inventory | Where-Object { $_.ParentProcessId -in $tree -and $_.ProcessId -notin $tree })
            $tree += @($next | ForEach-Object ProcessId)
        } while ($next.Count)
        $parser = @($inventory | Where-Object { $_.ProcessId -in $tree -and ($_.Name -like 'mineru-kit*' -or $_.CommandLine -like '*worker.py*input.pdf*') })
        if (@($parser | Where-Object Name -like 'mineru-kit*').Count) { $parser | Select-Object ProcessId,ParentProcessId,Name }
    } 'owned PDF process' 45
}
function Wait-M3Reaped($Processes) {
    $null = Wait-KnowriftUi {
        @($Processes | Where-Object { Get-Process -Id $_.ProcessId -ErrorAction SilentlyContinue }).Count -eq 0
    } 'owned parser processes exited' 45
}
function Read-M3State([string]$Action) {
    $data = & python -X utf8 (Join-Path $PSScriptRoot 'verify_m3_closeout_snapshot.py') $Action $workspace
    if ($LASTEXITCODE) { throw "Snapshot failed at $Action" }
    $data | ConvertFrom-Json
}
function Search-M3([string]$Query,[string]$Expected,[int]$ScopeVersion) {
    $input = Wait-KnowriftUi {
        Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
            $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Edit' -and
            $_.Current.Name -match '检索词|输入要查找的概念'
        } | Select-Object -First 1
    } 'search field'
    Select-KnowriftSearchMode '混合检索'
    $input.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).SetValue($Query)
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '搜索' } 'search action')
    $null = Wait-KnowriftUi {
        if ((Find-KnowriftButton '搜索') -and (Find-KnowriftText "混合检索 · BM25 + BGE-M3 · 结果绑定范围版本 $ScopeVersion")) {
            Find-KnowriftText "$Expected · 第"
        }
    } "hybrid result for $Expected" 180
    $citation = Wait-KnowriftUi {
        $hit = Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
            $_.Current.ControlType.ProgrammaticName -eq 'ControlType.ListItem' -and $_.Current.Name.StartsWith("$Expected · 第")
        } | Select-Object -First 1
        if ($hit) {
            Get-KnowriftElements $hit | Where-Object { $_.Current.Name -eq '回看原文位置' -and $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Button' } | Select-Object -First 1
        }
    } 'citation in matching result'
    Invoke-KnowriftButton $citation
    $null = Wait-KnowriftUi { Find-KnowriftText "原文 · $Expected" } "source matches $Expected"
    $result.steps += "Located the original in $Expected for $Query."
}

$names = '分数与加法.md','团队讨论.md','D03.pdf','D04.docx'
$multi = ($names | ForEach-Object { '"' + (Join-Path $build $_) + '"' }) -join ' '
Select-KnowriftFile $multi 0
foreach ($file in $names) {
    $box = Wait-KnowriftUi { Find-M3Material $file } "ready $file" 240
    $box.GetCurrentPattern([Windows.Automation.TogglePattern]::Pattern).Toggle()
}
Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存资料范围' } 'save multi-subject scope')
$null = Wait-KnowriftUi { Find-KnowriftText '范围版本 1 · 已选 4 份资料' } 'four-document scope'
Search-M3 '同分母' '分数与加法.md' 1
Search-M3 '不同时区' '团队讨论.md' 1
Search-M3 '幼苗' 'D04.docx' 1
Save-KnowriftScreen '01-integrated-retrieval.png'
$result.steps += 'Native multi-select, Markdown/PDF/Word, hybrid retrieval and original citations across math, teamwork and plant observation.'

$graph = Wait-KnowriftUi { Find-KnowriftButton '知识图谱与学习顺序 · 4 个资料主题' } 'four graph topics'
$pattern = $null
if ($graph.TryGetCurrentPattern([Windows.Automation.ExpandCollapsePattern]::Pattern,[ref]$pattern)) {
    $pattern.Expand()
} else {
    Invoke-KnowriftButton $graph
}
$importance = Wait-KnowriftUi {
    Get-KnowriftElements (Get-KnowriftWindow) | Where-Object { $_.Current.Name -eq '重要度' -and $_.Current.IsEnabled } | Select-Object -First 1
} 'topic importance'
$importance.GetCurrentPattern([Windows.Automation.ValuePattern]::Pattern).SetValue('5')
Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存主题' } 'update graph topic')
$null = Wait-KnowriftUi { Find-KnowriftText '范围版本 2 · 已选 4 份资料' } 'updated graph scope'
Save-KnowriftScreen '02-graph-edit.png'
$result.indexBefore = Read-M3State 'inject'
Search-M3 '同分母' '分数与加法.md' 2
$result.indexAfter = Read-M3State 'check-index'
$result.steps += 'Moved the selected vector index to an incompatible synthetic release in the isolated database and recovered the prior same-release manifest under real BGE-M3 search.'

Select-KnowriftFile (Join-Path $build 'D02.pdf') 0
Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '查看处理进度 · D02.pdf' } 'open parse progress')
$owned = @(Wait-M3Worker $script:app.Id)
$null = Wait-KnowriftUi { Find-KnowriftText '正在解析' } 'running parser status'
Save-KnowriftScreen '03-parser-processing.png'
Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '取消解析' } 'cancel running PDF')
$null = Wait-KnowriftUi { Find-KnowriftText '已取消解析' } 'cancel confirmed'
Wait-M3Reaped $owned
$result.cancelledProcesses = $owned
$result.cancelled = Read-M3State 'check-cancel'
Save-KnowriftScreen '04-parser-cancelled.png'
Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '关闭详情' } 'close cancelled detail')

Select-KnowriftFile (Join-Path $build 'D02.pdf') 0
$owned = @(Wait-M3Worker $script:app.Id)
$core = Get-CimInstance Win32_Process -Filter "ParentProcessId=$($script:app.Id)" |
    Where-Object { $_.Name -eq 'java.exe' -and $_.CommandLine -like '*knowrift-core.jar*' } | Select-Object -First 1
if (!$core) { throw 'Could not identify the isolated app Java process' }
$result.crashedCore = $core.ProcessId
Stop-Process -Id $core.ProcessId -Force
Wait-M3Reaped $owned
$result.reapedAfterCrash = $owned
Stop-KnowriftDesktop
Start-KnowriftDesktop
$result.restartedDesktop = $script:app.Id
Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton $project } 'open recovered project')
$script:m3NextRefresh = [datetime]::MinValue
$null = Wait-KnowriftUi {
    $ready = Find-M3Material 'D02.pdf'
    if ($ready) { return $ready }
    if ([datetime]::UtcNow -ge $script:m3NextRefresh) {
        $refresh = Find-KnowriftButton '刷新项目'
        if ($refresh) { Invoke-KnowriftButton $refresh }
        $script:m3NextRefresh = [datetime]::UtcNow.AddSeconds(3)
    }
} 'recovered PDF task completed after project refresh' 240
$result.recovery = Read-M3State 'check-recovery'
Save-KnowriftScreen '05-recovered-parser.png'
Stop-KnowriftDesktop
$result.state = 'PASS'
