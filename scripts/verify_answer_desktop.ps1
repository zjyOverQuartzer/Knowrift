# Operate only the synthetic daily session in the EXE launched by verify_materials_desktop.ps1.
function Read-KnowriftAnswer {
    $data = & py.exe -3.12 -B -X utf8 (Join-Path $PSScriptRoot 'verify_answers.py') read (Join-Path $workspace 'knowrift.sqlite3')
    if ($LASTEXITCODE -ne 0) { throw 'Independent answer query failed' }
    return ($data | ConvertFrom-Json)
}
function Read-KnowriftIntent {
    $file = Join-Path $workspace 'answer-intent.dpapi'
    $encrypted = [IO.File]::ReadAllBytes($file)
    if ([Text.Encoding]::UTF8.GetString($encrypted).Contains($text)) { throw 'Journal leaked plaintext' }
    $plain = [Security.Cryptography.ProtectedData]::Unprotect($encrypted,$null,[Security.Cryptography.DataProtectionScope]::CurrentUser)
    try {
        $intent = [Text.Encoding]::UTF8.GetString($plain) | ConvertFrom-Json
        if (!$intent.boot -or $intent.body.confirmedText -ne $text) { throw 'Boot ID or frozen text missing' }
        return $intent.body
    } finally { [Array]::Clear($plain,0,$plain.Length) }
}
function Confirm-KnowriftLocked {
    $editor = Wait-KnowriftUi { Find-KnowriftAnswer } 'locked original'
    $pattern = $editor.GetCurrentPattern([System.Windows.Automation.ValuePattern]::Pattern)
    if (!$pattern.Current.IsReadOnly -or $pattern.Current.Value -ne $text) { throw 'Original not frozen' }
    if (Find-KnowriftButton '确认提交') { throw 'Duplicate submission enabled' }
}
$null = New-Item -ItemType File -Path (Join-Path $workspace 'answer-stop-before-commit')
$submit = Wait-KnowriftUi { Find-KnowriftButton '确认提交' } 'saved answer available'
Invoke-KnowriftButton $submit
$retry = Wait-KnowriftUi { Find-KnowriftButton '重试核心' } 'interrupted before commit'
$result.frozen = Read-KnowriftIntent
$result.before = Read-KnowriftAnswer
if ($result.before.answer -or $result.before.attempt -or $result.before.answer_receipt -or $result.before.outbox) {
    throw 'Partial writes escaped rollback'
}
Confirm-KnowriftLocked
Save-KnowriftScreen '03-before-commit.png'
Invoke-KnowriftButton $retry
$continue = Wait-KnowriftUi { Find-KnowriftButton '继续原提交' } 'explicit continuation required'
Confirm-KnowriftLocked
if ((Read-KnowriftAnswer).answer -ne 0) { throw 'Unrequested resend' }
Save-KnowriftScreen '04-await-continue.png'
if ($VerifyReconciliation) {
    $journal = Join-Path $workspace 'answer-intent.dpapi'
    $scope = [Security.Cryptography.DataProtectionScope]::CurrentUser
    $raw = [Security.Cryptography.ProtectedData]::Unprotect([IO.File]::ReadAllBytes($journal),$null,$scope)
    try { $other = [Text.Encoding]::UTF8.GetString($raw) | ConvertFrom-Json } finally { [Array]::Clear($raw) }
    $other.body.idempotencyKey = [guid]::NewGuid().ToString('N')
    $other.body.confirmedText = '另一提交者的未接收稿'
    Add-Type -Name Clock -Namespace KnowriftCheck -MemberDefinition '[System.Runtime.InteropServices.DllImport("kernel32.dll")] public static extern ulong GetTickCount64();'
    $wait = $result.frozen.deadlineTickMs - [long][KnowriftCheck.Clock]::GetTickCount64() + 500
    if ($wait -gt 61000) { throw 'Unexpected deadline' }
    if ($wait -gt 0) { Start-Sleep -Milliseconds $wait }
    Invoke-KnowriftButton $continue
    $null = Wait-KnowriftUi { Find-KnowriftText '评价未完成，已超时' } 'timed out after manual continuation'
    Confirm-KnowriftLocked
    $result.expired = Read-KnowriftAnswer
    $one = $result.expired
    if ($one.answer -ne 1 -or $one.attempt -ne 1 -or $one.answer_receipt -ne 1 -or $one.outbox -ne 0 -or
        $one.state -ne 'TIMED_OUT' -or $one.submit_key -ne $result.frozen.idempotencyKey -or
        $one.deadline_tick -ne $result.frozen.deadlineTickMs -or $one.duration_ms -ne $result.frozen.answerDurationMs) {
        throw 'Expired answer changed identity, time or dispatched'
    }
    Save-KnowriftScreen '05-expired.png'
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '返回项目' } 'finish timed out intent')
    $null = Wait-KnowriftUi { Find-KnowriftButton '开始日常检验' } 'returned project'
    Stop-KnowriftDesktop
    if (Test-Path -LiteralPath $journal) { throw 'Original journal not cleared' }
    # Only the isolated synthetic journal is recreated. Leave the real accepted SQLite record intact.
    $raw = [Text.Encoding]::UTF8.GetBytes(($other | ConvertTo-Json -Depth 12 -Compress))
    try { [IO.File]::WriteAllBytes($journal,[Security.Cryptography.ProtectedData]::Protect($raw,$null,$scope)) }
    finally { [Array]::Clear($raw) }
    Start-KnowriftDesktop
    $null = Wait-KnowriftUi { Find-KnowriftText '本稿未接收' } 'distinct competing answer'
    $text = $other.body.confirmedText
    Confirm-KnowriftLocked
    if ((Find-KnowriftText '回答已接收') -or (Find-KnowriftButton '继续原提交')) { throw 'Misattributed answer' }
    Save-KnowriftScreen '06-other.png'
    Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '返回项目' } 'end competing intent')
    $null = Wait-KnowriftUi { Find-KnowriftButton '开始日常检验' } 'exit after verified conflict'
    $result.afterConflict = Read-KnowriftAnswer
    if ((Test-Path -LiteralPath $journal) -or
        ($result.expired | ConvertTo-Json -Compress) -ne ($result.afterConflict | ConvertTo-Json -Compress)) {
        throw 'Competing intent retained or changed authoritative answer'
    }
    Stop-KnowriftDesktop
    $result.state = 'PASS'
    $result.steps += 'Expired continuation, simulated different-key DPAPI journal, read-only verification and exit'
    $result.artifacts = @(Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $build 'knowrift.exe'),(Join-Path $build 'knowrift-core.jar'))
    Write-Output "PASS M1-01.3 reconciliation $root"
    return
}
# Recreate the whole webview and host while the original frozen intent is still unresolved.
Stop-KnowriftDesktop
Start-KnowriftDesktop
$result.restartedProcessId = $script:app.Id
$continue = Wait-KnowriftUi { Find-KnowriftButton '继续原提交' } 'restored intent after host restart'
Confirm-KnowriftLocked
if ((Read-KnowriftAnswer).answer -ne 0) { throw 'Host restart automatically resent the answer' }
Save-KnowriftScreen '04b-host-restart.png'
$null = New-Item -ItemType File -Path (Join-Path $workspace 'answer-stop-after-commit')
Invoke-KnowriftButton $continue
$retry = Wait-KnowriftUi { Find-KnowriftButton '重试核心' } 'interrupted after commit'
$again = Read-KnowriftIntent
if (($again | ConvertTo-Json -Compress) -ne ($result.frozen | ConvertTo-Json -Compress)) {
    throw 'Resend replaced original parameters'
}
$result.committed = Read-KnowriftAnswer
Confirm-KnowriftLocked
Save-KnowriftScreen '05-after-commit.png'
Invoke-KnowriftButton $retry
$null = Wait-KnowriftUi { Find-KnowriftText '回答已接收' } 'recovered receipt'
Confirm-KnowriftLocked
$result.resolved = Read-KnowriftAnswer
if (($result.committed | ConvertTo-Json -Compress) -ne ($result.resolved | ConvertTo-Json -Compress)) {
    throw 'Read-only receipt query changed records'
}
$one = $result.resolved
if ($one.answer -ne 1 -or $one.attempt -ne 1 -or $one.answer_receipt -ne 1 -or $one.outbox -ne 1 -or
    $one.state -ne 'QUEUED' -or $one.kind -ne 'EVALUATE' -or $one.outbox_state -ne 'PENDING' -or
    $one.duration_ms -ne $result.frozen.answerDurationMs -or $one.start_tick -ne $result.frozen.submittedAtTickMs -or
    $one.deadline_tick -ne $result.frozen.deadlineTickMs -or $one.submit_key -ne $result.frozen.idempotencyKey -or
    $one.confirmed_text -ne $text -or $one.cv -ne ($result.before.cv+1) -or $one.cp -ne ($result.before.cp+1)) {
    throw 'Final receipt, count or frozen time mismatch'
}
if (Find-KnowriftText '正在核对连接') { throw 'Stale disconnect notice after confirmed receipt' }
Save-KnowriftScreen '06-resolved.png'
Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '返回项目' } 'finish verified intent')
$null = Wait-KnowriftUi { Find-KnowriftButton '开始日常检验' } 'returned project'
if (Test-Path -LiteralPath (Join-Path $workspace 'answer-intent.dpapi')) { throw 'Resolved journal retained' }
Stop-KnowriftDesktop
$result.state = 'PASS'
$result.steps += 'Submit button, process interrupted before and after commit, manual continuation, read-only recovery'
$result.artifacts = @(Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $build 'knowrift.exe'),(Join-Path $build 'knowrift-core.jar'))
Write-Output "PASS M1-01.3 real EXE evidence $root"
