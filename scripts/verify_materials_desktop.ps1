[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$BuildDirectory,
    [Parameter(Mandatory)][string]$EvidenceDirectory,
    [switch]$DailyCheck,
    [switch]$EvaluationRun,
    [switch]$SaveAndHistory,
    [switch]$VerifySummary,
    [switch]$VerifyWorkspace,
    [switch]$VerifyInsights,
    [switch]$VerifyLocalFeedback,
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
$originalFixture = $env:KNOWRIFT_DEV_CHECK_FIXTURE
$originalFaults = $env:KNOWRIFT_DEV_ANSWER_FAULTS
$originalEvaluationFaults = $env:KNOWRIFT_DEV_EVALUATION_FAULTS
if ($VerifyHints) { $VerifyLocalFeedback = $true; $VerifySummary = $true; $SaveAndHistory = $true }
if ($SaveAndHistory) { $EvaluationRun = $true }
if ($VerifySummary -and !$SaveAndHistory) { throw 'VerifySummary requires SaveAndHistory' }
if ($EvaluationRun) { $SubmitAnswer = $true }
if ($SubmitAnswer -or $EvaluationRun) { $DailyCheck = $true }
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
$result = [ordered]@{ runId = $run; buildRunId = (Split-Path -Leaf $build); sample = 'synthetic'; steps = @() }
$script:app = $null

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
    $null = Wait-KnowriftUi {
        (Find-KnowriftButton '选择学习资料（可多选）') -and (@(Get-KnowriftReadyMaterials).Count -eq $Count)
    } "publication of sample $Count"
}
function Confirm-KnowriftOriginal ([string]$Image) {
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '查看原文' } 'open original')
    $null = Wait-KnowriftUi { Find-KnowriftText 'ALPHA-ONLY-314' } 'original text'
    $null = Wait-KnowriftUi { Find-KnowriftText 'Alpha / 证据定位 · 第 3–4 行' } 'heading and line range'
    if (Find-KnowriftText 'BETA-ONLY-926') { throw 'B appeared in A original' }
    Save-KnowriftScreen $Image
}

try {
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
    $inputField = Wait-KnowriftUi {
        Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
            $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Edit' -and
            $_.Current.Name -like '*项目名称*'
        } | Select-Object -First 1
    } 'project name field'
    if ($VerifySummary) { Save-KnowriftScreen '00-workspace.png' }
    $inputField.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).SetValue($project)
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '创建项目' } 'create project')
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
    Select-KnowriftFile $first 1
    if ($VerifySummary) { Save-KnowriftScreen '00-imported.png' }
    if ($DailyCheck) {
        . (Join-Path $PSScriptRoot 'verify_check_desktop.ps1')
        return
    }
    Select-KnowriftFile $second 2
    $null = Wait-KnowriftUi { Find-KnowriftText '图片引用尚未处理，所在行 3' } 'image gap'
    $result.steps += 'Native picker imported both matching names and B exposed the image gap.'
    $pickA = @(Get-KnowriftReadyMaterials)[0]
    $result.selectedShortRevision = $pickA.Current.Name.Split(' ')[-1]
    $pickA.GetCurrentPattern([System.Windows.Automation.TogglePattern]::Pattern).Toggle()
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存资料范围' } 'save scope')
    $null = Wait-KnowriftUi { Find-KnowriftText '范围版本 1 · 已选 1 份资料' } 'scope version 1'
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
    [IO.File]::WriteAllText((Join-Path $root 'run.json'), ($result | ConvertTo-Json -Depth 10), $utf8)
    $env:KNOWRIFT_DEV_CHECK_FIXTURE = $originalFixture
    $env:KNOWRIFT_DEV_ANSWER_FAULTS = $originalFaults
    $env:KNOWRIFT_DEV_EVALUATION_FAULTS = $originalEvaluationFaults
    $env:KNOWRIFT_DEV_WORKSPACE = $originalWorkspace
    if ($script:app) {
        try {
            if (!$script:app.HasExited) {
                [void]$script:app.CloseMainWindow()
                if (!$script:app.WaitForExit(5000)) { $script:app.Kill() }
            }
        } finally { $script:app.Dispose() }
    }
}
