[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$BuildDirectory,
    [Parameter(Mandatory)][string]$EvidenceDirectory
)
$OutputEncoding = [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes,System.Drawing,System.Windows.Forms
Add-Type @'
using System;
using System.Text;
using System.Runtime.InteropServices;
public static class KnowriftGraphAutomation {
    [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr hwnd, int command);
    [DllImport("user32.dll")] public static extern bool SetCursorPos(int x, int y);
    [DllImport("user32.dll")] public static extern void mouse_event(uint flags, uint dx, uint dy, uint data, UIntPtr extra);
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
    public static void Click(int x, int y) {
        SetCursorPos(x, y);
        mouse_move(0, 0);
        mouse_event(2, 0, 0, 0, UIntPtr.Zero);
        mouse_event(4, 0, 0, 0, UIntPtr.Zero);
    }
    private static void mouse_move(int dx, int dy) { }
}
'@
$build = (Resolve-Path -LiteralPath $BuildDirectory).Path
foreach ($name in 'knowrift.exe','knowrift-core.jar','dev-java.txt') {
    if (!(Test-Path -LiteralPath (Join-Path $build $name) -PathType Leaf)) { throw "Missing $name" }
}
$run = [DateTime]::Now.ToString('yyyyMMdd-HHmmss-ffff')
$root = (New-Item -ItemType Directory -Path (Join-Path $EvidenceDirectory $run)).FullName
$workspace = Join-Path $root '隔离工作区'
$first = Join-Path (New-Item -ItemType Directory -Path (Join-Path $root 'source-a')).FullName '地址空间.md'
$second = Join-Path (New-Item -ItemType Directory -Path (Join-Path $root 'source-b')).FullName '进程隔离.md'
$utf8 = [Text.UTF8Encoding]::new($false)
[IO.File]::WriteAllLines($first, [string[]]@('# 地址空间','','进程拥有独立的地址空间。线程共享同一进程的地址空间。'), $utf8)
[IO.File]::WriteAllLines($second, [string[]]@('# 进程隔离','','进程通过各自地址空间相互隔离。'), $utf8)
$originalFixture = $env:KNOWRIFT_DEV_CHECK_FIXTURE
$originalWorkspace = $env:KNOWRIFT_DEV_WORKSPACE
$project = "图谱验证 $run"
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
function Show-KnowriftElement ($Element) {
    if ($Element) {
        $pattern = $null
        if ($Element.TryGetCurrentPattern([System.Windows.Automation.ScrollItemPattern]::Pattern, [ref]$pattern)) {
            try { $pattern.ScrollIntoView() } catch {}
        }
    }
}
function Find-KnowriftButton ([string]$Name) {
    Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
        $pattern = $null
        $_.Current.Name -eq $Name -and $_.Current.IsEnabled -and
        $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Button' -and
        ($_.TryGetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern, [ref]$pattern) -or
         $_.TryGetCurrentPattern([System.Windows.Automation.TogglePattern]::Pattern, [ref]$pattern))
    } | Select-Object -First 1
}
function Invoke-KnowriftButton ($Button) {
    Show-KnowriftElement $Button
    $pattern = $null
    if ($Button.TryGetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern, [ref]$pattern)) {
        $pattern.Invoke()
    } else {
        $Button.GetCurrentPattern([System.Windows.Automation.TogglePattern]::Pattern).Toggle()
    }
}
function Find-KnowriftText ([string]$Text) {
    Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
        ([string]$_.Current.Name).Contains($Text)
    } | Select-Object -First 1
}
function Save-KnowriftScreen ([string]$File) {
    $bounds = [Windows.Forms.Screen]::FromHandle($script:app.MainWindowHandle).Bounds
    $bitmap = [Drawing.Bitmap]::new($bounds.Width, $bounds.Height)
    $graphics = [Drawing.Graphics]::FromImage($bitmap)
    try {
        $graphics.CopyFromScreen($bounds.Location, [Drawing.Point]::Empty, $bounds.Size)
        $bitmap.Save((Join-Path $root $File), [Drawing.Imaging.ImageFormat]::Png)
    } finally { $graphics.Dispose(); $bitmap.Dispose() }
}
function Start-KnowriftDesktop {
    $script:app = Start-Process -FilePath (Join-Path $build 'knowrift.exe') -PassThru
    $null = Wait-KnowriftUi { Get-KnowriftWindow } 'window'
    [void][KnowriftGraphAutomation]::ShowWindow($script:app.MainWindowHandle, 3)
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
function Get-KnowriftMaterial ([string]$Name) {
    Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
        $_.Current.Name -like "$Name · *" -and $_.Current.IsEnabled -and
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
    if (![KnowriftGraphAutomation]::Submit([IntPtr]$dialog.Current.NativeWindowHandle, $File)) {
        throw 'Unable to submit the filename through native dialog controls'
    }
    $null = Wait-KnowriftUi {
        (Find-KnowriftButton '选择学习资料（可多选）') -and (
            @(Get-KnowriftMaterial '地址空间.md').Count + @(Get-KnowriftMaterial '进程隔离.md').Count -eq $Count)
    } "publication of sample $Count"
}
function Open-KnowriftGraph {
    if (Find-KnowriftButton '保存主题') { return }
    $summary = Wait-KnowriftUi {
        Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
            ([string]$_.Current.Name) -like '*知识图谱与学习顺序*'
        } | Select-Object -First 1
    } 'graph summary'
    Show-KnowriftElement $summary
    $pattern = $null
    if ($summary.TryGetCurrentPattern([System.Windows.Automation.ExpandCollapsePattern]::Pattern, [ref]$pattern)) {
        $pattern.Expand()
    } elseif ($summary.TryGetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern, [ref]$pattern)) {
        $pattern.Invoke()
    } else {
        $rect = $summary.Current.BoundingRectangle
        [KnowriftGraphAutomation]::Click([int]($rect.X + 24), [int]($rect.Y + 8))
    }
    $null = Wait-KnowriftUi { Find-KnowriftButton '保存主题' } 'graph editor'
}
function Get-KnowriftImportanceInputs {
    @(Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
        $_.Current.Name -eq '重要度' -and $_.Current.IsEnabled -and
        $_.Current.ControlType.ProgrammaticName -in 'ControlType.Edit','ControlType.Spinner'
    })
}
try {
    $env:KNOWRIFT_DEV_WORKSPACE = $workspace
    $env:KNOWRIFT_DEV_CHECK_FIXTURE = '1'
    Start-KnowriftDesktop
    $result.firstProcessId = $script:app.Id
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '新建项目' } 'new project')
    $inputField = Wait-KnowriftUi {
        Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
            $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Edit' -and
            $_.Current.Name -like '*项目名称*'
        } | Select-Object -First 1
    } 'project name field'
    $inputField.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).SetValue($project)
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '创建项目' } 'create project')
    Select-KnowriftFile $first 1
    Select-KnowriftFile $second 2
    foreach ($box in @(Get-KnowriftMaterial '地址空间.md') + @(Get-KnowriftMaterial '进程隔离.md')) {
        $box.GetCurrentPattern([System.Windows.Automation.TogglePattern]::Pattern).Toggle()
    }
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存资料范围' } 'save scope')
    $null = Wait-KnowriftUi { Find-KnowriftText '范围版本 1 · 已选 2 份资料' } 'scope version 1'
    $result.steps += 'Native picker imported two titled Markdown materials and saved scope version 1.'
    Open-KnowriftGraph
    $null = Wait-KnowriftUi { Find-KnowriftText '待确认' } 'pending prerequisite edge'
    Save-KnowriftScreen '01-graph-initial.png'
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '确认先修' } 'confirm prerequisite edge')
    $null = Wait-KnowriftUi { Find-KnowriftText '范围版本 2 · 已选 2 份资料' } 'scope version 2 after confirming edge'
    $null = Wait-KnowriftUi { Find-KnowriftText '已确认' } 'confirmed prerequisite edge'
    $result.steps += 'Confirmed the pending prerequisite edge in the desktop graph editor.'
    Open-KnowriftGraph
    $inputs = @(Get-KnowriftImportanceInputs)
    if ($inputs.Count -ne 2) { throw "Expected two importance inputs, got $($inputs.Count)" }
    Show-KnowriftElement $inputs[0]
    $inputs[0].GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).SetValue('5')
    Start-Sleep -Milliseconds 400
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存主题' } 'save theme importance')
    $null = Wait-KnowriftUi { Find-KnowriftText '范围版本 3 · 已选 2 份资料' } 'scope version 3 after editing theme'
    $result.steps += 'Edited the first topic importance to 5 and saved.'
    Open-KnowriftGraph
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '撤销' } 'revoke prerequisite edge')
    $null = Wait-KnowriftUi { Find-KnowriftText '范围版本 4 · 已选 2 份资料' } 'scope version 4 after revoking edge'
    $null = Wait-KnowriftUi { Find-KnowriftText '已撤销' } 'revoked prerequisite edge'
    $null = Wait-KnowriftUi {
        $current = @(Get-KnowriftImportanceInputs)
        $current.Count -eq 2 -and $current[0].GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).Current.Value -eq '5'
    } 'edited importance persisted'
    Save-KnowriftScreen '02-edge-revoked.png'
    $result.steps += 'Revoked the confirmed edge and verified edited importance remained 5.'
    Stop-KnowriftDesktop
    Start-KnowriftDesktop
    $result.restartedProcessId = $script:app.Id
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton $project } 'reopen persisted project')
    $null = Wait-KnowriftUi { Find-KnowriftText '范围版本 4 · 已选 2 份资料' } 'persisted scope version 4'
    Open-KnowriftGraph
    $null = Wait-KnowriftUi { Find-KnowriftText '已撤销' } 'persisted revoked edge'
    $null = Wait-KnowriftUi {
        $current = @(Get-KnowriftImportanceInputs)
        $current.Count -eq 2 -and $current[0].GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).Current.Value -eq '5'
    } 'persisted importance after restart'
    Save-KnowriftScreen '03-graph-after-restart.png'
    $result.steps += 'Restarted the EXE and read back scope version 4, revoked edge and importance 5.'
    Stop-KnowriftDesktop
    $snapshot = Join-Path $root 'graph-snapshot.json'
    & py.exe -3.12 -B -X utf8 (Join-Path $PSScriptRoot 'verify_graph_snapshot.py') (Join-Path $workspace 'knowrift.sqlite3') $snapshot
    if ($LASTEXITCODE -ne 0) { throw 'Graph snapshot failed' }
    $graph = Get-Content -LiteralPath $snapshot -Raw -Encoding UTF8 | ConvertFrom-Json
    if ((@($graph.scopes | ForEach-Object { $_.scope_version }) -join ',') -ne '0,1,2,3,4') { throw 'Unexpected scope versions' }
    if ($graph.current -ne 4) { throw 'Unexpected current scope version' }
    if (@($graph.revisions).Count -ne 4) { throw 'Unexpected graph revision count' }
    if ((@($graph.revisions | ForEach-Object { $_.editor }) -join ',') -ne 'EXTRACTED,USER,USER,USER') { throw 'Unexpected graph editors' }
    if ((@($graph.revisions | ForEach-Object { $_.reason }) -join ',') -ne '选择资料范围,手动确认先修关系,地址空间,手动撤销') { throw 'Unexpected graph reasons' }
    if (@($graph.revisions | Where-Object { $_.sealed -ne 1 }).Count -ne 0) { throw 'Graph revision not sealed' }
    for ($i = 0; $i -lt 4; $i++) {
        $scopeRef = @($graph.scopes)[$i + 1].scope_ref
        if ($graph.revisions[$i].gid -ne $scopeRef) { throw "Graph revision $i is not bound to scope version $($i + 1)" }
        if ($i -gt 0 -and $graph.revisions[$i].parent_gid -ne $graph.revisions[$i - 1].gid) { throw "Graph revision $i parent mismatch" }
    }
    if ($graph.revisions[0].parent_gid) { throw 'First graph revision should have no parent' }
    if ($graph.head -ne @($graph.scopes)[4].scope_ref) { throw 'Graph head mismatch' }
    if (@($graph.latestNodes).Count -ne 2) { throw 'Unexpected latest node count' }
    $firstNode = @($graph.latestNodes)[0]
    $secondNode = @($graph.latestNodes)[1]
    if ($firstNode.label -ne '地址空间' -or $firstNode.importance -ne 5 -or $firstNode.origin -ne 'USER') { throw 'Edited theme not persisted' }
    if ($secondNode.label -ne '进程隔离' -or $secondNode.importance -ne 0 -or $secondNode.origin -ne 'EXTRACTED') { throw 'Unedited theme changed' }
    if (@($graph.latestEdges).Count -ne 1) { throw 'Unexpected latest edge count' }
    $edge = @($graph.latestEdges)[0]
    if ($edge.src -ne $firstNode.node_id -or $edge.dst -ne $secondNode.node_id -or $edge.status -ne 'REVOKED' -or $edge.rationale -ne '手动撤销') { throw 'Revoked edge mismatch' }
    if (@($graph.members.'4').Count -ne 2 -or @($graph.members.'4')[0] -ne $firstNode.node_id) { throw 'Scope order not derived from graph' }
    $result.artifacts = @(Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $build 'knowrift.exe'),(Join-Path $build 'knowrift-core.jar'))
    $result.originals = @(Get-FileHash -Algorithm SHA256 -LiteralPath $first,$second)
    $result.state = 'PASS'
    Write-Output "PASS M3 graph desktop evidence $root"
} catch {
    $result.state = 'FAIL'
    $result.error = $_.ToString()
    if ($script:app -and !$script:app.HasExited) {
        try {
            Save-KnowriftScreen 'failure.png'
            Get-KnowriftElements (Get-KnowriftWindow) | ForEach-Object {
                '{0} {1} [{2}]' -f $_.Current.ControlType.ProgrammaticName, $_.Current.Name, $_.Current.AutomationId
            } | Set-Content -LiteralPath (Join-Path $root 'failure-uia.txt') -Encoding UTF8
        } catch {}
    }
    throw
} finally {
    [IO.File]::WriteAllText((Join-Path $root 'run.json'), ($result | ConvertTo-Json -Depth 10), $utf8)
    $env:KNOWRIFT_DEV_CHECK_FIXTURE = $originalFixture
    $env:KNOWRIFT_DEV_WORKSPACE = $originalWorkspace
    if ($script:app) {
        try {
            if (!$script:app.HasExited) {
                [void]$script:app.CloseMainWindow()
                if (!$script:app.WaitForExit(5000)) { Stop-Process -Id $script:app.Id -Force -ErrorAction SilentlyContinue }
            }
        } catch {}
        try { $script:app.Dispose() } catch {}
    }
}
