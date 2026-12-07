param([switch] $Versioned)

$ErrorActionPreference = 'Stop'

Add-Type -AssemblyName PresentationCore,WindowsBase
$compiler = Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319\csc.exe'
$project = Split-Path -Parent $PSScriptRoot
$logo = Join-Path $project 'android/app/src/main/res/drawable-nodpi/safehaven_logo.png'
$icon = Join-Path $project '.deps/safehaven-windows.ico'
$manifest = Join-Path $PSScriptRoot 'SafeHavenVPN.manifest'
$targetName = if ($Versioned) { 'SafeHavenVPN-0.16.exe' } else { 'SafeHavenVPN.exe' }
$target = Join-Path $PSScriptRoot $targetName
$engineArchive = Join-Path $project '.deps/safehaven-engine.zip'
$core = Join-Path $PSScriptRoot 'core/sing-box-1.14.6-windows-amd64'
$engineFiles = foreach ($name in 'sing-box.exe','libcronet.dll','LICENSE') {
    $path = Join-Path $core $name
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
        throw "Missing sing-box distribution file: $name"
    }
    $path
}

$image = [Windows.Media.Imaging.BitmapDecoder]::Create([uri]::new($logo),
    [Windows.Media.Imaging.BitmapCreateOptions]::PreservePixelFormat,
    [Windows.Media.Imaging.BitmapCacheOption]::OnLoad).Frames[0]
$frames = foreach ($size in 16,32,48,256) {
    $scale = [Windows.Media.ScaleTransform]::new($size / $image.PixelWidth, $size / $image.PixelHeight)
    $bitmap = [Windows.Media.Imaging.TransformedBitmap]::new($image, $scale)
    $encoder = [Windows.Media.Imaging.PngBitmapEncoder]::new()
    $encoder.Frames.Add([Windows.Media.Imaging.BitmapFrame]::Create($bitmap))
    $stream = [IO.MemoryStream]::new()
    try {
        $encoder.Save($stream)
        @{ Size = $size; Bytes = $stream.ToArray() }
    } finally {
        $stream.Dispose()
    }
}

$writer = [IO.BinaryWriter]::new([IO.File]::Create($icon))
try {
    $writer.Write([uint16]0)
    $writer.Write([uint16]1)
    $writer.Write([uint16]$frames.Count)
    $offset = 6 + 16 * $frames.Count
    foreach ($frame in $frames) {
        $dimension = [byte]($frame.Size % 256)
        $writer.Write($dimension)
        $writer.Write($dimension)
        $writer.Write([uint16]0)
        $writer.Write([uint16]1)
        $writer.Write([uint16]32)
        $writer.Write([uint32]$frame.Bytes.Length)
        $writer.Write([uint32]$offset)
        $offset += $frame.Bytes.Length
    }
    foreach ($frame in $frames) { $writer.Write([byte[]]$frame.Bytes) }
} finally {
    $writer.Dispose()
}

Compress-Archive -LiteralPath $engineFiles -DestinationPath $engineArchive -Force
& $compiler /nologo /optimize+ /target:winexe /platform:x64 /codepage:65001 "/out:$target" "/win32manifest:$manifest" "/win32icon:$icon" "/resource:$logo,SafeHaven.Logo.png" "/resource:$engineArchive,SafeHaven.Engine.zip" /r:System.Net.Http.dll /r:System.Web.Extensions.dll /r:System.Security.dll /r:System.IO.Compression.dll (Join-Path $PSScriptRoot 'MyVpn.cs')
if ($LASTEXITCODE -ne 0) { throw 'Windows build failed' }
Get-Item -LiteralPath $target

