
[CmdletBinding()]
param([Parameter(Mandatory)][string]$BuildDirectory, [Parameter(Mandatory)][string]$EvidenceDirectory, [switch]$LegacySingleSettings)
$OutputEncoding = [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$ErrorActionPreference = 'Stop'
$ProfileList = !$LegacySingleSettings
Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes,System.Drawing,System.Windows.Forms
Add-Type -Namespace Knowrift -Name Window -MemberDefinition '[DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr hwnd, int command); [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr hwnd); [DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr hwnd,IntPtr after,int x,int y,int width,int height,uint flags); [DllImport("user32.dll")] public static extern bool PrintWindow(IntPtr hwnd, IntPtr hdc, uint flags);'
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
    $pattern = $null
    if ($element.TryGetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern, [ref]$pattern)) {
        $pattern.Invoke()
    } elseif ($element.TryGetCurrentPattern([System.Windows.Automation.ExpandCollapsePattern]::Pattern, [ref]$pattern)) {
        if ($pattern.Current.ExpandCollapseState -eq [System.Windows.Automation.ExpandCollapseState]::Collapsed) { $pattern.Expand() }
        else { $pattern.Collapse() }
    } elseif ($element.TryGetCurrentPattern([System.Windows.Automation.TogglePattern]::Pattern, [ref]$pattern)) {
        $pattern.Toggle()
    } else { throw "No supported automation pattern for $Name" }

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
    if ($ProfileList) {
        [void][Knowrift.Window]::SetForegroundWindow($script:app.MainWindowHandle)
        $select.SetFocus()
        [Windows.Forms.SendKeys]::SendWait('{HOME}{DOWN}{ENTER}')
    } else {
        $select.GetCurrentPattern([System.Windows.Automation.ExpandCollapsePattern]::Pattern).Expand()
        $option = Wait-TestControl { Find-TestControl '输入新密钥' } '输入新密钥'
        $option.GetCurrentPattern([System.Windows.Automation.SelectionItemPattern]::Pattern).Select()
    }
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
    if ($ProfileList) {
        Start-TestDesktop
        $null = Wait-TestControl { Find-TestControl '还没有 API 配置' } 'empty API list'
        if (Find-TestControl '服务商*' 'ControlType.Edit') { throw 'Edit form shown on list' }
        foreach ($entry in @(@('主配置',$first), @('备用配置',$second), @('其他接口',''))) {
            Invoke-TestButton '新增 API'
            Set-TestText '配置名称*' $entry[0]
            if ($entry[1]) {
                Set-TestText '服务商*' 'DeepSeek'
                Set-TestText 'Base URL*' 'https://api.deepseek.com'
                Set-TestText '模型*' 'deepseek-flash'
                Set-TestSecret $entry[1]
            } else {
                Set-TestText '服务商*' 'Other'
                Set-TestText 'Base URL*' 'https://example.invalid'
                Set-TestText '模型*' 'other'
            }
            Invoke-TestButton '保存模型设置'
            $null = Wait-TestControl { Find-TestControl "编辑 · $($entry[0])" 'ControlType.Button' } "saved $($entry[0])"
        }
        if (Find-TestControl '*当前使用*') { throw 'Creating a profile automatically activated it' }
        if (Find-TestControl '设为当前 · 其他接口') { throw 'Unsupported API could be selected' }
        $null = Wait-TestControl { Find-TestControl '*暂不支持真实练习*' } 'unsupported profile label'
        Invoke-TestButton '设为当前 · 主配置'
        $null = Wait-TestControl { Find-TestControl '*当前使用*' } 'selected status'
        Save-TestImage '01-model-list.png'
        Invoke-TestButton '编辑 · 主配置'
        $null = Wait-TestControl { Find-TestControl '服务商*' 'ControlType.Edit' } 'edit form'
        $null = Wait-TestControl { Find-TestControl '主动连接测试' } 'explicit probe section'
        Save-TestImage '02-model-edit.png'
        Invoke-TestButton '返回列表'
        $null = Wait-TestControl {
            $button = Find-TestControl '编辑 · 主配置' 'ControlType.Button'
            if ($button -and $button.Current.HasKeyboardFocus) { $button }
        } 'focus restored to the edited row'
        [void][Knowrift.Window]::ShowWindow($script:app.MainWindowHandle,9)
        [void][Knowrift.Window]::SetWindowPos($script:app.MainWindowHandle,[IntPtr]::Zero,80,80,780,700,4)
        Start-Sleep -Milliseconds 500
        Save-TestImage '03-model-list-narrow.png'
        [void][Knowrift.Window]::ShowWindow($script:app.MainWindowHandle,3)
        Invoke-TestButton '编辑 · 备用配置'
        Set-TestText '配置名称*' '临时修改'
        Invoke-TestButton '返回列表'
        $dialog = Wait-TestControl { Find-TestControl '*放弃未保存的修改*' } 'discard confirmation'
        $dialogOk = Wait-TestControl {
            Find-TestControl '确定' 'ControlType.Button'
            if (!(Find-TestControl '确定' 'ControlType.Button')) { Find-TestControl 'OK' 'ControlType.Button' }
        } 'discard action'
        $dialogOk.GetCurrentPattern([Windows.Automation.InvokePattern]::Pattern).Invoke()
        Invoke-TestButton '编辑 · 备用配置'
        $original = Wait-TestControl { Find-TestControl '配置名称*' 'ControlType.Edit' } 'discarded field'
        if ($original.GetCurrentPattern([Windows.Automation.ValuePattern]::Pattern).Current.Value -ne '备用配置') {
            throw 'Discarded draft was persisted'
        }
        Set-TestText '配置名称*' '备用改名'
        Invoke-TestButton '保存模型设置'
        Invoke-TestButton '设为当前 · 备用改名'
        $null = Wait-TestControl { Find-TestControl '设为当前 · 主配置' 'ControlType.Button' } 'switched status'
        $blobs = @(Get-TestBlobs)
        if ($blobs.Count -ne 2) { throw 'Inactive credential was removed' }
        Stop-TestDesktop
        Start-TestDesktop
        $null = Wait-TestControl { Find-TestControl '设为当前 · 主配置' 'ControlType.Button' } 'persisted active selection'
        if (Find-TestControl '设为当前 · 备用改名' 'ControlType.Button') { throw 'Active selection did not persist' }
        Invoke-TestButton '设为当前 · 主配置'
        $null = Wait-TestControl { Find-TestControl '设为当前 · 备用改名' 'ControlType.Button' } 'inactive key can be decrypted again'
        if (@(Get-TestBlobs).Count -ne 2) { throw 'Protected credentials did not persist' }
        Stop-TestDesktop
        $result.checks += 'List first, three independently saved configurations, unsupported configuration blocked, in-form edit, explicit switching, restart and both protected keys retained.'
        $result.status = 'PASS'
        Write-Output "PASS model profile list $root"
        return
    }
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
    if ($ProfileList -and $script:app -and !$script:app.HasExited) {
        try { Save-TestImage 'failure.png' } catch {}
        try {
            (Get-TestWindow).FindAll([Windows.Automation.TreeScope]::Descendants,[Windows.Automation.Condition]::TrueCondition) |
              ForEach-Object { "$($_.Current.ControlType.ProgrammaticName) $($_.Current.Name)" } |
              Set-Content -LiteralPath (Join-Path $root 'failure-uia.txt') -Encoding UTF8
        } catch {}
    }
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
