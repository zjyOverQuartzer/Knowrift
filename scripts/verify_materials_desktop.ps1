[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$BuildDirectory,
    [Parameter(Mandatory)][string]$EvidenceDirectory,
    [switch]$DailyCheck,
    [switch]$EvaluationRun,
    [switch]$SaveAndHistory,
    [switch]$VerifySummary,
    [switch]$VerifyProjectOutput,
    [switch]$VerifyFileDetails,
    [switch]$VerifyMarkdownRendering,
    [switch]$VerifySearchModes,
    [switch]$VerifyExternalDocuments,
    [switch]$VerifyM3Closeout,
    [switch]$VerifyMarkdownImages,
    [switch]$VerifyEvidenceFormats,
    [switch]$VerifyWorkspace,
    [switch]$VerifySidebar,
    [switch]$VerifyDeepSeekSynthetic,
    [switch]$VerifySemanticPractice,
    [switch]$VerifyJdbcExcerpt,
    [switch]$VerifyLongPracticeFixture,
    [switch]$VerifyLongPracticeApprovedSections,
    [string]$ReplayApprovedLongRun,
    [string]$ResumeSyntheticRun,
    [switch]$VerifyCompletedSynthetic,
    [string]$VerifyKnowledgeMap,
    [switch]$VerifyEvidenceDuringPractice,
    [switch]$VerifyInsights,
    [switch]$VerifyGraphRetest,
    [switch]$VerifyLocalFeedback,
    [switch]$SaveAfterEvaluation,
    [switch]$VerifyHints,
    [switch]$VerifyHybrid,
    [switch]$ExpectKeywordOnly,
    [string]$SyntheticMarkdown,
    [switch]$VerifyReconciliation,
    [switch]$SubmitAnswer
)
$OutputEncoding = [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes,System.Drawing,System.Windows.Forms
Add-Type @'
using System;
using System.Text;
using System.Runtime.InteropServices;
public static class KnowriftPickerAutomation {
    [DllImport("user32.dll")] public static extern bool PrintWindow(IntPtr hwnd, IntPtr dc, uint flags);
    [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr hwnd, [Out] int[] rect);
    [DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr hwnd, IntPtr after, int x, int y, int width, int height, uint flags);
    [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr hwnd);
    [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr hwnd, int command);
    private delegate bool ChildCallback(IntPtr hwnd, IntPtr data);
    [DllImport("user32.dll")] private static extern bool EnumChildWindows(IntPtr dialog, ChildCallback callback, IntPtr data);
    [DllImport("user32.dll", CharSet=CharSet.Unicode)] private static extern int GetClassName(IntPtr hwnd, StringBuilder name, int length);
    [DllImport("user32.dll")] private static extern int GetDlgCtrlID(IntPtr hwnd);
    [DllImport("user32.dll")] private static extern bool IsWindowVisible(IntPtr hwnd);
    [DllImport("user32.dll", CharSet=CharSet.Unicode)] private static extern IntPtr SendMessage(IntPtr hwnd, uint msg, IntPtr arg, string text);
    [DllImport("user32.dll", CharSet=CharSet.Unicode)] private static extern bool PostMessage(IntPtr hwnd, uint msg, IntPtr arg, IntPtr data);
    public static bool Submit(IntPtr dialog, string path) {
        IntPtr edit = IntPtr.Zero;
        IntPtr button = IntPtr.Zero;
        EnumChildWindows(dialog, (hwnd, data) => {
            if (!IsWindowVisible(hwnd)) return true;
            StringBuilder cls = new StringBuilder(128);
            GetClassName(hwnd, cls, cls.Capacity);
            if (cls.ToString() == "Edit" && (GetDlgCtrlID(hwnd) == 1148 || edit == IntPtr.Zero)) edit = hwnd;
            if (cls.ToString() == "Button" && GetDlgCtrlID(hwnd) == 1) button = hwnd;
            return true;
        }, IntPtr.Zero);
        return edit != IntPtr.Zero && button != IntPtr.Zero
            && SendMessage(edit, 0x000C, IntPtr.Zero, path) != IntPtr.Zero
            && PostMessage(button, 0x00F5, IntPtr.Zero, IntPtr.Zero);
    }
}
'@
$build = (Resolve-Path -LiteralPath $BuildDirectory).Path
foreach ($name in 'knowrift.exe','knowrift-core.jar','dev-java.txt') {
    if (!(Test-Path -LiteralPath (Join-Path $build $name) -PathType Leaf)) { throw "Missing $name" }
}
$run = [DateTime]::Now.ToString('yyyyMMdd-HHmmss-ffff')
$root = (New-Item -ItemType Directory -Path (Join-Path $EvidenceDirectory $run)).FullName
$workspace = Join-Path $root '隔离工作区'
$first = Join-Path (New-Item -ItemType Directory -Path (Join-Path $root 'source-a')).FullName '同名资料.md'
$second = Join-Path (New-Item -ItemType Directory -Path (Join-Path $root 'source-b')).FullName '同名资料.md'
$utf8 = [Text.UTF8Encoding]::new($false)
[IO.File]::WriteAllLines($first, [string[]]@('# Alpha','','## 证据定位','ALPHA-ONLY-314','# 长行', ('x' * 26000 + 'PAGE-END-705')), $utf8)
[IO.File]::WriteAllLines($second, [string[]]@('# Beta','BETA-ONLY-926','![remote](https://example.invalid/untouched.png)'), $utf8)
if ($VerifySearchModes) {
    [IO.File]::WriteAllLines($first,[string[]]@('# JDBC','数据库连接池可复用数据库连接。','## 查询','PreparedStatement 用于执行参数化查询。'),$utf8)
}
$originalFixture = $env:KNOWRIFT_DEV_CHECK_FIXTURE
$originalFaults = $env:KNOWRIFT_DEV_ANSWER_FAULTS
$originalEvaluationFaults = $env:KNOWRIFT_DEV_EVALUATION_FAULTS
if ($VerifyProjectOutput) { $VerifySummary = $true; $SaveAndHistory = $true }
if ($VerifyHints) { $VerifyLocalFeedback = $true; $VerifySummary = $true; $SaveAndHistory = $true }
if ($VerifyGraphRetest) { $VerifyLocalFeedback = $true; $EvaluationRun = $true }
if ($SaveAfterEvaluation) { $EvaluationRun = $true; $VerifyLocalFeedback = $true }
if ($SaveAndHistory) { $EvaluationRun = $true }
if ($VerifySummary -and !$SaveAndHistory) { throw 'VerifySummary requires SaveAndHistory' }
if ($EvaluationRun) { $SubmitAnswer = $true }
if ($SubmitAnswer -or $EvaluationRun -or $VerifyEvidenceDuringPractice) { $DailyCheck = $true }
if ($DailyCheck) {
    if ($SyntheticMarkdown) {
        Copy-Item -LiteralPath $SyntheticMarkdown -Destination $first
    } else {
        [IO.File]::WriteAllLines($first, [string[]]@('# 知隙检验夹具','','进程拥有独立的地址空间。','','同一进程的线程共享地址空间。'), $utf8)
    }
}
$before = @(Get-FileHash -Algorithm SHA256 -LiteralPath $first,$second)
$originalWorkspace = $env:KNOWRIFT_DEV_WORKSPACE
$project = "合成资料验证 $run"
if ($VerifySidebar) { $project = "侧栏长名称验证 $run " + ('学习资料' * 12) }
$result = [ordered]@{ runId = $run; buildRunId = (Split-Path -Leaf $build); sample = 'synthetic'; steps = @() }
$script:app = $null

function Get-SyntheticBudget {
    $rows = @(Get-Content -LiteralPath "$env:LOCALAPPDATA/KnowriftDemo/first-release-cny.jsonl" -Encoding utf8 |
        ForEach-Object { ConvertFrom-Json $_ })
    [long](($rows | Measure-Object -Property reservedMicroCny -Sum).Sum)
}

function Wait-SyntheticModel ([scriptblock]$Check, [string]$Label) {
    Wait-KnowriftUi {
        $failure = Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
            $_.Current.Name -match '拒绝鉴权|账户余额不足|DeepSeek 拒绝了|DeepSeek 限制|等待 DeepSeek 响应超时|无法连接 DeepSeek|未通过格式|未能应用|未能确认结果|本步没有完成|剩余预算不足|已跳过一条未通过检查|设为当前，然后重试'
        } | Select-Object -First 1
        if ($failure) { throw $failure.Current.Name }
        & $Check
    } $Label 145
}

function Set-SyntheticAnswer ([string]$Field, [string]$Answer) {
    $input = Wait-KnowriftUi {
        Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
            $_.Current.Name -eq $Field -and $_.Current.IsEnabled -and
            $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Edit'
        } | Select-Object -First 1
    } $Field
    $input.GetCurrentPattern([Windows.Automation.ValuePattern]::Pattern).SetValue($Answer)
}

function Get-KnowriftElements ($Element) {
    if ($Element) {
        $Element.FindAll([System.Windows.Automation.TreeScope]::Descendants,
            [System.Windows.Automation.Condition]::TrueCondition)
    }
}
function Get-KnowriftWindow {
    $script:app.Refresh()
    if (!$script:app.HasExited -and $script:app.MainWindowHandle -ne [IntPtr]::Zero) {
        [System.Windows.Automation.AutomationElement]::FromHandle($script:app.MainWindowHandle)
    }
}
function Wait-KnowriftUi ([scriptblock]$Find, [string]$Label, [int]$Seconds = 22) {
    $until = [datetime]::UtcNow.AddSeconds($Seconds)
    do {
        try {
            $value = & $Find
            if ($value) { return $value }
        } catch [System.Windows.Automation.ElementNotAvailableException] {}
        Start-Sleep -Milliseconds 150
    } while ([datetime]::UtcNow -lt $until)
    throw "Timed out waiting for $Label"
}
function Find-KnowriftButton ([string]$Name) {
    Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
        $pattern = $null
        ($_.Current.Name -eq $Name -or ($Name -eq '学习盲点' -and $_.Current.Name.StartsWith('学习盲点'))) -and $_.Current.IsEnabled -and
        $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Button' -and
        ($_.TryGetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern, [ref]$pattern) -or
         $_.TryGetCurrentPattern([System.Windows.Automation.TogglePattern]::Pattern, [ref]$pattern) -or
         $_.TryGetCurrentPattern([System.Windows.Automation.ExpandCollapsePattern]::Pattern, [ref]$pattern))
    } | Select-Object -First 1
}
function Invoke-KnowriftButton ($Button) {
    $pattern = $null
    if ($Button.TryGetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern, [ref]$pattern)) {
        $pattern.Invoke()
    } elseif ($Button.TryGetCurrentPattern([System.Windows.Automation.ExpandCollapsePattern]::Pattern, [ref]$pattern)) {
        if ($pattern.Current.ExpandCollapseState -eq [System.Windows.Automation.ExpandCollapseState]::Expanded) {
            $pattern.Collapse()
        } else { $pattern.Expand() }
    } else {
        $Button.GetCurrentPattern([System.Windows.Automation.TogglePattern]::Pattern).Toggle()
    }
}
function Find-KnowriftText ([string]$Text) {
    Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
        ([string]$_.Current.Name).Contains($Text)
    } | Select-Object -First 1
}
function Save-KnowriftScreen ([string]$File, [IntPtr]$Window = $script:app.MainWindowHandle) {
    $bounds = [int[]]::new(4)
    if (![KnowriftPickerAutomation]::GetWindowRect($Window, $bounds)) { throw 'No window bounds' }
    $bitmap = [Drawing.Bitmap]::new(($bounds[2]-$bounds[0]), ($bounds[3]-$bounds[1]))
    $graphics = [Drawing.Graphics]::FromImage($bitmap)
    try {
        $dc = $graphics.GetHdc()
        try {
            if (![KnowriftPickerAutomation]::PrintWindow($Window, $dc, 2)) {
                throw 'Unable to capture the Knowrift window'
            }
        } finally { $graphics.ReleaseHdc($dc) }
        $bitmap.Save((Join-Path $root $File), [Drawing.Imaging.ImageFormat]::Png)
    } catch {
        if (!$VerifyReconciliation -and !$EvaluationRun) { throw }
        # Some remote sessions expose UI Automation but no screen device context.
        Get-KnowriftElements (Get-KnowriftWindow) | ForEach-Object {
            '{0} {1} [{2}]' -f $_.Current.ControlType.ProgrammaticName,$_.Current.Name,$_.Current.AutomationId
        } | Set-Content -LiteralPath (Join-Path $root "$File.uia.txt") -Encoding UTF8
    } finally { $graphics.Dispose(); $bitmap.Dispose() }
}
function Start-KnowriftDesktop {
    $script:app = Start-Process -FilePath (Join-Path $build 'knowrift.exe') -PassThru
    $null = Wait-KnowriftUi { Get-KnowriftWindow } 'window'
    [void][KnowriftPickerAutomation]::ShowWindow($script:app.MainWindowHandle, 3)
    $null = Wait-KnowriftUi { Find-KnowriftText '已就绪' } 'ready Java core' 45
    if (!(Test-Path -LiteralPath (Join-Path $workspace 'knowrift.sqlite3'))) { throw 'Isolated database absent' }
}
function Stop-KnowriftDesktop {
    if (!$script:app.CloseMainWindow() -or !$script:app.WaitForExit(15000) -or $script:app.ExitCode -ne 0) {
        throw 'Desktop did not stop normally'
    }
    $script:app.Dispose()
    $script:app = $null
}
function Get-KnowriftReadyMaterials {
    Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
        $_.Current.Name -like '同名资料.md · *' -and $_.Current.IsEnabled -and
        $_.Current.ControlType.ProgrammaticName -eq 'ControlType.CheckBox'
    }
}
function Select-KnowriftFile ([string]$File, [int]$Count) {
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '选择学习资料（可多选）' } 'import command')
    $dialog = Wait-KnowriftUi {
        Get-KnowriftElements ([System.Windows.Automation.AutomationElement]::RootElement) | Where-Object {
            $_.Current.ProcessId -eq $script:app.Id -and $_.Current.Name -eq '选择学习资料' -and
            $_.Current.ClassName -eq '#32770'
        } | Select-Object -First 1
    } 'native file picker'
    if ($Count -eq 1) { Save-KnowriftScreen '00-native-file-picker.png' ([IntPtr]$dialog.Current.NativeWindowHandle) }
    # The native dialog exposes its controls as generic panes to UI Automation.
    if (![KnowriftPickerAutomation]::Submit([IntPtr]$dialog.Current.NativeWindowHandle, $File)) {
        throw 'Unable to submit the filename through native dialog controls'
    }
    if ($Count -eq 0) { return }
    $null = Wait-KnowriftUi {
        (Find-KnowriftButton '选择学习资料（可多选）') -and (@(Get-KnowriftReadyMaterials).Count -eq $Count)
    } "publication of sample $Count"
}
function Confirm-KnowriftOriginal ([string]$Image) {
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '查看原文' } 'open original')
    $null = Wait-KnowriftUi { Find-KnowriftText 'ALPHA-ONLY-314' } 'original text'
    $null = Wait-KnowriftUi { Find-KnowriftText 'Alpha / 证据定位 · 第 3–4 行' } 'heading and line range'
    if ($VerifyMarkdownRendering) {
        $null = Wait-KnowriftUi {
            Get-KnowriftElements (Get-KnowriftWindow) | Where-Object { $_.Current.Name -eq '证据定位' } | Select-Object -First 1
        } 'rendered Markdown heading'
        if (Find-KnowriftText '## 证据定位') { throw 'Raw Markdown heading found in the reader' }
    }
    if (Find-KnowriftText 'BETA-ONLY-926') { throw 'B appeared in A original' }
    Save-KnowriftScreen $Image
}

function Select-KnowriftSearchMode ([string]$Name) {
    $radio = Wait-KnowriftUi {
        Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
            $_.Current.ControlType.ProgrammaticName -eq 'ControlType.RadioButton' -and $_.Current.Name -eq $Name
        } | Select-Object -First 1
    } "search mode $Name"
    $radio.GetCurrentPattern([Windows.Automation.SelectionItemPattern]::Pattern).Select()
}

function Test-KnowriftSearchModes {
    $field = Wait-KnowriftUi {
        Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
            $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Edit' -and $_.Current.Name -eq '检索词'
        } | Select-Object -First 1
    } 'query field'
    $field.GetCurrentPattern([Windows.Automation.ValuePattern]::Pattern).SetValue('数据库')
    $modes = [ordered]@{'关键词检索'='BM25';'混合检索'='BM25 + BGE-M3';'语义检索'='BGE-M3'}
    foreach ($mode in $modes.Keys) {
        if ($mode -ne '关键词检索') { Select-KnowriftSearchMode $mode }
        $timer = [Diagnostics.Stopwatch]::StartNew()
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '搜索' } "submit $mode")
        $null = Wait-KnowriftUi { Find-KnowriftText "$mode · $($modes[$mode]) · 结果绑定范围版本 1" } "$mode results" 180
        $timer.Stop()
        $null = Wait-KnowriftUi { Find-KnowriftButton '回看原文位置' } "$mode result citation"
        $result.steps += @{ mode=$mode; elapsedMs=$timer.ElapsedMilliseconds }
        Save-KnowriftScreen "search-$($result.steps.Count).png"
    }
    Select-KnowriftSearchMode '关键词检索'
    $field = Wait-KnowriftUi {
        Get-KnowriftElements (Get-KnowriftWindow) | Where-Object { $_.Current.Name -eq '检索词' -and $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Edit' } | Select-Object -First 1
    } 'query field'
    $field.GetCurrentPattern([Windows.Automation.ValuePattern]::Pattern).SetValue('PreparedStatement')
    $timer = [Diagnostics.Stopwatch]::StartNew()
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '搜索' } 'second keyword search')
    $null = Wait-KnowriftUi { Find-KnowriftText '关键词检索 · BM25 · 结果绑定范围版本 1' } 'second keyword results'
    $timer.Stop()
    $null = Wait-KnowriftUi { Find-KnowriftButton '回看原文位置' } 'second keyword citation'
    $result.steps += @{mode='关键词检索'; query='PreparedStatement'; elapsedMs=$timer.ElapsedMilliseconds}
}

$originalLocalAppData = $env:LOCALAPPDATA
$originalOfflineModelLog = $env:KNOWRIFT_OFFLINE_MODEL_LOG
try {
    if ($VerifyJdbcExcerpt -and (!$VerifySemanticPractice -or $env:KNOWRIFT_APPROVED_BATCH -ne 'desktop-jdbc-pool-excerpt-5cny')) {
        throw 'JDBC excerpt requires its own approved semantic run'
    }
    if ($VerifySemanticPractice -and (!$VerifyDeepSeekSynthetic -or ($ResumeSyntheticRun -and !$VerifyJdbcExcerpt))) { throw 'Semantic verification requires a fresh synthetic run' }
    if ($ReplayApprovedLongRun) {
        if ($VerifyLongPracticeApprovedSections -or $VerifyDeepSeekSynthetic -or $DailyCheck -or $VerifyLongPracticeFixture) { throw 'Use an isolated read-only replay' }
        . (Join-Path $PSScriptRoot 'verify_long_practice_desktop.ps1')
        Initialize-KnowriftApprovedLongReplay
    }
    if ($VerifyLongPracticeApprovedSections) {
        if ($VerifyDeepSeekSynthetic -or $DailyCheck -or $VerifyLongPracticeFixture) { throw 'Use an isolated approved-sections run' }
        . (Join-Path $PSScriptRoot 'verify_long_practice_desktop.ps1')
        Initialize-KnowriftApprovedLongSections
    }
    if ($VerifyLongPracticeFixture) {
        if ($VerifyDeepSeekSynthetic -or $DailyCheck) { throw 'Offline model fixture requires its own isolated run' }
        . (Join-Path $PSScriptRoot 'verify_long_practice_desktop.ps1')
        Initialize-KnowriftLongFixture
    }
    if ($VerifyKnowledgeMap) {
        if ($VerifyKnowledgeMap -notmatch '^\d{8}-\d{6}-\d{4}$') { throw 'Invalid synthetic run ID' }
        $saved = Join-Path ([IO.Path]::GetTempPath()) "Knowrift-DeepSeekSynthetic-$VerifyKnowledgeMap"
        $project = "合成资料验证 $VerifyKnowledgeMap"
        $null = New-Item -ItemType Directory -Path $workspace
        Copy-Item -LiteralPath (Join-Path $saved 'knowrift.sqlite3'),(Join-Path $saved 'materials') -Destination $workspace -Recurse
        $result.reservedBeforeMicroCny = Get-SyntheticBudget
    }
    if ($VerifyDeepSeekSynthetic) {
        if (!$VerifyJdbcExcerpt -and $env:KNOWRIFT_APPROVED_BATCH -ne 'desktop-stack-queue-5cny') { throw 'Paid synthetic run requires explicit authorization' }
        $result.reservedBeforeMicroCny = Get-SyntheticBudget
        if (!$VerifyCompletedSynthetic -and $result.reservedBeforeMicroCny -gt 4600000) { throw 'Remaining shared budget is less than 0.40 CNY' }
        if ($VerifyCompletedSynthetic -and !$ResumeSyntheticRun) { throw 'Completed run ID required' }
        $workspace = Join-Path ([IO.Path]::GetTempPath()) "Knowrift-DeepSeekSynthetic-$run"
        if ($VerifyJdbcExcerpt) {
            $note = 'D:/AMarkdown/myNotes/javaS/jdbc/jdbc.md'
            $noteLines = Get-Content -LiteralPath $note -Encoding UTF8
            if ($noteLines[104] -cne '## 数据库连接池简介' -or $noteLines[118] -notlike '连接池是在一开始*') { throw 'Approved source section changed' }
            $excerpt = @(($noteLines[104..118]) | Where-Object { $_ -notmatch '^\s*(?:!\[|<img)' })
            if ($excerpt -match '(?i)jdbc:|password|passwd|token|密钥|密码|!\[|<img|https?://') { throw 'Unexpected content in approved excerpt' }
            $sample = Join-Path $root '数据库连接池简介.md'
            [IO.File]::WriteAllLines($sample,[string[]]$excerpt,$utf8)
            $result.sample = 'JDBC note excerpt, original lines 105-119, image omitted'
            $result.sampleSha256 = (Get-FileHash -LiteralPath $sample).Hash
            $project = "JDBC 正文验收 $run"
        } else {
            $sample = Join-Path $root '合成栈与队列.md'
            [IO.File]::WriteAllText($sample, "# 栈`n`n栈按后进先出的顺序取出元素。`n`n# 队列`n`n普通队列按先进先出的顺序取出元素。`n", $utf8)
        }
        $snapshotScript = Join-Path $PSScriptRoot 'verify_deepseek_snapshot.py'
        if ($ResumeSyntheticRun) {
            if ($ResumeSyntheticRun -notmatch '^\d{8}-\d{6}-\d{4}$') { throw 'Invalid synthetic run ID' }
            $workspace = Join-Path ([IO.Path]::GetTempPath()) "Knowrift-DeepSeekSynthetic-$ResumeSyntheticRun"
            $project = if ($VerifyJdbcExcerpt) { "JDBC 正文验收 $ResumeSyntheticRun" } else { "合成资料验证 $ResumeSyntheticRun" }
        } else {
            python -X utf8 $snapshotScript seed $workspace
            if ($LASTEXITCODE) { throw 'Could not seed isolated workspace' }
        }
    }
    $env:KNOWRIFT_DEV_WORKSPACE = $workspace
    if ($SyntheticMarkdown) { $result.sampleSha256 = $before[0].Hash }
    if ($DailyCheck) { $env:KNOWRIFT_DEV_CHECK_FIXTURE = '1' }
    if ($SubmitAnswer) { $env:KNOWRIFT_DEV_ANSWER_FAULTS = '1' }
    if ($EvaluationRun) {
        $env:KNOWRIFT_DEV_EVALUATION_FAULTS = '1'
        $null = New-Item -ItemType File -Path (Join-Path $workspace 'evaluate-fail-once') -Force
    }
    Start-KnowriftDesktop
    $result.firstProcessId = $script:app.Id
    if ($VerifyKnowledgeMap) {
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton $project } 'open verified synthetic project')
        $null = Wait-KnowriftUi { Find-KnowriftText '已有知识点 2' } 'saved concept count'
        $stack = Wait-KnowriftUi {
            Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
                $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Button' -and
                $_.Current.Name -like '查看知识点依据 · *栈* · 已掌握'
            } | Select-Object -First 1
        } 'mastered stack concept'
        $queue = Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
            $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Button' -and
            $_.Current.Name -like '查看知识点依据 · *队列* · 已掌握'
        } | Select-Object -First 1
        if (!$queue -or (Find-KnowriftText '已记录的先修关系')) { throw 'Incorrect graph nodes or inferred prerequisite' }
        Save-KnowriftScreen '01-knowledge-map.png'
        Invoke-KnowriftButton $stack
        $null = Wait-KnowriftUi { Find-KnowriftText '栈 · 原文第 3 行' } 'stack citation line before opening source'
        Save-KnowriftScreen '02-evidence-location.png'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '定位到原文第 3 行' } 'open graph evidence')
        $null = Wait-KnowriftUi { Find-KnowriftText '栈按后进先出的顺序取出元素' } 'original excerpt'
        $null = Wait-KnowriftUi { Find-KnowriftButton '关闭原文' } 'open original reader'
        Save-KnowriftScreen '03-knowledge-map-source.png'
        Invoke-KnowriftButton (Find-KnowriftButton '关闭原文')
        $null = Wait-KnowriftUi {
            $source = Find-KnowriftButton '定位到原文第 3 行'
            if ($source -and $source.Current.HasKeyboardFocus -and (Find-KnowriftText '栈 · 原文第 3 行')) { $source }
        } 'return to the same citation with focus'
        Stop-KnowriftDesktop
        $result.reservedAfterMicroCny = Get-SyntheticBudget
        if ($result.reservedAfterMicroCny -ne $result.reservedBeforeMicroCny) { throw 'Unexpected budget change' }
        $result.steps += 'Opened the graph from stored model data, verified two mastered concepts without inferred prerequisites, verified the stack source line in the side panel, and opened the source.'
        $result.state = 'PASS'
        return
    }
    if (!$ResumeSyntheticRun -and !$ReplayApprovedLongRun) {
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '新建项目' } 'new project')
    $inputField = Wait-KnowriftUi {
        Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
            $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Edit' -and
            $_.Current.Name -like '*项目名称*'
        } | Select-Object -First 1
    } 'project name field'
    if ($VerifySummary) { Save-KnowriftScreen '00-workspace.png' }
    $inputField.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).SetValue($project)
    if ($VerifyProjectOutput) {
        $projectFolder = (New-Item -ItemType Directory -Path (Join-Path $root '数据结构 复习')).FullName
        Copy-Item -LiteralPath $first -Destination (Join-Path $projectFolder '原有资料.md')
        $originalHash = (Get-FileHash -LiteralPath (Join-Path $projectFolder '原有资料.md')).Hash
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '选择项目文件夹（可选）' } 'folder picker button')
        $folderDialog = Wait-KnowriftUi {
            Get-KnowriftElements ([System.Windows.Automation.AutomationElement]::RootElement) | Where-Object {
                $_.Current.ProcessId -eq $script:app.Id -and $_.Current.Name -eq '选择项目文件夹' -and $_.Current.ClassName -eq '#32770'
            } | Select-Object -First 1
        } 'native folder picker'
        if (![KnowriftPickerAutomation]::Submit([IntPtr]$folderDialog.Current.NativeWindowHandle,$projectFolder)) {
            throw 'Unable to submit the folder through native dialog controls'
        }
        $null = Wait-KnowriftUi { Find-KnowriftText $projectFolder } 'selected folder preview'
        Save-KnowriftScreen '00-project-folder.png'
    }
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '创建项目' } 'create project')
    if ($VerifyProjectOutput) {
        $null = Wait-KnowriftUi { Find-KnowriftButton '打开知隙输出' } 'project output action'
        $projectOutput = Join-Path $projectFolder '知隙输出'
        if (!(Test-Path -LiteralPath (Join-Path $projectOutput '导出') -PathType Container)) { throw 'Missing project export directory' }
    }
    }
    if ($ReplayApprovedLongRun) {
        Test-KnowriftApprovedLongReplay
        return
    }
    if ($VerifyLongPracticeApprovedSections) {
        Test-KnowriftApprovedLongSections
        return
    }
    if ($VerifyLongPracticeFixture) {
        Test-KnowriftLongFixture
        return
    }
    if ($VerifyDeepSeekSynthetic) {
        if ($ResumeSyntheticRun) {
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton $project } 'open isolated project')
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '历史记录' } 'open isolated history')
            if ($VerifyCompletedSynthetic) {
                $null = Wait-KnowriftUi { Find-KnowriftText '复测正确 1/1 题' } 'persisted retest count'
                Save-KnowriftScreen '07-history-retest.png'
                $verified = python -X utf8 $snapshotScript verify $workspace $sample 3
                if ($LASTEXITCODE) { throw 'Completed round evidence assertion failed' }
                $result.steps += $verified | ConvertFrom-Json
                Stop-KnowriftDesktop
                if ((Get-SyntheticBudget) -ne $result.reservedBeforeMicroCny) { throw 'Unexpected budget change in read-only replay' }
                $result.state = 'PASS'
                return
            }
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '继续此检验' } 'resume isolated practice')
            if ($VerifyJdbcExcerpt) {
                $null = Wait-SyntheticModel { Find-KnowriftText '练习回答' } 'existing JDBC question without regenerating'
            }
        } else {
        Select-KnowriftFile $sample 0
        $checkBox = Wait-KnowriftUi {
            Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
                $_.Current.Name -like ((Split-Path -Leaf $sample) + ' · *') -and $_.Current.IsEnabled -and
                $_.Current.ControlType.ProgrammaticName -eq 'ControlType.CheckBox'
            } | Select-Object -First 1
        } 'synthetic material ready'
        $checkBox.GetCurrentPattern([Windows.Automation.TogglePattern]::Pattern).Toggle()
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存资料范围' } 'save synthetic scope')
        $null = Wait-KnowriftUi { Find-KnowriftText '范围版本 1 · 已选 1 份资料' } 'saved scope'
        $radio = Wait-KnowriftUi {
            Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
                $_.Current.Name -like '*日常检验*' -and $_.Current.ControlType.ProgrammaticName -eq 'ControlType.RadioButton'
            } | Select-Object -First 1
        } 'DeepSeek mode'
        $radio.GetCurrentPattern([Windows.Automation.SelectionItemPattern]::Pattern).Select()
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '开始日常检验' } 'start DeepSeek practice')
        }
        if ($VerifyJdbcExcerpt) {
            if (!(Find-KnowriftText '练习回答')) {
                $prepare = Find-KnowriftButton '确认提取全部考点'
                if (!$prepare) { $prepare = Find-KnowriftButton '继续提取全部考点' }
                if ($prepare) { Invoke-KnowriftButton $prepare }
                Invoke-KnowriftButton (Wait-SyntheticModel { Find-KnowriftButton '确认出题并开始答题' } 'JDBC extraction complete')
            }
            $null = Wait-SyntheticModel { Find-KnowriftText '练习回答' } 'JDBC first question'
            Save-KnowriftScreen '01-question.png'
            $question = python -X utf8 $snapshotScript jdbc-question $workspace $sample
            if ($LASTEXITCODE) { throw 'JDBC question did not pass grounding checks' }
            $result.steps += $question | ConvertFrom-Json
            $answer = '连接池预先创建并管理数据库连接。应用需要时从池中借用，用完归还，以便复用。这样能省去反复创建和销毁连接的开销，提高响应速度，并可释放超过最大空闲时间的连接。'
            Set-SyntheticAnswer '练习回答' $answer
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '确认发送回答并评价' } 'evaluate JDBC answer')
            $null = Wait-SyntheticModel { Find-KnowriftText '首答原判 ·' } 'JDBC evaluation'
            Save-KnowriftScreen '02-evaluation.png'
            $verified = python -X utf8 $snapshotScript jdbc-evaluation $workspace $sample $answer
            if ($LASTEXITCODE) { throw 'JDBC evaluation evidence did not match the source and answer' }
            $result.steps += $verified | ConvertFrom-Json
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存并退出' } 'save JDBC answer')
            $null = Wait-KnowriftUi { Find-KnowriftButton '只读查看' } 'saved JDBC answer in history'
            Invoke-KnowriftButton (Find-KnowriftButton '只读查看')
            $null = Wait-KnowriftUi { Find-KnowriftText $answer } 'read back JDBC answer'
            Save-KnowriftScreen '03-history.png'
            Stop-KnowriftDesktop
            $result.state = 'PASS'
            return
        }
        $ordinals = if ($VerifySemanticPractice) { 1,2 } else { 1,2,3 }
        foreach ($ordinal in $ordinals) {
            if ($ordinal -eq 3) {
                $details = Wait-KnowriftUi { Find-KnowriftButton '主动复测' } 'retest disclosure'
                Invoke-KnowriftButton $details
                Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '确认开始复测' } 'generate retest')
                $null = Wait-SyntheticModel { Find-KnowriftText '复测回答' } 'retest question'
                Save-KnowriftScreen '05-retest-question.png'
                Set-SyntheticAnswer '复测回答' '普通队列先加入的元素会先取出，符合先进先出。'
                Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '确认提交复测' } 'evaluate retest')
                $null = Wait-SyntheticModel { Find-KnowriftText '复测评价 ·' } 'retest evaluation'
            } else {
                if ($VerifySemanticPractice) {
                    if ($ordinal -eq 1) {
                        Invoke-KnowriftButton (Wait-SyntheticModel { Find-KnowriftButton '确认提取全部考点' } 'confirm full extraction')
                        $null = Wait-SyntheticModel { Find-KnowriftText '考点提取完成' } 'full extraction complete'
                        $result.steps += 'Extracted all points before first question'
                    }
                    $caption = if ($ordinal -eq 1) { '确认出题并开始答题' } else { '确认生成本题' }
                    Invoke-KnowriftButton (Wait-SyntheticModel { Find-KnowriftButton $caption } "generate question $ordinal")
                    $null = Wait-SyntheticModel { Find-KnowriftText '练习回答' } "question $ordinal ready"
                    $verifiedQuestion = python -X utf8 $snapshotScript question $workspace $sample $ordinal
                    if ($LASTEXITCODE) { throw "Question $ordinal failed semantic grounding checks" }
                    $result.steps += $verifiedQuestion | ConvertFrom-Json
                } elseif (!$ResumeSyntheticRun -or $ordinal -ne 1) {
                    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '确认发送原文并出题' } 'generate question')
                }
                $null = Wait-SyntheticModel { Find-KnowriftText '练习回答' } 'live question'
                Save-KnowriftScreen "0$($ordinal * 2 - 1)-question.png"
                $answer = if ($ordinal -eq 1) { '栈中最后放入的元素最先取出，符合后进先出。' }
                          else { '普通队列中最先进入的元素最先取出，符合先进先出。' }
                Set-SyntheticAnswer '练习回答' $answer
                Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '确认发送回答并评价' } 'evaluate answer')
                $null = Wait-SyntheticModel { Find-KnowriftText '首答原判 ·' } 'live evaluation'
            }
            Save-KnowriftScreen "0$($ordinal * 2)-evaluation.png"
            $verified = python -X utf8 $snapshotScript verify $workspace $sample $ordinal
            if ($LASTEXITCODE) { throw "Database evidence assertion failed at checkpoint $ordinal" }
            $result.steps += $verified | ConvertFrom-Json
            if ($ordinal -eq 1) {
                Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存并退出' } 'save first answer')
                if ($VerifySemanticPractice) { $null = Wait-KnowriftUi { Find-KnowriftButton '继续此检验' } 'saved first answer in history' }
                Stop-KnowriftDesktop
                Start-KnowriftDesktop
                Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton $project } 'open saved project')
                Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '历史记录' } 'open practice history')
                Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '继续此检验' } 'continue from history')
                $next = Find-KnowriftButton '下一题'
                if ($next) { Invoke-KnowriftButton $next }
            }
        }
        if ($VerifySemanticPractice) {
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '确认生成学习总结' } 'generate summary')
            $null = Wait-SyntheticModel { Find-KnowriftText '学习总结 · Markdown' } 'generated Markdown summary'
            $marker = '合成验收：栈后进先出，普通队列先进先出。'
            Set-SyntheticAnswer '学习总结' "# 双题复习`n`n$marker"
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存本地总结' } 'save edited summary')
            $null = Wait-KnowriftUi { Find-KnowriftText '总结已保存到本机。' } 'local summary saved'
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存并退出' } 'leave completed practice')
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '只读查看' } 'review saved answers')
            $null = Wait-KnowriftUi { Find-KnowriftText '栈中最后放入的元素最先取出' } 'saved first answer'
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '下一题' } 'review second answer')
            $null = Wait-KnowriftUi { Find-KnowriftText '普通队列中最先进入的元素最先取出' } 'saved second answer'
            $null = Wait-KnowriftUi { Find-KnowriftText $marker } 'edited summary read back'
            Save-KnowriftScreen '05-summary-and-review.png'
            $result.steps += 'Saved and reread both answers and the edited Markdown summary.'
            if ((Get-SyntheticBudget) -ne ($result.reservedBeforeMicroCny + 400000)) { throw 'Unexpected semantic run budget delta' }
        }
        Stop-KnowriftDesktop
        $result.state = 'PASS'
        return
    }
    if ($VerifySidebar) {
        $null = Wait-KnowriftUi { Find-KnowriftButton '选择学习资料（可多选）' } 'project page'
        Save-KnowriftScreen '01-sidebar-project.png'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '打开模型设置' } 'model settings')
        $null = Wait-KnowriftUi { Find-KnowriftButton '新增 API' } 'model list'
        Save-KnowriftScreen '02-sidebar-settings.png'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '返回工作区' } 'return to project')
        $new = Wait-KnowriftUi { Find-KnowriftButton '新建项目' } 'new project'
        [void][KnowriftPickerAutomation]::SetForegroundWindow($script:app.MainWindowHandle)
        $new.SetFocus()
        Save-KnowriftScreen '03-sidebar-focus.png'
        Invoke-KnowriftButton $new
        $null = Wait-KnowriftUi {
            Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
                $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Edit' -and
                $_.Current.Name -eq '项目名称' -and $_.Current.HasKeyboardFocus
            } | Select-Object -First 1
        } 'new project name focus'
        Save-KnowriftScreen '04-sidebar-home.png'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '取消' } 'cancel creation')
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton $project } 'reopen long name project')
        $null = Wait-KnowriftUi { Find-KnowriftButton '选择学习资料（可多选）' } 'reopened project'
        [void][KnowriftPickerAutomation]::ShowWindow($script:app.MainWindowHandle,9)
        [void][KnowriftPickerAutomation]::SetWindowPos($script:app.MainWindowHandle,[IntPtr]::Zero,80,80,680,750,4)
        Start-Sleep -Milliseconds 550
        Save-KnowriftScreen '05-sidebar-narrow.png'
        Stop-KnowriftDesktop
        $result.steps += 'Opened a long name project and model settings, returned, invoked New Project and verified input focus, reopened the project, and captured a narrow window.'
        $result.state = 'PASS'
        Write-Output "PASS sidebar desktop evidence $root"
        return
    }
    if ($VerifyWorkspace) {
        $null = Wait-KnowriftUi { Find-KnowriftButton '选择学习资料（可多选）' } 'open project'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '收起侧栏' } 'collapse sidebar')
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '工作台' } 'home breadcrumb')
        $searchBox = Wait-KnowriftUi {
            Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
                $_.Current.Name -eq '搜索项目' -and $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Edit'
            } | Select-Object -First 1
        } 'project search'
        $searchBox.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).SetValue('no-match-test')
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '清空搜索' } 'clear project search')
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '列表视图' } 'list view')
        $null = Wait-KnowriftUi { Find-KnowriftButton $project } 'project in list'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '卡片视图' } 'grid view')
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '展开侧栏' } 'expand sidebar')
        $null = Wait-KnowriftUi { Find-KnowriftButton '收起侧栏' } 'expanded sidebar'
        Save-KnowriftScreen '00-library.png'
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton $project } 'reopen project')
        $result.steps += 'Collapsed and expanded sidebar, cleared empty search, switched list and grid, reopened project.'
    }
    if ($VerifyEvidenceFormats) {
        foreach ($name in 'D02.pdf','D04.docx') {
            Select-KnowriftFile (Join-Path $build $name) 0
            $check = Wait-KnowriftUi {
                Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
                    $_.Current.Name -like "$name · *" -and $_.Current.IsEnabled -and
                    $_.Current.ControlType.ProgrammaticName -eq 'ControlType.CheckBox'
                } | Select-Object -First 1
            } "parsed fixture $name" 240
            $check.GetCurrentPattern([System.Windows.Automation.TogglePattern]::Pattern).Toggle()
        }
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存资料范围' } 'save document scope')
        foreach ($name in 'D02.pdf','D04.docx') {
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '知识图谱' } 'open graph')
            Invoke-KnowriftButton (Wait-KnowriftUi {
                $group = Get-KnowriftElements (Get-KnowriftWindow) | Where-Object { $_.Current.Name -eq "$name 的知识点" } | Select-Object -First 1
                if ($group) {
                    Get-KnowriftElements $group | Where-Object {
                        $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Button' -and
                        $_.Current.Name -like '查看资料主题依据 · *'
                    } | Select-Object -First 1
                }
            } "evidence from graph document $name")
            if ($name -eq 'D02.pdf') {
                Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '查看第 1 页' } 'PDF page action')
                $null = Wait-KnowriftUi { Find-KnowriftText 'PDF 第 1 页预览' } 'rendered PDF page image'
            } else {
                $null = Wait-KnowriftUi { Find-KnowriftText '解析文本第' } 'Word parsed line locator'
                Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '查看解析文本' } 'read Word evidence')
                $start = Get-Date
                Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '打开 Word 原件' } 'open Word original')
                $null = Wait-KnowriftUi { Find-KnowriftText '已交给 Windows 默认应用打开。' } 'Word handoff'
                $copy = Get-ChildItem "$env:TEMP/Knowrift-*/Knowrift-$name" | Where-Object { $_.CreationTime -ge $start } | Select-Object -First 1
                if (!$copy -or (Get-FileHash $copy.FullName).Hash -ne (Get-FileHash (Join-Path $build $name)).Hash) { throw 'Word source hash mismatch' }
            }
            Save-KnowriftScreen "$name-evidence.png"
            Invoke-KnowriftButton (Find-KnowriftButton '关闭原文')
        }
        Stop-KnowriftDesktop
        $result.steps += 'Rendered the recorded PDF page inside the center pane and checked Word parsed lines and the hash of the source handed to Windows.'
        $result.state = 'PASS'
        return
    }
    if ($VerifyMarkdownImages) {
        . (Join-Path $PSScriptRoot 'verify_markdown_images_desktop.ps1')
        return
    }
    if ($VerifyM3Closeout) {
        . (Join-Path $PSScriptRoot 'verify_m3_closeout_desktop.ps1')
        return
    }
    if ($VerifyExternalDocuments) {
        foreach ($name in 'D04.docx','D03.pdf') {
            $samplePath = Join-Path $build $name
            Select-KnowriftFile $samplePath 0
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton "查看处理进度 · $name" } 'document progress')
            $null = Wait-KnowriftUi { Find-KnowriftText '本地解析' } 'progress panel'
            Save-KnowriftScreen "$name-progress.png"
            $null = Wait-KnowriftUi { Find-KnowriftText '可在「解析结果」中查看正文' } 'document ready' 240
            Invoke-KnowriftButton (Find-KnowriftButton '解析结果')
            $null = Wait-KnowriftUi { Find-KnowriftText '解析结果 · 第 1 段预览' } 'document preview'
            Save-KnowriftScreen "$name-parsed.png"
            Invoke-KnowriftButton (Find-KnowriftButton '原文件')
            $start = Get-Date
            Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '用系统默认应用打开原文件' } 'open copy')
            $null = Wait-KnowriftUi { Find-KnowriftText '已交给系统默认应用打开' } 'Windows accepted copy'
            $copy = Get-ChildItem "$env:TEMP/Knowrift-*/Knowrift-$name" | Where-Object { $_.CreationTime -ge $start } | Select-Object -First 1
            if (!$copy -or (Get-FileHash $copy.FullName).Hash -ne (Get-FileHash $samplePath).Hash) { throw "Copy mismatch $name" }
            $result.steps += "$name parsed, handed to Windows, matching SHA-256."
            Invoke-KnowriftButton (Find-KnowriftButton '关闭详情')
        }
        Stop-KnowriftDesktop
        $result.state = 'PASS'
        Write-Output "PASS Windows documents $root"
        return
    }
    Select-KnowriftFile $first 1
    if ($VerifySummary) { Save-KnowriftScreen '00-imported.png' }
    if ($DailyCheck) {
        . (Join-Path $PSScriptRoot 'verify_check_desktop.ps1')
        return
    }
    if ($VerifyFileDetails) {
        Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '查看处理进度 · 同名资料.md' } 'file status')
        $null = Wait-KnowriftUi { Find-KnowriftText '解析任务已结束' } 'finished stage'
        Save-KnowriftScreen 'file-progress.png'
        $nameButton = Wait-KnowriftUi {
            Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
                $_.Current.Name -like '同名资料.md*版本*' -and $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Button'
            } | Select-Object -First 1
        } 'file name'
        Invoke-KnowriftButton $nameButton
        $null = Wait-KnowriftUi { Find-KnowriftText 'ALPHA-ONLY-314' } 'parsed before selection'
        Save-KnowriftScreen 'file-parsed.png'
        Invoke-KnowriftButton (Find-KnowriftButton '原文件')
        $null = Wait-KnowriftUi { Find-KnowriftText '# Alpha' } 'raw heading'
        Save-KnowriftScreen 'file-source.png'
        Invoke-KnowriftButton (Find-KnowriftButton '下一段')
        $null = Wait-KnowriftUi { Find-KnowriftText 'PAGE-END-705' } 'raw second page'
        Invoke-KnowriftButton $nameButton
        $null = Wait-KnowriftUi { Find-KnowriftText '解析结果 · 第 1 段预览' } 'repeated file click'
        Invoke-KnowriftButton (Find-KnowriftButton '关闭详情')
        $result.steps += 'File progress, parsed preview, raw Markdown paging and repeated file click before selection.'
    }
    Select-KnowriftFile $second 2
    $null = Wait-KnowriftUi { Find-KnowriftText '图片路径、格式或大小不受支持（第 3 行）' } 'image gap'
    $result.steps += 'Native picker imported both matching names and B exposed the image gap.'
    $pickA = @(Get-KnowriftReadyMaterials)[0]
    $result.selectedShortRevision = $pickA.Current.Name.Split(' ')[-1]
    $pickA.GetCurrentPattern([System.Windows.Automation.TogglePattern]::Pattern).Toggle()
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存资料范围' } 'save scope')
    $null = Wait-KnowriftUi { Find-KnowriftText '范围版本 1 · 已选 1 份资料' } 'scope version 1'
    if ($VerifySearchModes) {
        Test-KnowriftSearchModes
        Stop-KnowriftDesktop
        $result.state = 'PASS'
        return
    }
    Confirm-KnowriftOriginal '01-original-first-open.png'
    $result.steps += 'Only A was selected and its original matched before restart.'
    Stop-KnowriftDesktop
    Start-KnowriftDesktop
    $result.restartedProcessId = $script:app.Id
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton $project } 'reopen persisted project')
    $null = Wait-KnowriftUi { Find-KnowriftText '范围版本 1 · 已选 1 份资料' } 'persisted scope version 1'
    Confirm-KnowriftOriginal '02-original-after-restart.png'
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '下一页' } 'next page')
    $null = Wait-KnowriftUi { Find-KnowriftText '第 2 页' } 'second original page'
    $null = Wait-KnowriftUi { Find-KnowriftText 'PAGE-END-705' } 'end of the long line on the second page'
    Save-KnowriftScreen '03-original-page-two.png'
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '上一页' } 'previous page')
    $null = Wait-KnowriftUi { Find-KnowriftText 'ALPHA-ONLY-314' } 'first page after browsing backwards'
    $result.steps += 'Preview paged through a long line and returned to the first page.'
    $result.steps += 'A original and locator matched after the EXE restarted.'
    Stop-KnowriftDesktop
    $result.artifacts = @(Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $build 'knowrift.exe'),(Join-Path $build 'knowrift-core.jar'))
    $result.originals = @(Get-FileHash -Algorithm SHA256 -LiteralPath $first,$second)
    $result.copies = @(Get-ChildItem -LiteralPath (Join-Path $workspace 'materials') -Filter '*.md' | Get-FileHash -Algorithm SHA256)
    if ($result.copies.Count -ne 2 -or (Compare-Object ($result.copies.Hash | Sort-Object) ($before.Hash | Sort-Object))) {
        throw 'Managed copies differ from the synthetic originals'
    }
    if (($result.originals.Hash -join ',') -ne ($before.Hash -join ',')) { throw 'An original changed' }
    & py.exe -3.12 -B -X utf8 (Join-Path $PSScriptRoot 'verify_materials_snapshot.py') (Join-Path $workspace 'knowrift.sqlite3') (Join-Path $root 'scope-and-fragments.json')
    if ($LASTEXITCODE -ne 0) { throw 'Workspace snapshot failed' }
    $result.state = 'PASS'
    Write-Output "PASS M1-01.1 real EXE evidence $root"
} catch {
    $result.state = 'FAIL'
    $result.error = $_.ToString()
    if ($script:app -and !$script:app.HasExited) {
        try {
            Save-KnowriftScreen 'failure.png'
            Get-KnowriftElements (Get-KnowriftWindow) | ForEach-Object {
                '{0} {1} [{2}]' -f $_.Current.ControlType.ProgrammaticName,$_.Current.Name,$_.Current.AutomationId
            } | Set-Content -LiteralPath (Join-Path $root 'failure-uia.txt') -Encoding UTF8
        } catch {}
    }
    throw
} finally {
    if (($VerifyDeepSeekSynthetic -or $VerifyLongPracticeApprovedSections -or $ReplayApprovedLongRun) -and $result.Contains('reservedBeforeMicroCny')) {
        $result.reservedAfterMicroCny = Get-SyntheticBudget
    }
    [IO.File]::WriteAllText((Join-Path $root 'run.json'), ($result | ConvertTo-Json -Depth 10), $utf8)
    $env:KNOWRIFT_DEV_CHECK_FIXTURE = $originalFixture
    $env:KNOWRIFT_DEV_ANSWER_FAULTS = $originalFaults
    $env:KNOWRIFT_DEV_EVALUATION_FAULTS = $originalEvaluationFaults
    $env:KNOWRIFT_DEV_WORKSPACE = $originalWorkspace
    $env:LOCALAPPDATA = $originalLocalAppData
    $env:KNOWRIFT_OFFLINE_MODEL_LOG = $originalOfflineModelLog
    if ($script:app) {
        try {
            if (!$script:app.HasExited) {
                [void]$script:app.CloseMainWindow()
                if (!$script:app.WaitForExit(5000)) { $script:app.Kill() }
            }
        } finally { $script:app.Dispose() }
    }
}
