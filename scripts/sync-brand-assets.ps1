# Regenerates Android launcher icons and splash screens from resources/icon-512.png.
# Run from quanty-mobile on Windows PowerShell 5.1+:
#   powershell -ExecutionPolicy Bypass -File scripts/sync-brand-assets.ps1
param(
  [string]$Source = (Join-Path $PSScriptRoot "..\resources\icon-512.png"),
  [string]$ResDir = (Join-Path $PSScriptRoot "..\android\app\src\main\res")
)

$ErrorActionPreference = "Stop"
Add-Type -AssemblyName System.Drawing

if (-not (Test-Path -LiteralPath $Source)) { throw "Brand icon not found: $Source" }
if (-not (Test-Path -LiteralPath $ResDir)) { throw "Android res dir not found: $ResDir (run npx cap add android first)" }

$srcBitmap = [System.Drawing.Image]::FromFile((Resolve-Path -LiteralPath $Source).Path)

function New-IconBitmap([int]$size, [System.Drawing.Image]$image, [bool]$adaptiveForeground) {
  $bmp = New-Object System.Drawing.Bitmap($size, $size, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
  $g = [System.Drawing.Graphics]::FromImage($bmp)
  $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
  $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::HighQuality
  $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
  if ($adaptiveForeground) {
    # Adaptive icon foreground: keep the mark inside the 66% safe zone on a transparent canvas.
    $g.Clear([System.Drawing.Color]::Transparent)
    $pad = [int]($size * 0.17)
    $rect = New-Object System.Drawing.Rectangle($pad, $pad, ($size - 2 * $pad), ($size - 2 * $pad))
    $g.DrawImage($image, $rect)
  } else {
    $g.Clear([System.Drawing.Color]::FromArgb(255, 7, 8, 18))
    $g.DrawImage($image, 0, 0, $size, $size)
  }
  $g.Dispose()
  return $bmp
}

function Save-Png([System.Drawing.Bitmap]$bmp, [string]$path) {
  $dir = Split-Path -Parent $path
  if (-not (Test-Path -LiteralPath $dir)) { New-Item -ItemType Directory -Force -Path $dir | Out-Null }
  $bmp.Save($path, [System.Drawing.Imaging.ImageFormat]::Png)
  $bmp.Dispose()
}

$mipmaps = @{
  "mdpi"    = 48
  "hdpi"    = 72
  "xhdpi"   = 96
  "xxhdpi"  = 144
  "xxxhdpi" = 192
}

foreach ($density in $mipmaps.Keys) {
  $size = $mipmaps[$density]
  $dir = Join-Path $ResDir "mipmap-$density"
  Save-Png (New-IconBitmap $size $srcBitmap $false) (Join-Path $dir "ic_launcher.png")
  Save-Png (New-IconBitmap $size $srcBitmap $false) (Join-Path $dir "ic_launcher_round.png")
  $fgSize = [int]($size * 2.25)
  Save-Png (New-IconBitmap $fgSize $srcBitmap $true) (Join-Path $dir "ic_launcher_foreground.png")
}

function New-SplashBitmap([int]$width, [int]$height, [System.Drawing.Image]$image) {
  $bmp = New-Object System.Drawing.Bitmap($width, $height, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
  $g = [System.Drawing.Graphics]::FromImage($bmp)
  $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::AntiAlias
  $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
  $g.Clear([System.Drawing.Color]::FromArgb(255, 7, 8, 18))

  $cyanBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(34, 34, 211, 238))
  $emberBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(38, 255, 122, 89))
  $violetBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(30, 123, 97, 255))
  $d = [int]([Math]::Min($width, $height) * 0.95)
  $g.FillEllipse($cyanBrush, ($width - [int]($d * 0.35)), (-[int]($d * 0.4)), $d, $d)
  $g.FillEllipse($emberBrush, (-[int]($d * 0.4)), ($height - [int]($d * 0.55)), $d, $d)
  $g.FillEllipse($violetBrush, ([int]($width * 0.25)), [int]($height * 0.3), ([int]($d * 0.8)), ([int]($d * 0.8)))
  $cyanBrush.Dispose(); $emberBrush.Dispose(); $violetBrush.Dispose()

  $iconSize = [int]([Math]::Min($width, $height) * 0.24)
  $ix = [int](($width - $iconSize) / 2)
  $iy = [int]($height * 0.5 - $iconSize * 0.68)
  $g.DrawImage($image, $ix, $iy, $iconSize, $iconSize)

  $title = "Quanty"
  $fontSize = [Math]::Max(22, [int]($iconSize * 0.34))
  $font = New-Object System.Drawing.Font("Segoe UI", $fontSize, [System.Drawing.FontStyle]::Bold, [System.Drawing.GraphicsUnit]::Pixel)
  $titleBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255, 245, 246, 255))
  $fmt = New-Object System.Drawing.StringFormat
  $fmt.Alignment = [System.Drawing.StringAlignment]::Center
  $fmt.LineAlignment = [System.Drawing.StringAlignment]::Near
  $titleRect = New-Object System.Drawing.RectangleF(0, ($iy + $iconSize + [int]($iconSize * 0.14)), $width, ($fontSize * 1.4))
  $g.DrawString($title, $font, $titleBrush, $titleRect, $fmt)
  $font.Dispose(); $titleBrush.Dispose(); $fmt.Dispose()
  $g.Dispose()
  return $bmp
}

$splashes = @(
  @{ Path = "drawable\splash.png";                W = 480;  H = 320  },
  @{ Path = "drawable-land-mdpi\splash.png";      W = 480;  H = 320  },
  @{ Path = "drawable-land-hdpi\splash.png";      W = 800;  H = 480  },
  @{ Path = "drawable-land-xhdpi\splash.png";     W = 1280; H = 720  },
  @{ Path = "drawable-land-xxhdpi\splash.png";    W = 1600; H = 960  },
  @{ Path = "drawable-land-xxxhdpi\splash.png";   W = 1920; H = 1280 },
  @{ Path = "drawable-port-mdpi\splash.png";      W = 320;  H = 480  },
  @{ Path = "drawable-port-hdpi\splash.png";      W = 480;  H = 800  },
  @{ Path = "drawable-port-xhdpi\splash.png";     W = 720;  H = 1280 },
  @{ Path = "drawable-port-xxhdpi\splash.png";    W = 960;  H = 1600 },
  @{ Path = "drawable-port-xxxhdpi\splash.png";   W = 1280; H = 1920 }
)

foreach ($s in $splashes) {
  Save-Png (New-SplashBitmap $s.W $s.H $srcBitmap) (Join-Path $ResDir $s.Path)
}

$srcBitmap.Dispose()
Write-Output "Brand icons + 11 splash images regenerated from $Source"
