# 生成 macOS 风格 xfwm4 窗口主题（1.15.0）
# 尺寸按 1.33x 缩放（平板 2560×1600 / 128dpi 对应）：标题栏 48px、交通灯 16px
param(
    [int]$TitleH = 48,
    [int]$Corner = 12,
    [double]$Scale = 1.3333
)
Add-Type -AssemblyName System.Drawing

$root = Split-Path -Parent $PSScriptRoot
$out = Join-Path $root 'app\src\main\assets\runtime\mac-theme'
New-Item -ItemType Directory -Force -Path $out | Out-Null

function New-Bitmap([int]$w, [int]$h) {
    $b = New-Object System.Drawing.Bitmap($w, $h, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
    return $b
}

function Save-Png($bmp, [string]$name) {
    $p = Join-Path $out $name
    $bmp.Save($p, [System.Drawing.Imaging.ImageFormat]::Png)
    $bmp.Dispose()
}

# 圆角矩形路径
function New-RoundRect([double]$x, [double]$y, [double]$w, [double]$h, [double]$r) {
    $p = New-Object System.Drawing.Drawing2D.GraphicsPath
    $d = $r * 2
    $p.AddArc($x, $y, $d, $d, 180, 90)
    $p.AddArc($x + $w - $d, $y, $d, $d, 270, 90)
    $p.AddArc($x + $w - $d, $y + $h - $d, $d, $d, 0, 90)
    $p.AddArc($x, $y + $h - $d, $d, $d, 90, 90)
    $p.CloseFigure()
    return $p
}

# ---------------------------------------------------------------- 标题栏
# 活动窗口：深色半透明 #2B2F36 → #22262B；非活动：#33373D 更灰
foreach ($state in @('active', 'inactive')) {
    if ($state -eq 'active') { $c1 = '#3A404A'; $c2 = '#262A31' } else { $c1 = '#3B3F46'; $c2 = '#31343A' }
    # 中间平铺块
    foreach ($n in 1..5) {
        $b = New-Bitmap 8 $TitleH
        $g = [System.Drawing.Graphics]::FromImage($b)
        $g.SmoothingMode = 'None'
        $br = New-Object System.Drawing.Drawing2D.LinearGradientBrush(
            (New-Object System.Drawing.Point(0, 0)), (New-Object System.Drawing.Point(0, $TitleH)),
            [System.Drawing.ColorTranslator]::FromHtml($c1), [System.Drawing.ColorTranslator]::FromHtml($c2))
        $g.FillRectangle($br, 0, 0, 8, $TitleH)
        $br.Dispose(); $g.Dispose()
        Save-Png $b "title-$n-$state.png"
    }
    # 左上 / 右上圆角
    foreach ($side in @('top-left', 'top-right')) {
        $w = $Corner; $h = $TitleH
        $b = New-Bitmap $w $h
        $g = [System.Drawing.Graphics]::FromImage($b)
        $g.SmoothingMode = 'AntiAlias'
        $path = New-RoundRect 0 0 ($w * 2) ($h * 2) ($Corner * 2)
        $br = New-Object System.Drawing.Drawing2D.LinearGradientBrush(
            (New-Object System.Drawing.Point(0, 0)), (New-Object System.Drawing.Point(0, $h)),
            [System.Drawing.ColorTranslator]::FromHtml($c1), [System.Drawing.ColorTranslator]::FromHtml($c2))
        if ($side -eq 'top-left') { $g.SetClip((New-Object System.Drawing.Rectangle(0, 0, $w, $h))); $g.TranslateTransform(0, 0) }
        else { $g.SetClip((New-Object System.Drawing.Rectangle(0, 0, $w, $h))); $g.TranslateTransform(-$w, 0) }
        $g.FillPath($br, $path)
        $br.Dispose(); $path.Dispose(); $g.Dispose()
        Save-Png $b "$side-$state.png"
    }
    # 左右边框
    foreach ($side in @('left', 'right')) {
        $b = New-Bitmap 4 $TitleH
        $g = [System.Drawing.Graphics]::FromImage($b)
        $g.Clear([System.Drawing.ColorTranslator]::FromHtml('#262A31'))
        $g.Dispose()
        Save-Png $b "$side-$state.png"
    }
    # 底部与下角
    $b = New-Bitmap 8 4
    $g = [System.Drawing.Graphics]::FromImage($b)
    $g.Clear([System.Drawing.ColorTranslator]::FromHtml('#262A31'))
    $g.Dispose()
    Save-Png $b "bottom-$state.png"
    foreach ($side in @('bottom-left', 'bottom-right')) {
        $w = $Corner; $h = 4 + $Corner
        $b = New-Bitmap $w $h
        $g = [System.Drawing.Graphics]::FromImage($b)
        $g.SmoothingMode = 'AntiAlias'
        $path = New-RoundRect 0 0 ($w * 2) ($h * 2) ($Corner * 2)
        $br = New-Object System.Drawing.SolidBrush ([System.Drawing.ColorTranslator]::FromHtml('#262A31'))
        $g.SetClip((New-Object System.Drawing.Rectangle(0, 0, $w, $h)))
        if ($side -eq 'bottom-right') { $g.TranslateTransform(-$w, -$h) }
        else { $g.TranslateTransform(0, -$h) }
        $g.FillPath($br, $path)
        $br.Dispose(); $path.Dispose(); $g.Dispose()
        Save-Png $b "$side-$state.png"
    }
}

# ---------------------------------------------------------------- 交通灯按钮
# 直径 16px（=12 * 1.33），居中；prelight 亮一点，pressed 暗一点并带内圈
$btn = [int][math]::Round(36 * $Scale)     # 48
$dot = [int][math]::Round(12 * $Scale)     # 16
$lights = @{
    'close'    = @('#FF5F57', '#E0443E', '#B93A34')
    'hide'     = @('#FEBC2E', '#DEA123', '#B98619')
    'maximize' = @('#28C840', '#1FA533', '#17862A')
    'shade'    = @('#8E959E', '#7A828B', '#666D75')
    'stick'    = @('#8E959E', '#7A828B', '#666D75')
    'menu'     = @('#8E959E', '#7A828B', '#666D75')
}
foreach ($name in $lights.Keys) {
    $colors = $lights[$name]
    foreach ($st in @('active', 'inactive', 'prelight', 'pressed')) {
        # inactive 的按钮画成灰色描边（macOS 非活动窗口交通灯变灰）
        if ($st -eq 'inactive') { $fill = '#4A4E55' } else { $fill = $colors[0] }
        if ($st -eq 'prelight') { $fill = $colors[1] }
        if ($st -eq 'pressed') { $fill = $colors[2] }
        $b = New-Bitmap $btn $btn
        $g = [System.Drawing.Graphics]::FromImage($b)
        $g.SmoothingMode = 'AntiAlias'
        $g.Clear([System.Drawing.Color]::Transparent)
        if ($st -ne 'inactive') {
            $cx = ($btn - $dot) / 2; $cy = ($btn - $dot) / 2
            $br = New-Object System.Drawing.SolidBrush ([System.Drawing.ColorTranslator]::FromHtml($fill))
            $g.FillEllipse($br, $cx, $cy, $dot, $dot)
            # 高光
            $hi = New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::FromArgb(60, 255, 255, 255))
            $g.FillEllipse($hi, $cx + 2, $cy + 1, ($dot / 2), ($dot / 3))
            $hi.Dispose(); $br.Dispose()
        } else {
            $cx = ($btn - $dot) / 2; $cy = ($btn - $dot) / 2
            $br = New-Object System.Drawing.SolidBrush ([System.Drawing.ColorTranslator]::FromHtml($fill))
            $g.FillEllipse($br, $cx, $cy, $dot, $dot)
            $br.Dispose()
        }
        $g.Dispose()
        Save-Png $b "$name-$st.png"
    }
    # toggled 变体（最大化/阴影切换态）
    foreach ($st in @('toggled-active', 'toggled-inactive', 'toggled-prelight', 'toggled-pressed')) {
        Copy-Item (Join-Path $out "$name-active.png") (Join-Path $out "$name-$st.png") -Force
    }
}

# ---------------------------------------------------------------- themerc
$theme = @"
# LinuxBox · macOS 风格窗口主题（1.15.0，按 1.33x 生成）
active_text_color=#F2F4F8
active_text_shadow_color=#000000
inactive_text_color=#B9BEC7
inactive_text_shadow_color=#000000
title_shadow_active=false
title_shadow_inactive=false
full_width_title=true
title_vertical_offset_active=2
title_vertical_offset_inactive=2
button_offset=8
button_spacing=2
maximized_offset=0
shadow_delta_height=6
shadow_delta_width=12
shadow_delta_x=0
shadow_delta_y=-12
shadow_opacity=58
show_app_icon=false
show_popup_shadow=true
"@
Set-Content -LiteralPath (Join-Path $out 'themerc') -Value $theme -Encoding ASCII

Get-ChildItem $out -Filter *.png | Measure-Object -Property Length -Sum |
    ForEach-Object { "theme png: $($_.Count) 个, 共 $([math]::Round($_.Sum/1KB,1)) KB -> $out" }
