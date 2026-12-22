$name = '图片识别演示.md'
Select-KnowriftFile (Join-Path $build $name) 0
$null = Wait-KnowriftUi { Find-KnowriftText '找不到图片（第 7 行）' } 'missing local image' 180
$null = Wait-KnowriftUi { Find-KnowriftText '图片可预览，内容未提取（第 6 行）' } 'blank local image'
$file = Wait-KnowriftUi {
    Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
        $_.Current.Name -like "$name*" -and $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Button'
    } | Select-Object -First 1
} 'file details'
Invoke-KnowriftButton $file
$null = Wait-KnowriftUi { Find-KnowriftText '原文第 5 行的图片' } 'rendered preview image'
Save-KnowriftScreen '01-local-preview.png'
Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '关闭详情' } 'close file details')
$checkbox = Wait-KnowriftUi {
    Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
        $_.Current.Name -like "$name · *" -and $_.Current.IsEnabled -and
        $_.Current.ControlType.ProgrammaticName -eq 'ControlType.CheckBox'
    } | Select-Object -First 1
} 'include OCR Markdown'
$checkbox.GetCurrentPattern([Windows.Automation.TogglePattern]::Pattern).Toggle()
Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '保存资料范围' } 'save OCR material')
$input = Wait-KnowriftUi {
    Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
        $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Edit' -and $_.Current.Name -match '检索词|输入要查找的概念'
    } | Select-Object -First 1
} 'search field'
$input.GetCurrentPattern([Windows.Automation.ValuePattern]::Pattern).SetValue('量子灯塔')
Invoke-KnowriftButton (Wait-KnowriftUi { Find-KnowriftButton '搜索' } 'search OCR text')
$hit = Wait-KnowriftUi {
    Get-KnowriftElements (Get-KnowriftWindow) | Where-Object {
        $_.Current.ControlType.ProgrammaticName -eq 'ControlType.ListItem' -and
        $_.Current.Name -like "$name · 原文第 5 行 · 图片 1 OCR*"
    } | Select-Object -First 1
} 'OCR search result with original reference line' 180
$null = Wait-KnowriftUi {
    Get-KnowriftElements $hit | Where-Object {
        $_.Current.Name -eq '原文第 5 行的图片' -and $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Image'
    } | Select-Object -First 1
} 'OCR preview inside search result'
$source = Get-KnowriftElements $hit | Where-Object {
    $_.Current.Name -eq '回看原文位置' -and $_.Current.ControlType.ProgrammaticName -eq 'ControlType.Button'
} | Select-Object -First 1
if (!$source) { throw 'OCR result has no evidence action' }
Invoke-KnowriftButton $source
$null = Wait-KnowriftUi { Find-KnowriftText '图片 OCR · 原文第 5 行 · 图片 1' } 'OCR source reference'
$null = Wait-KnowriftUi { Find-KnowriftText '量子灯塔使用蓝色光束' } 'recognized text'
Save-KnowriftScreen '02-ocr-retrieval.png'
Stop-KnowriftDesktop
$result.steps += 'Native picker imported a Markdown with recognized, preview-only and missing images. The EXE rendered the local preview and returned the image-only phrase with original line 5.'
$result.state = 'PASS'
