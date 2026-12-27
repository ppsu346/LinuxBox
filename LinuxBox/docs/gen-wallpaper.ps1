# 生成 macOS 风格壁纸（2560×1600，三套系统各一张）
# 做法：深色斜向渐变 + 大范围低透明环境光 + 多条弯曲光带（多层描边模拟发光）
Add-Type -AssemblyName System.Drawing
$root = Split-Path -Parent $PSScriptRoot
$out = Join-Path $root 'app\src\main\assets\runtime'
$W = 2560; $H = 1600

function Save-Jpg($bmp, [string]$name) {
    $enc = [System.Drawing.Imaging.ImageCodecInfo]::GetImageEncoders() | Where-Object { $_.MimeType -eq 'image/jpeg' }
    $ps = New-Object System.Drawing.Imaging.EncoderParameters(1)
    $ps.Param[0] = New-Object System.Drawing.Imaging.EncoderParameter([System.Drawing.Imaging.Encoder]::Quality, [long]92)
    $bmp.Save((Join-Path $out $name), $enc, $ps)
    $bmp.Dispose()
}

function Add-Glow($g, [double]$cxp, [double]$cyp, [double]$rp, [string]$hex, [int]$alpha) {
    $cx = [int]($cxp * $W); $cy = [int]($cyp * $H); $rad = [int]($rp * $W)
    $path = New-Object System.Drawing.Drawing2D.GraphicsPath
    $path.AddEllipse($cx - $rad, $cy - $rad, $rad * 2, $rad * 2)
    $col = [System.Drawing.ColorTranslator]::FromHtml($hex)
    $pgb = New-Object System.Drawing.Drawing2D.PathGradientBrush($path)
    $pgb.CenterPoint = New-Object System.Drawing.PointF($cx, $cy)
    $pgb.CenterColor = [System.Drawing.Color]::FromArgb($alpha, $col)
    $pgb.SurroundColors = @([System.Drawing.Color]::FromArgb(0, $col))
    $pgb.FocusScales = New-Object System.Drawing.PointF(0.02, 0.02)
    $g.FillPath($pgb, $path)
    $pgb.Dispose(); $path.Dispose()
}

function Add-Ribbon($g, [string]$hex, [string]$pts, [double]$thick) {
    $nums = $pts.Split(',') | ForEach-Object { [double]$_.Trim() }
    $arr = New-Object 'System.Collections.Generic.List[System.Drawing.PointF]'
    for ($i = 0; $i -lt $nums.Count; $i += 2) {
        $arr.Add((New-Object System.Drawing.PointF([float]($nums[$i] * $W), [float]($nums[$i + 1] * $H))))
    }
    $curve = New-Object System.Drawing.Drawing2D.GraphicsPath
    $curve.AddCurve($arr.ToArray(), 0.6)
    $col = [System.Drawing.ColorTranslator]::FromHtml($hex)
    $layers = @(
        @{ w = 22.0 * $thick; a = 6 }, @{ w = 14.0 * $thick; a = 9 },
        @{ w = 8.0 * $thick; a = 14 }, @{ w = 4.4 * $thick; a = 22 },
        @{ w = 2.4 * $thick; a = 36 }, @{ w = 1.2 * $thick; a = 62 },
        @{ w = 0.5 * $thick; a = 110 }
    )
    foreach ($l in $layers) {
        $pen = New-Object System.Drawing.Pen ([System.Drawing.Color]::FromArgb([int]$l.a, $col)), ([float]$l.w)
        $pen.StartCap = 'Round'; $pen.EndCap = 'Round'; $pen.LineJoin = 'Round'
        $g.DrawPath($pen, $curve)
        $pen.Dispose()
    }
    $curve.Dispose()
}

function New-Wallpaper([string]$name, [string]$bg1, [string]$bg2, [string]$accent) {
    $b = New-Object System.Drawing.Bitmap($W, $H, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
    $g = [System.Drawing.Graphics]::FromImage($b)
    $g.SmoothingMode = 'AntiAlias'
    $g.CompositingQuality = 'HighQuality'
    $r = New-Object System.Drawing.Rectangle(0, 0, $W, $H)
    $br = New-Object System.Drawing.Drawing2D.LinearGradientBrush($r,
        [System.Drawing.ColorTranslator]::FromHtml($bg1), [System.Drawing.ColorTranslator]::FromHtml($bg2), 30.0)
    $g.FillRectangle($br, $r)
    $br.Dispose()

    Add-Glow $g 0.96 0.98 0.50 '#0B1636' 90
    Add-Glow $g 0.02 0.02 0.50 '#0A1130' 90

    Add-Ribbon $g $accent '0.00,0.98, 0.22,0.80, 0.46,0.52, 0.70,0.34, 1.00,0.10' 1.0
    Add-Ribbon $g $accent '0.00,0.70, 0.26,0.60, 0.52,0.66, 0.78,0.44, 1.00,0.30' 0.65
    Add-Ribbon $g $accent '0.00,0.46, 0.30,0.40, 0.58,0.24, 0.82,0.18, 1.00,0.06' 0.45

    # 四周轻微暗角
    $vig = New-Object System.Drawing.Drawing2D.GraphicsPath
    $vig.AddEllipse([float](-0.25 * $W), [float](-0.35 * $H), [float](1.5 * $W), [float](1.7 * $H))
    $vbr = New-Object System.Drawing.Drawing2D.PathGradientBrush($vig)
    $vbr.CenterColor = [System.Drawing.Color]::FromArgb(0, 0, 0, 0)
    $vbr.SurroundColors = @([System.Drawing.Color]::FromArgb(120, 0, 0, 0))
    $g.SetClip($r)
    $g.FillPath($vbr, $vig)
    $vbr.Dispose(); $vig.Dispose()
    $g.Dispose()
    Save-Jpg $b $name
}

function Gen-Set([int]$w, [int]$h, [string]$suffix) {
    $script:W = $w
    $script:H = $h
    New-Wallpaper "wallpaper$suffix.jpg" '#0B1226' '#04060E' '#F88825'
    New-Wallpaper "wallpaper-mint$suffix.jpg" '#05160F' '#030A08' '#3FCE86'
    New-Wallpaper "wallpaper-cachy$suffix.jpg" '#04121E' '#02060C' '#3FC8F0'
}

# 横屏（2560×1600）与竖屏（1600×2560）各一套，平板转过来就是竖版壁纸
Gen-Set 2560 1600 ''
Gen-Set 1600 2560 '-p'

Get-ChildItem $out -Filter 'wallpaper*.jpg' | ForEach-Object { "$($_.Name) $([math]::Round($_.Length/1KB,1)) KB" }


