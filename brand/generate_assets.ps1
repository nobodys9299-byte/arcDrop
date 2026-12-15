Add-Type -AssemblyName System.Drawing

$srcPath = "C:\Users\Admin\.gemini\antigravity\brain\d495782e-5bd2-4579-85e6-4bb261c702e7\arcdrop_icon_v2_1797314757835.jpg"
$repo = "C:\Users\Admin\.gemini\antigravity\scratch\arcdrop"
$src = [System.Drawing.Image]::FromFile($srcPath)
$bmpSrc = New-Object System.Drawing.Bitmap($src)
$corner = $bmpSrc.GetPixel(4, 4)
Write-Output ("Corner color: #{0:X2}{1:X2}{2:X2}" -f $corner.R, $corner.G, $corner.B)

function New-ResizedPng($img, [int]$w, [int]$h, [string]$outPath, [bool]$round = $false, [double]$scale = 1.0, [System.Drawing.Color]$bg = [System.Drawing.Color]::FromArgb(9,11,18)) {
  $dir = Split-Path -Parent $outPath
  if (-not (Test-Path $dir)) { New-Item -ItemType Directory -Force -Path $dir | Out-Null }
  $bmp = New-Object System.Drawing.Bitmap($w, $h, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
  $g = [System.Drawing.Graphics]::FromImage($bmp)
  $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::HighQuality
  $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
  $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
  $g.CompositingQuality = [System.Drawing.Drawing2D.CompositingQuality]::HighQuality
  if ($round) {
    $g.Clear([System.Drawing.Color]::Transparent)
    $path = New-Object System.Drawing.Drawing2D.GraphicsPath
    $path.AddEllipse(0, 0, $w, $h)
    $g.SetClip($path)
    $g.Clear($bg)
  } else {
    $g.Clear($bg)
  }
  $dw = [int]($w * $scale)
  $dh = [int]($h * $scale)
  $dx = [int](($w - $dw) / 2)
  $dy = [int](($h - $dh) / 2)
  $g.DrawImage($img, (New-Object System.Drawing.Rectangle($dx, $dy, $dw, $dh)))
  $g.Dispose()
  $bmp.Save($outPath, [System.Drawing.Imaging.ImageFormat]::Png)
  $bmp.Dispose()
}

function New-IcoFromPngs([string]$outIco, [string[]]$pngPaths, [int[]]$sizes) {
  $dir = Split-Path -Parent $outIco
  if (-not (Test-Path $dir)) { New-Item -ItemType Directory -Force -Path $dir | Out-Null }
  $ms = New-Object System.IO.MemoryStream
  $bw = New-Object System.IO.BinaryWriter($ms)
  $bw.Write([uint16]0)
  $bw.Write([uint16]1)
  $bw.Write([uint16]$pngPaths.Length)
  $blobs = @()
  foreach ($p in $pngPaths) { $blobs += ,([System.IO.File]::ReadAllBytes($p)) }
  $offset = 6 + (16 * $pngPaths.Length)
  for ($i = 0; $i -lt $pngPaths.Length; $i++) {
    $sz = $sizes[$i]
    $bw.Write([byte]($(if ($sz -ge 256) { 0 } else { $sz })))
    $bw.Write([byte]($(if ($sz -ge 256) { 0 } else { $sz })))
    $bw.Write([byte]0)
    $bw.Write([byte]0)
    $bw.Write([uint16]1)
    $bw.Write([uint16]32)
    $bw.Write([uint32]$blobs[$i].Length)
    $bw.Write([uint32]$offset)
    $offset += $blobs[$i].Length
  }
  foreach ($b in $blobs) { $bw.Write($b) }
  [System.IO.File]::WriteAllBytes($outIco, $ms.ToArray())
  $bw.Dispose()
  $ms.Dispose()
}

function New-TvBanner($iconImg, [int]$w, [int]$h, [string]$outPath, [System.Drawing.Color]$bg) {
  $dir = Split-Path -Parent $outPath
  if (-not (Test-Path $dir)) { New-Item -ItemType Directory -Force -Path $dir | Out-Null }
  $bmp = New-Object System.Drawing.Bitmap($w, $h, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
  $g = [System.Drawing.Graphics]::FromImage($bmp)
  $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::HighQuality
  $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
  $g.TextRenderingHint = [System.Drawing.Text.TextRenderingHint]::AntiAliasGridFit

  $rect = New-Object System.Drawing.Rectangle(0, 0, $w, $h)
  $lin = New-Object System.Drawing.Drawing2D.LinearGradientBrush($rect, $bg, [System.Drawing.Color]::FromArgb(14, 18, 34), 25)
  $g.FillRectangle($lin, $rect)
  $lin.Dispose()

  $gp = New-Object System.Drawing.Drawing2D.GraphicsPath
  $glowR = [int]($h * 1.15)
  $gp.AddEllipse([int]($w * 0.04), [int](($h - $glowR) / 2), $glowR, $glowR)
  $pgb = New-Object System.Drawing.Drawing2D.PathGradientBrush($gp)
  $pgb.CenterColor = [System.Drawing.Color]::FromArgb(56, 34, 211, 238)
  $pgb.SurroundColors = @([System.Drawing.Color]::FromArgb(0, 9, 11, 18))
  $g.FillPath($pgb, $gp)
  $pgb.Dispose(); $gp.Dispose()

  $iconSz = [int]($h * 0.60)
  $ix = [int]($w * 0.08)
  $iy = [int](($h - $iconSz) / 2)
  $r = [int]($iconSz * 0.22)
  $ip = New-Object System.Drawing.Drawing2D.GraphicsPath
  $ip.AddArc($ix, $iy, $r*2, $r*2, 180, 90)
  $ip.AddArc($ix+$iconSz-$r*2, $iy, $r*2, $r*2, 270, 90)
  $ip.AddArc($ix+$iconSz-$r*2, $iy+$iconSz-$r*2, $r*2, $r*2, 0, 90)
  $ip.AddArc($ix, $iy+$iconSz-$r*2, $r*2, $r*2, 90, 90)
  $ip.CloseFigure()
  $state = $g.Save()
  $g.SetClip($ip)
  $g.DrawImage($iconImg, (New-Object System.Drawing.Rectangle($ix, $iy, $iconSz, $iconSz)))
  $g.Restore($state)
  $pen = New-Object System.Drawing.Pen([System.Drawing.Color]::FromArgb(90, 99, 102, 241), [Math]::Max(1, [int]($w/240)))
  $g.DrawPath($pen, $ip)
  $pen.Dispose(); $ip.Dispose()

  $tx = $ix + $iconSz + [int]($w * 0.045)
  $fontSize = [float]($h * 0.165)
  $font = New-Object System.Drawing.Font("Segoe UI", $fontSize, [System.Drawing.FontStyle]::Bold, [System.Drawing.GraphicsUnit]::Pixel)
  $subSize = [float]($h * 0.068)
  $subFont = New-Object System.Drawing.Font("Segoe UI", $subSize, [System.Drawing.FontStyle]::Regular, [System.Drawing.GraphicsUnit]::Pixel)
  $whiteBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(245, 247, 255))
  $subBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(148, 163, 184))
  $g.DrawString("ArcDrop", $font, $whiteBrush, $tx, [int]($h * 0.33))
  $g.DrawString("LOCAL FILE BEAM", $subFont, $subBrush, $tx + 3, [int]($h * 0.58))
  $font.Dispose(); $subFont.Dispose(); $whiteBrush.Dispose(); $subBrush.Dispose()

  $barH = [Math]::Max(2, [int]($h * 0.015))
  $barRect = New-Object System.Drawing.Rectangle(0, ($h - $barH), $w, $barH)
  $barBrush = New-Object System.Drawing.Drawing2D.LinearGradientBrush($barRect, [System.Drawing.Color]::FromArgb(34,211,238), [System.Drawing.Color]::FromArgb(139,92,246), [single]0)
  $g.FillRectangle($barBrush, $barRect)
  $barBrush.Dispose()

  $g.Dispose()
  $bmp.Save($outPath, [System.Drawing.Imaging.ImageFormat]::Png)
  $bmp.Dispose()
}

$bgColor = [System.Drawing.Color]::FromArgb(255, $corner.R, $corner.G, $corner.B)

New-ResizedPng $src 1024 1024 "$repo\brand\arcdrop-icon-1024.png" $false 1.0 $bgColor
New-ResizedPng $src 512 512 "$repo\brand\arcdrop-icon-512.png" $false 1.0 $bgColor
New-ResizedPng $src 256 256 "$repo\brand\arcdrop-icon-256.png" $false 1.0 $bgColor
$icoSizes = @(16, 32, 48, 64, 128, 256)
$icoPngs = @()
foreach ($sz in $icoSizes) {
  $p = "$repo\brand\tmp-$sz.png"
  New-ResizedPng $src $sz $sz $p $false 1.0 $bgColor
  $icoPngs += $p
}
New-IcoFromPngs "$repo\brand\arcdrop-icon.ico" $icoPngs $icoSizes
foreach ($p in $icoPngs) { Remove-Item $p -Force }

New-Item -ItemType Directory -Force -Path "$repo\apps\desktop\assets" | Out-Null
Copy-Item "$repo\brand\arcdrop-icon-256.png" "$repo\apps\desktop\assets\icon.png" -Force
Copy-Item "$repo\brand\arcdrop-icon.ico" "$repo\apps\desktop\assets\icon.ico" -Force
New-ResizedPng $src 32 32 "$repo\apps\desktop\assets\tray.png" $true 1.0 $bgColor

New-TvBanner $src 640 360 "$repo\brand\arcdrop-tv-banner.png" $bgColor

$densities = @{ "mdpi"=48; "hdpi"=72; "xhdpi"=96; "xxhdpi"=144; "xxxhdpi"=192 }
$fgDensities = @{ "mdpi"=108; "hdpi"=162; "xhdpi"=216; "xxhdpi"=324; "xxxhdpi"=432 }
foreach ($app in @("mobile", "tv")) {
  $res = "$repo\apps\android\$app\src\main\res"
  foreach ($d in $densities.Keys) {
    $sz = $densities[$d]
    New-ResizedPng $src $sz $sz "$res\mipmap-$d\ic_launcher.png" $false 1.0 $bgColor
    New-ResizedPng $src $sz $sz "$res\mipmap-$d\ic_launcher_round.png" $true 0.92 $bgColor
  }
  foreach ($d in $fgDensities.Keys) {
    $fsz = $fgDensities[$d]
    New-ResizedPng $src $fsz $fsz "$res\mipmap-$d\ic_launcher_foreground.png" $false 0.72 $bgColor
  }
}

$tvRes = "$repo\apps\android\tv\src\main\res"
New-TvBanner $src 320 180 "$tvRes\drawable-xhdpi\tv_banner.png" $bgColor
New-TvBanner $src 480 270 "$tvRes\drawable-xxhdpi\tv_banner.png" $bgColor
New-TvBanner $src 640 360 "$tvRes\drawable-xxxhdpi\tv_banner.png" $bgColor

$bmpSrc.Dispose()
$src.Dispose()
Write-Output "All ArcDrop brand assets generated successfully!"
