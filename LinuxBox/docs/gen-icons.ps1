Add-Type -AssemblyName System.Drawing

$outDir = Join-Path (Split-Path -Parent $PSScriptRoot) 'app\src\main\assets\runtime'
if (-not (Test-Path $outDir)) { New-Item -ItemType Directory -Path $outDir | Out-Null }

function New-RoundedPath([single]$x, [single]$y, [single]$w, [single]$h, [single]$r) {
  $p = New-Object System.Drawing.Drawing2D.GraphicsPath
  $d = $r * 2
  $p.AddArc($x, $y, $d, $d, 180, 90)
  $p.AddArc($x + $w - $d, $y, $d, $d, 270, 90)
  $p.AddArc($x + $w - $d, $y + $h - $d, $d, $d, 0, 90)
  $p.AddArc($x, $y + $h - $d, $d, $d, 90, 90)
  $p.CloseFigure()
  return $p
}

function New-Icon([string]$file, [string]$c1, [string]$c2, [scriptblock]$glyph) {
  $S = 256
  $bmp = New-Object System.Drawing.Bitmap($S, $S)
  $bmp.SetResolution(96, 96)
  $g = [System.Drawing.Graphics]::FromImage($bmp)
  $g.SmoothingMode = 'AntiAlias'
  $g.TextRenderingHint = 'AntiAliasGridFit'
  $g.Clear([System.Drawing.Color]::Transparent)

  $path = New-RoundedPath 8 8 240 240 54
  $brush = New-Object System.Drawing.Drawing2D.LinearGradientBrush(
    (New-Object System.Drawing.Point(8, 8)),
    (New-Object System.Drawing.Point(248, 248)),
    [System.Drawing.ColorTranslator]::FromHtml($c1),
    [System.Drawing.ColorTranslator]::FromHtml($c2))
  $g.FillPath($brush, $path)

  # 顶部高光
  $hl = New-RoundedPath 8 8 240 120 54
  $hlBrush = New-Object System.Drawing.Drawing2D.LinearGradientBrush(
    (New-Object System.Drawing.Point(8, 8)),
    (New-Object System.Drawing.Point(8, 130)),
    [System.Drawing.Color]::FromArgb(46, 255, 255, 255),
    [System.Drawing.Color]::FromArgb(0, 255, 255, 255))
  $g.FillPath($hlBrush, $hl)

  & $glyph $g

  $g.Dispose()
  $bmp.Save((Join-Path $outDir $file), [System.Drawing.Imaging.ImageFormat]::Png)
  $bmp.Dispose()
  Write-Output "ok $file"
}

$white = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::White)
$shadow = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(60, 0, 0, 0))

# 浏览器：地球（蓝底 + 白色经纬线）
New-Icon 'dock-web.png' '#57C1FF' '#1558C8' {
  param($g)
  $pen = New-Object System.Drawing.Pen([System.Drawing.Color]::White, 13)
  $g.DrawEllipse($pen, 58, 58, 140, 140)
  $g.DrawLine($pen, 58, 128, 198, 128)
  $pen2 = New-Object System.Drawing.Pen([System.Drawing.Color]::White, 10)
  $g.DrawEllipse($pen2, 96, 58, 64, 140)
  $pen3 = New-Object System.Drawing.Pen([System.Drawing.Color]::White, 8)
  $g.DrawArc($pen3, 62, 76, 132, 104, 200, 140)
  $g.DrawArc($pen3, 62, 76, 132, 104, 20, 140)
}

# 代码：VS Code 风格蓝色底 + 白色 </> 尖括号
New-Icon 'dock-code.png' '#3AA0FF' '#1258C8' {
  param($g)
  $pen = New-Object System.Drawing.Pen([System.Drawing.Color]::White, 18)
  $pen.StartCap = 'Round'; $pen.EndCap = 'Round'; $pen.LineJoin = 'Round'
  $g.DrawLine($pen, 98, 78, 56, 128)
  $g.DrawLine($pen, 56, 128, 98, 178)
  $g.DrawLine($pen, 158, 78, 200, 128)
  $g.DrawLine($pen, 200, 128, 158, 178)
  $pen2 = New-Object System.Drawing.Pen([System.Drawing.Color]::White, 14)
  $pen2.StartCap = 'Round'; $pen2.EndCap = 'Round'
  $g.DrawLine($pen2, 140, 70, 116, 186)
}

# 启动台：3x3 白点
New-Icon 'dock-app.png' '#6E7B8B' '#414C5A' {
  param($g)
  for ($r = 0; $r -lt 3; $r++) {
    for ($c = 0; $c -lt 3; $c++) {
      $x = 58 + $c * 64; $y = 58 + $r * 64
      $g.FillEllipse($white, $x, $y, 44, 44)
    }
  }
}

# 文件：蓝色文件夹
New-Icon 'dock-files.png' '#5FB7FF' '#1E6FE0' {
  param($g)
  $tab = New-RoundedPath 48 72 88 34 12
  $g.FillPath($white, $tab)
  $body = New-RoundedPath 44 92 168 96 20
  $g.FillPath($white, $body)
  $cut = New-RoundedPath 44 108 168 80 18
  $g.FillPath((New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(230,255,255,255))), $cut)
}

# 终端：深色窗口 + >_
New-Icon 'dock-term.png' '#3A3F4B' '#171A20' {
  param($g)
  $win = New-RoundedPath 40 62 176 132 18
  $g.FillPath($white, $win)
  $inner = New-RoundedPath 52 74 152 108 12
  $g.FillPath((New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255,18,20,26))), $inner)
  $pen = New-Object System.Drawing.Pen([System.Drawing.Color]::FromArgb(255,90,220,140), 13)
  $pen.StartCap = 'Round'; $pen.EndCap = 'Round'; $pen.LineJoin = 'Round'
  $g.DrawLine($pen, 74, 100, 104, 126)
  $g.DrawLine($pen, 104, 126, 74, 152)
  $pen2 = New-Object System.Drawing.Pen([System.Drawing.Color]::White, 13)
  $pen2.StartCap = 'Round'; $pen2.EndCap = 'Round'
  $g.DrawLine($pen2, 118, 154, 158, 154)
}

# 软件：白色礼包/盒子
New-Icon 'dock-soft.png' '#FF9F45' '#F2701E' {
  param($g)
  $box = New-RoundedPath 46 96 164 104 18
  $g.FillPath($white, $box)
  $lid = New-RoundedPath 40 66 176 34 14
  $g.FillPath($white, $lid)
  $band = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255,242,112,30))
  $g.FillRectangle($band, 116, 66, 24, 134)
  $g.FillEllipse($band, 92, 44, 34, 30)
  $g.FillEllipse($band, 130, 44, 34, 30)
}

# 设置：齿轮
New-Icon 'dock-set.png' '#8C93A1' '#4B5361' {
  param($g)
  $cx = 128.0; $cy = 128.0
  $g.TranslateTransform($cx, $cy)
  for ($i = 0; $i -lt 8; $i++) {
    $g.RotateTransform(45)
    $g.FillRectangle($white, -13, -92, 26, 34)
  }
  $g.ResetTransform()
  $g.FillEllipse($white, 62, 62, 132, 132)
  $hole = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255,90,98,110))
  $g.FillEllipse($hole, 104, 104, 48, 48)
}

# 计算器：青色底 + 白色计算器（屏幕与按键镂空露出底色，等号键橙色）
New-Icon 'dock-calc.png' '#35C9B4' '#0C8B80' {
  param($g)
  $bg = New-Object System.Drawing.Drawing2D.LinearGradientBrush(
    (New-Object System.Drawing.Point(8, 8)),
    (New-Object System.Drawing.Point(248, 248)),
    [System.Drawing.ColorTranslator]::FromHtml('#35C9B4'),
    [System.Drawing.ColorTranslator]::FromHtml('#0C8B80'))
  $body = New-RoundedPath 68 44 120 168 26
  $g.FillPath($white, $body)
  # 屏幕：比底色略深一档，像一块点亮的液晶屏
  $screen = New-RoundedPath 84 60 88 42 10
  $screenBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255, 10, 102, 94))
  $g.FillPath($screenBrush, $screen)
  for ($r = 0; $r -lt 4; $r++) {
    for ($c = 0; $c -lt 3; $c++) {
      $x = 84 + $c * 33
      $y = 114 + $r * 24
      $key = New-RoundedPath $x $y 22 16 5
      if ($r -eq 3 -and $c -eq 2) {
        $eq = New-Object System.Drawing.SolidBrush([System.Drawing.ColorTranslator]::FromHtml('#FFC857'))
        $g.FillPath($eq, $key)
      } else {
        $g.FillPath($bg, $key)
      }
    }
  }
}

# 3D / Blender：Blender 橙底 + 白色轨道环（1.14.0）
New-Icon 'dock-blender.png' '#FFA434' '#E2570C' {
  param($g)
  $pen = New-Object System.Drawing.Pen([System.Drawing.Color]::White, 16)
  $g.DrawEllipse($pen, 54, 54, 148, 148)
  $g.FillEllipse($white, 96, 96, 64, 64)
  $hole = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255,236,104,16))
  $g.FillEllipse($hole, 114, 114, 28, 28)
  $pen2 = New-Object System.Drawing.Pen([System.Drawing.Color]::White, 14)
  $pen2.StartCap = 'Round'; $pen2.EndCap = 'Round'
  $g.DrawLine($pen2, 128, 80, 128, 44)
  $g.DrawLine($pen2, 170, 104, 200, 84)
  $g.DrawLine($pen2, 86, 104, 56, 84)
}

# 通用窗口
New-Icon 'dock-win.png' '#7C8794' '#3C4550' {
  param($g)
  $win = New-RoundedPath 46 58 164 140 20
  $g.FillPath($white, $win)
  $inner = New-RoundedPath 58 70 140 116 14
  $g.FillPath((New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255,58,66,76))), $inner)
  $bar = $white
  $g.FillRectangle($bar, 72, 88, 112, 12)
  $g.FillRectangle($bar, 72, 112, 84, 12)
  $g.FillRectangle($bar, 72, 136, 100, 12)
}


# 1.15.0：顶栏左上角 logo（橙色圆角方块 + 白色发光环，macOS 菜单栏的“系统菜单”位置）
New-Icon 'mb-logo.png' '#FFA434' '#E2570C' {
  param($g)
  $ring = New-Object System.Drawing.Pen([System.Drawing.Color]::White, 15)
  $ring.StartCap = 'Round'; $ring.EndCap = 'Round'
  $g.DrawArc($ring, 70, 62, 116, 116, 40, 280)
  $dot = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::White)
  $g.FillEllipse($dot, 150, 150, 34, 34)
}
