[CmdletBinding()]
param([switch]$Test, [switch]$InboxTest)

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath "$PSScriptRoot\..\..").Path
$framework = Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319'
$compiler = Join-Path $framework 'csc.exe'
$output = Join-Path $root 'build\updater'
New-Item -ItemType Directory -Path $output -Force | Out-Null
$version = (Select-String -LiteralPath "$root\gradle.properties" -Pattern '^mod_version=(.*)$').Matches[0].Groups[1].Value
if ($version -notmatch '^(\d+\.\d+\.\d+)-alpha\.(\d+)$') { throw 'Invalid project version' }
$assembly = "$output\Version.cs"
Set-Content -LiteralPath $assembly -Encoding ascii -Value ('[assembly:System.Reflection.AssemblyVersion("' + $Matches[1] + '.' + $Matches[2] + '")]')
$common = @('/nologo', '/codepage:65001', '/optimize+', '/warnaserror+', '/r:System.Management.dll',
    '/r:System.Web.Extensions.dll', '/r:System.IO.Compression.dll', '/r:System.IO.Compression.FileSystem.dll',
    "$PSScriptRoot\Game.cs", "$PSScriptRoot\Package.cs", "$PSScriptRoot\Update.cs", "$PSScriptRoot\Inbox.cs", $assembly)
if ($Test -or $InboxTest) {
    $testExe = "$output\UpdaterTests.exe"
    & $compiler /target:exe "/out:$testExe" @common "$PSScriptRoot\Tests.cs"
    if ($LASTEXITCODE) { throw 'Test compilation failed' }
    if ($InboxTest) { & $testExe --inbox }
    else { & $testExe "$root\build\libs\stowling-$version.jar" }
    if ($LASTEXITCODE) { throw 'Updater tests failed' }
    return
}

# Embed the existing project icon as a PNG-compressed Windows icon.
Add-Type -AssemblyName System.Drawing
$icon = "$output\Stowling.ico"
$source = [Drawing.Image]::FromFile("$root\src\main\resources\assets\stowling\icon.png")
$bitmap = [Drawing.Bitmap]::new($source, 256, 256)
$png = [IO.MemoryStream]::new()
$writer = [IO.BinaryWriter]::new([IO.File]::Create($icon))
try {
    $bitmap.Save($png, [Drawing.Imaging.ImageFormat]::Png)
    $writer.Write([byte[]](0,0,1,0,1,0,0,0,0,0,1,0,32,0))
    $writer.Write([int]$png.Length)
    $writer.Write([int]22)
    $writer.Write($png.ToArray())
} finally {
    $writer.Dispose()
    $png.Dispose()
    $bitmap.Dispose()
    $source.Dispose()
}

$exe = "$output\StowlingUpdater.exe"
& $compiler /target:winexe "/out:$exe" "/win32icon:$icon" @common "$PSScriptRoot\Window.cs"
if ($LASTEXITCODE) { throw 'Updater compilation failed' }
Get-Item -LiteralPath $exe
$instructions = Get-ChildItem -LiteralPath $PSScriptRoot -Filter '*.txt' -File
$guide = Join-Path $output $instructions.Name
[IO.File]::WriteAllText($guide, [IO.File]::ReadAllText($instructions.FullName), [Text.Encoding]::UTF8)
Compress-Archive -LiteralPath $exe,$guide -DestinationPath "$output\StowlingUpdater.zip" -Force
Get-Item -LiteralPath "$output\StowlingUpdater.zip"
