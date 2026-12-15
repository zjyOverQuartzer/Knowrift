
[CmdletBinding()]
param([Parameter(Mandatory)][string]$BuildDirectory, [Parameter(Mandatory)][string]$EvidenceDirectory)
$OutputEncoding = [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes,System.Drawing,System.Windows.Forms
Add-Type -Namespace Knowrift -Name Window -MemberDefinition '[DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr hwnd, int command); [DllImport("user32.dll")] public static extern bool PrintWindow(IntPtr hwnd, IntPtr hdc, uint flags);'
$build = (Resolve-Path -LiteralPath $BuildDirectory).Path
foreach ($file in 'knowrift.exe','knowrift-core.jar','dev-java.txt') {
    if (!(Test-Path -LiteralPath (Join-Path $build $file) -PathType Leaf)) { throw "Missing $file" }
}
$run = [DateTime]::Now.ToString('yyyyMMdd-HHmmss-ffff')
$root = (New-Item -ItemType Directory -Force -Path (Join-Path $EvidenceDirectory $run)).FullName
$workspace = Join-Path $root 'isolated-workspace'
$testEnv = $env:KNOWRIFT_DEV_WORKSPACE
$script:app = $null
$listener = $null
$first = 'synthetic' + [guid]::NewGuid().ToString('N')
$second = 'synthetic' + [guid]::NewGuid().ToString('N')
$result = [ordered]@{ runId = $run; build = (Split-Path -Leaf $build); sample = 'synthetic'; checks = @() }
$utf8 = [Text.UTF8Encoding]::new($false)

function Get-TestWindow {
    $script:app.Refresh()
    if (!$script:app.HasExited -and $script:app.MainWindowHandle -ne [IntPtr]::Zero) {
        [System.Windows.Automation.AutomationElement]::FromHandle($script:app.MainWindowHandle)
    }
}
function Find-TestControl ([string]$Name, [string]$Type = '*') {
    $window = Get-TestWindow
    if ($window) {
        $window.FindAll([System.Windows.Automation.TreeScope]::Descendants,
            [System.Windows.Automation.Condition]::TrueCondition) | Where-Object {
            $_.Current.Name -like $Name -and $_.Current.ControlType.ProgrammaticName -like $Type
        } | Select-Object -First 1
    }
}
function Wait-TestControl ([scriptblock]$Condition, [string]$Label) {
    $end = [datetime]::UtcNow.AddSeconds(18)
    do {
        try { $found = & $Condition; if ($found) { return $found } }
        catch [System.Windows.Automation.ElementNotAvailableException] {}
        Start-Sleep -Milliseconds 120
    } while ([datetime]::UtcNow -lt $end)
    throw "Timed out waiting for $Label"
}
function Invoke-TestButton ([string]$Name) {
    $element = Wait-TestControl {
        $candidate = Find-TestControl $Name 'ControlType.Button'
        if ($candidate -and $candidate.Current.IsEnabled) { $candidate }
    } $Name
    $element.GetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern).Invoke()
}
function Confirm-TestCost {
    $checkbox = Wait-TestControl { Find-TestControl '*我确认此接收方的本次测试零费用*' 'ControlType.CheckBox' } '零费用确认'
    $pattern = $checkbox.GetCurrentPattern([System.Windows.Automation.TogglePattern]::Pattern)
    if ($pattern.Current.ToggleState -ne [System.Windows.Automation.ToggleState]::Off) { throw 'Confirmation was reused' }
    $pattern.Toggle()
}
function Set-TestText ([string]$Name, [string]$Text) {
    $element = Wait-TestControl { Find-TestControl $Name 'ControlType.Edit' } $Name
    $element.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).SetValue($Text)
}
function Set-TestSecret ([string]$Secret) {
    $select = Wait-TestControl { Find-TestControl 'API Key 操作*' 'ControlType.ComboBox' } '密钥操作'
    $select.GetCurrentPattern([System.Windows.Automation.ExpandCollapsePattern]::Pattern).Expand()
    $option = Wait-TestControl { Find-TestControl '输入新密钥' } '输入新密钥'
    $option.GetCurrentPattern([System.Windows.Automation.SelectionItemPattern]::Pattern).Select()
    $password = Wait-TestControl { Find-TestControl '新的 API Key*' 'ControlType.Edit' } '新的 API Key'
    if (!$password.Current.IsPassword) { throw 'Credential input is not masked' }
    $password.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern).SetValue($Secret)
}
function Save-TestImage ([string]$Name) {
    $bounds = (Get-TestWindow).Current.BoundingRectangle
    $bitmap = [Drawing.Bitmap]::new([int]$bounds.Width, [int]$bounds.Height)
    $graphics = [Drawing.Graphics]::FromImage($bitmap)
    try {
        try { $graphics.CopyFromScreen([int]$bounds.X, [int]$bounds.Y, 0, 0, $bitmap.Size) }
        catch {
            $dc = $graphics.GetHdc()
            try { $printed = [Knowrift.Window]::PrintWindow($script:app.MainWindowHandle, $dc, 2) }
            finally { $graphics.ReleaseHdc($dc) }
            if (!$printed) { $result['captureUnavailable'] = 'Interactive screen and HWND capture were unavailable.'; return }
        }
        $bitmap.Save((Join-Path $root $Name), [Drawing.Imaging.ImageFormat]::Png)
    } finally { $graphics.Dispose(); $bitmap.Dispose() }
}
function Start-TestDesktop {
    $script:app = Start-Process -FilePath (Join-Path $build 'knowrift.exe') -PassThru
    $null = Wait-TestControl { Get-TestWindow } '桌面窗口'
    [void][Knowrift.Window]::ShowWindow($script:app.MainWindowHandle, 3)
    Invoke-TestButton '打开模型设置'
    $null = Wait-TestControl { Find-TestControl '模型设置' } '模型设置'
    if (!(Test-Path -LiteralPath (Join-Path $workspace 'knowrift.sqlite3'))) { throw 'Isolated database absent' }
}
function Stop-TestDesktop {
    if (!$script:app.CloseMainWindow() -or !$script:app.WaitForExit(15000) -or $script:app.ExitCode -ne 0) {
        throw 'Desktop did not stop normally'
    }
    $script:app.Dispose()
    $script:app = $null
}
function Get-TestBlobs {
    Get-ChildItem -LiteralPath (Join-Path $workspace 'credentials/dialogue') -Filter '*.dpapi' -File
}
function Set-TestExpected ([string]$Secret) {
    $digest = [Security.Cryptography.SHA256]::HashData($utf8.GetBytes("Bearer $Secret"))
    [IO.File]::WriteAllText((Join-Path $root 'expected-digest'), [Convert]::ToHexString($digest).ToLowerInvariant(), $utf8)
}

try {
    $env:KNOWRIFT_DEV_WORKSPACE = $workspace
    $receiver = Join-Path $PSScriptRoot 'verify_model_settings.py'
    $listener = Start-Process -FilePath 'py.exe' -ArgumentList @('-3.12','-B','-X','utf8',('"' + $receiver + '"'),
        'receive',('"' + $root + '"')) -WindowStyle Hidden -PassThru
    $address = Wait-TestControl {
        $file = Join-Path $root 'listener-url'
        if (Test-Path -LiteralPath $file -PathType Leaf) {
            Get-Content -LiteralPath $file -Raw -Encoding UTF8
        }
    } '本机测试端'
    if ($address -notmatch '^http://127\.0\.0\.1:[1-9][0-9]+$') { throw 'Receiver URL is outside local fixture' }
    Start-TestDesktop
    Set-TestText '服务商*' 'Fixture'
    Set-TestText 'Base URL*' "$address/v1"
    Set-TestText '模型*' 'fixture'
    Set-TestSecret $first
    Invoke-TestButton '保存模型设置'
    $null = Wait-TestControl { Find-TestControl '*配置版本 1' } '版本 1'
    $initial = @(Get-TestBlobs)
    if ($initial.Count -ne 1 -or (Find-TestControl '新的 API Key*' 'ControlType.Edit')) { throw 'Incorrect first save state' }
    $null = Wait-TestControl { Find-TestControl 'API Key 已配置' } 'API Key 已配置'
    Save-TestImage '01-saved.png'
    $result.checks += 'Version 1 saved with one protected credential and no returned password.'

    Set-TestExpected $first
    Invoke-TestButton '开启主动连接测试'
    $send = Wait-TestControl { Find-TestControl '发送一条测试请求' 'ControlType.Button' } '测试发送'
    if ($send.Current.IsEnabled -or (Test-Path -LiteralPath (Join-Path $root 'receiver.jsonl'))) { throw 'Test could be sent without cost confirmation' }
    $null = Wait-TestControl { Find-TestControl '*将附带已保存的 API Key*' } '密钥提示'
    $result.checks += 'Before each send the page discloses credential use and requires a fresh zero-cost confirmation.'
    Confirm-TestCost
    Invoke-TestButton '发送一条测试请求'
    $null = Wait-TestControl { Find-TestControl '*连接通过*' } '连接通过'
    $result.checks += 'The first explicit test reached the receiver.'

    Set-TestSecret $second
    Invoke-TestButton '保存模型设置'
    $null = Wait-TestControl { Find-TestControl '*配置版本 2' } '版本 2'
    $replacement = @(Get-TestBlobs)
    if ($replacement.Count -ne 1 -or $replacement[0].Name -eq $initial[0].Name) { throw 'Credential rotation did not replace the reference' }
    $null = Wait-TestControl { Find-TestControl '*未测试*' } '新版本未测试'
    $null = Wait-TestControl { Find-TestControl '*旧配置版本 1*' } '旧配置回执'
    Invoke-TestButton '刷新此回执'
    $null = Wait-TestControl { Find-TestControl '*已读取配置版本 1 的回执*' } '已刷新旧配置回执'
    Stop-TestDesktop
    Start-TestDesktop
    $null = Wait-TestControl { Find-TestControl '*配置版本 2' } '重启后版本 2'
    $null = Wait-TestControl { Find-TestControl 'API Key 已配置' } '重启后密钥标记'
    $null = Wait-TestControl { Find-TestControl '开启主动连接测试' } '重启后开关关闭'
    if (Find-TestControl '新的 API Key*' 'ControlType.Edit') { throw 'Credential input persisted unexpectedly' }
    $null = Wait-TestControl { Find-TestControl '*旧配置版本 1*' } '重启保留旧回执'
    Save-TestImage '02-reopened.png'
    $result.checks += 'Credential rotation and restart retained the new configured indicator with testing off.'

    Set-TestExpected $second
    Invoke-TestButton '开启主动连接测试'
    Confirm-TestCost
    Invoke-TestButton '发送一条测试请求'
    $null = Wait-TestControl { Find-TestControl '*连接通过*' } '替换密钥连接通过'
    Save-TestImage '03-controlled-probe.png'

    [IO.File]::WriteAllText((Join-Path $root 'hold'), '', $utf8)
    Confirm-TestCost
    Invoke-TestButton '发送一条测试请求'
    $null = Wait-TestControl { Find-TestControl '*可能已发送，对端是否收到无法确定*' } '超时后保留未知状态'
    [IO.File]::WriteAllText($replacement[0].FullName, 'synthetic invalid encrypted blob', $utf8)
    Confirm-TestCost
    Invoke-TestButton '发送一条测试请求'
    $null = Wait-TestControl { Find-TestControl '*无法读取或解密当前密钥*' } '解密故障诊断'
    Save-TestImage '04-dpapi-error.png'
    Set-TestText 'Base URL*' "$address/revised"
    Invoke-TestButton '保存模型设置'
    $null = Wait-TestControl { Find-TestControl '*接收方已改变*' } '变更接收方须处理凭据'
    $select = Wait-TestControl { Find-TestControl 'API Key 操作*' 'ControlType.ComboBox' } '密钥操作'
    $select.GetCurrentPattern([System.Windows.Automation.ExpandCollapsePattern]::Pattern).Expand()
    $remove = Wait-TestControl { Find-TestControl '删除密钥' } '删除密钥'
    $remove.GetCurrentPattern([System.Windows.Automation.SelectionItemPattern]::Pattern).Select()
    Invoke-TestButton '保存模型设置'
    $null = Wait-TestControl { Find-TestControl '*配置版本 3' } '已保存新接收方'
    $null = Wait-TestControl { Find-TestControl 'API Key 未配置' } '新接收方没有原密钥'
    Stop-TestDesktop
    Start-TestDesktop
    $null = Wait-TestControl { Find-TestControl '*旧配置版本 2*可能已发送*' } '重启后保留旧未知回执'
    $null = Wait-TestControl { Find-TestControl '*未测试*' } '新配置仍未测试'
    Save-TestImage '05-previous-unknown.png'
    $result.checks += 'A changed recipient required removing or replacing the credential. The older unknown receipt survived restart and the precise new version stayed untested.'
    $events = @(Get-Content -LiteralPath (Join-Path $root 'receiver.jsonl') -Encoding UTF8 | ForEach-Object { $_ | ConvertFrom-Json })
    if ($events.Count -ne 3 -or @($events | Where-Object { !$_.fieldsMatch -or !$_.credentialMatches -or $_.path -ne '/v1/chat/completions' }).Count) {
        throw 'Receiver count or redacted request checks did not match'
    }
    $result.checks += 'Three explicit requests matched their own credential, including the held request. Corrupt ciphertext caused a diagnostic and zero further sends.'
    Stop-TestDesktop
    foreach ($file in Get-ChildItem -LiteralPath $root -Recurse -File) {
        $raw = [Text.Encoding]::ASCII.GetString([IO.File]::ReadAllBytes($file.FullName))
        if ($raw.Contains($first) -or $raw.Contains($second)) { throw 'Artifact includes unredacted fixture credential' }
    }
    $result.checks += 'Both generated secrets were absent from output files and database.'
    $result.receiverCount = $events.Count
    $result.status = 'PASS'
} catch {
    $result.status = 'FAIL'
    $result.failure = $_.Exception.Message
    throw
} finally {
    if ($script:app -and !$script:app.HasExited) { [void]$script:app.CloseMainWindow(); [void]$script:app.WaitForExit(15000) }
    if ($listener) {
        [IO.File]::WriteAllText((Join-Path $root 'stop'), '', $utf8)
        if (!$listener.WaitForExit(5000)) { $listener.Kill(); $listener.WaitForExit() }
    }
    $digestPath = Join-Path $root 'expected-digest'
    if (Test-Path -LiteralPath $digestPath -PathType Leaf) { Remove-Item -LiteralPath $digestPath }
    $env:KNOWRIFT_DEV_WORKSPACE = $testEnv
    $result | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath (Join-Path $root 'desktop-result.json') -Encoding UTF8
    Write-Output $root
}
