<#
.SYNOPSIS
  Builds the Aurora television app (a signed Tizen .wgt) and, if asked, installs
  and starts it on a television in developer mode.

.EXAMPLE
  .\build.ps1 -Server http://192.168.0.150:8642
  .\build.ps1 -Server http://192.168.0.150:8642 -Television 192.168.0.25 -Install

.NOTES
  Needs Tizen Studio with the TV extension and a Samsung certificate profile
  made in its Certificate Manager. The app opens the server's own page, so a
  new server version reaches the television without building this again; if
  the server's address changes, the app looks for it on the network.
#>
param(
    [Parameter(Mandatory = $true)] [string] $Server,
    [string] $Television,
    [switch] $Install,
    [string] $CertificateProfile = 'aurora',
    [string] $TizenStudio = (Join-Path $env:USERPROFILE 'tizen-studio')
)

$ErrorActionPreference = 'Stop'
$appId = 'AurTvApp01.Aurora'
$source = $PSScriptRoot
$repository = Split-Path (Split-Path $source -Parent) -Parent
$work = Join-Path $repository 'build\tv-app'
$tizen = Join-Path $TizenStudio 'tools\ide\bin\tizen.bat'
$sdb = Join-Path $TizenStudio 'tools\sdb.exe'

if (-not (Test-Path $tizen)) { throw "Tizen Studio not found at $TizenStudio (pass -TizenStudio)" }
if ($Server -notmatch '^https?://') { throw "The server address must start with http:// or https://, e.g. http://192.168.0.150:8642" }

# A clean copy of the app's files, with the server's address written in.
if (Test-Path $work) { Remove-Item -Recurse -Force $work }
New-Item -ItemType Directory -Force $work | Out-Null
Copy-Item (Join-Path $source 'config.xml'), (Join-Path $source 'index.html'), (Join-Path $source 'start.js'), (Join-Path $source 'start.css'), (Join-Path $source 'icon.png') $work
$address = ($Server.TrimEnd('/')) -replace '\\', '\\' -replace "'", "\'"
Set-Content -Path (Join-Path $work 'server.js') -Encoding utf8 -Value "window.AURORA_SERVER = '$address';"

# Tizen's tools run each step's own scripts from their folder; a setting that
# stops Windows looking in the current folder would break them.
Remove-Item Env:NoDefaultCurrentDirectoryInExePath -ErrorAction SilentlyContinue

& $tizen package -t wgt -s $CertificateProfile -- $work
if ($LASTEXITCODE -ne 0) { throw "Packaging failed" }
$package = Get-ChildItem $work -Filter '*.wgt' | Select-Object -First 1
if (-not $package) { throw "No .wgt was made in $work" }
Write-Host "Built $($package.FullName)"

if ($Install) {
    if (-not $Television) { throw "-Install needs -Television, the television's address" }
    $target = "${Television}:26101"
    & $sdb connect $target | Write-Host
    & $tizen install -n $package.FullName -s $target
    if ($LASTEXITCODE -ne 0) { throw "Installing on $Television failed" }
    & $tizen run -p $appId -s $target
    if ($LASTEXITCODE -ne 0) { throw "Starting the app on $Television failed" }
}
