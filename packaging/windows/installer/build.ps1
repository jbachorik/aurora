<#
.SYNOPSIS
  Builds the Aurora TV server's Windows installer (.msi).

.DESCRIPTION
  Needs WiX 5 and its UI, Util and Firewall extensions:
    dotnet tool install --global wix --version 5.0.2
    wix extension add --global WixToolset.UI.wixext/5.0.2 WixToolset.Util.wixext/5.0.2 WixToolset.Firewall.wixext/5.0.2
  and WinSW 2.x's WinSW-x64.exe with its licence. The release workflow
  (.github/workflows/server.yml) fetches all of them and checks WinSW's hash.

.EXAMPLE
  packaging\windows\installer\build.ps1 -NativeDir server\build\native\nativeCompile -WinSW WinSW-x64.exe -WinSWLicense WinSW-LICENSE.txt -Version 1.2.3
#>
param(
    # The folder nativeCompile made: aurora-tv-server.exe and what it needs beside it.
    [Parameter(Mandatory)] [string] $NativeDir,
    [Parameter(Mandatory)] [string] $WinSW,
    [Parameter(Mandatory)] [string] $WinSWLicense,
    # Three numbers, each at most 255.65535.65535 as Windows Installer wants.
    [Parameter(Mandatory)] [ValidatePattern('^\d+\.\d+\.\d+$')] [string] $Version,
    [string] $Output = "Aurora-TV-server-$Version-windows-x64.msi"
)
$ErrorActionPreference = 'Stop'

if (-not (Test-Path (Join-Path $NativeDir 'aurora-tv-server.exe'))) {
    throw "There is no aurora-tv-server.exe in $NativeDir; build it with: gradlew :server:nativeCompile"
}
$here = $PSScriptRoot
& wix build -arch x64 `
    -ext WixToolset.UI.wixext -ext WixToolset.Util.wixext -ext WixToolset.Firewall.wixext `
    -d "NativeDir=$((Resolve-Path $NativeDir).Path)" `
    -d "WinSW=$((Resolve-Path $WinSW).Path)" `
    -d "WinSWLicense=$((Resolve-Path $WinSWLicense).Path)" `
    -d "Version=$Version" `
    -o $Output `
    (Join-Path $here 'AuroraTV.wxs') (Join-Path $here 'AuroraUI.wxs')
if ($LASTEXITCODE -ne 0) {
    throw "wix build failed ($LASTEXITCODE)"
}
Write-Host "Built $Output"
