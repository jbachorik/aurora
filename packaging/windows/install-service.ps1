<#
.SYNOPSIS
  Starts the Aurora television server with Windows: a scheduled task that runs
  it at startup, before anyone logs in, as this user, and starts it again if
  it stops.
.DESCRIPTION
  Run in an elevated PowerShell. It asks for this user's Windows password,
  which Windows keeps with the task so that the server can reach network
  shares as this user while nobody is logged in. The server's log is in the
  state folder's logs\tv-server.log, as always; its warnings, errors, starts
  and stops also go to Windows' Application event log, source
  'Aurora TV server', which this script registers.

  A stopgap: the server is meant to become a native executable run as a
  Windows service of its own.
.EXAMPLE
  .\install-service.ps1
  .\install-service.ps1 -ServerDir D:\aurora\server -Config D:\aurora\tv.json
  .\install-service.ps1 -Uninstall
#>
param(
    # The installed server: the folder holding bin\aurora-tv-server.bat.
    [string] $ServerDir = (Join-Path $env:USERPROFILE 'aurora-tv\server'),
    # Its configuration; by default tv.json beside the server folder.
    [string] $Config,
    [string] $TaskName = 'Aurora TV server',
    [switch] $Uninstall
)
$ErrorActionPreference = 'Stop'

$elevated = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole(
    [Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $elevated) { throw 'Run this in an elevated PowerShell (Run as administrator).' }

# The java process the task started, found by its command line: stopping a
# task ends the batch file but not always the java it started.
function Stop-AuroraJava([string] $dir) {
    Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
        Where-Object { $_.CommandLine -like "*mediacenter.server.ServerMain*" -and $_.CommandLine -like "*$dir*" } |
        ForEach-Object {
            Write-Host "Stopping the server (process $($_.ProcessId))"
            Stop-Process -Id $_.ProcessId -Force
        }
}

$eventSource = 'Aurora TV server'

$existing = Get-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue
if ($Uninstall) {
    if ($existing) {
        Stop-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue
        Stop-AuroraJava (Resolve-Path $ServerDir -ErrorAction SilentlyContinue)
        Unregister-ScheduledTask -TaskName $TaskName -Confirm:$false
        Write-Host "Removed the task '$TaskName'."
    } else {
        Write-Host "There is no task '$TaskName'."
    }
    if ([Diagnostics.EventLog]::SourceExists($eventSource)) {
        Remove-EventLog -Source $eventSource
        Write-Host "Removed the event source '$eventSource'."
    }
    return
}

$ServerDir = (Resolve-Path $ServerDir).Path
$launcher = Join-Path $ServerDir 'bin\aurora-tv-server.bat'
if (-not (Test-Path $launcher)) { throw "No server at $ServerDir (no bin\aurora-tv-server.bat)" }
if (-not $Config) { $Config = Join-Path (Split-Path $ServerDir -Parent) 'tv.json' }
$Config = (Resolve-Path $Config).Path

if (-not [Diagnostics.EventLog]::SourceExists($eventSource)) {
    New-EventLog -LogName Application -Source $eventSource
    Write-Host "Registered the event source '$eventSource' in the Application log."
}

$user = [Security.Principal.WindowsIdentity]::GetCurrent().Name
$credential = Get-Credential -UserName $user -Message "The Windows password of $user, kept by Windows with the task so the server can reach network shares while nobody is logged in"
if (-not $credential) { throw 'No password given; nothing was changed.' }

$action = New-ScheduledTaskAction -Execute $launcher -Argument "--config `"$Config`"" -WorkingDirectory $ServerDir
$trigger = New-ScheduledTaskTrigger -AtStartup
# A little after startup, once the network is up and the NAS reachable.
$trigger.Delay = 'PT30S'
$settings = New-ScheduledTaskSettingsSet -ExecutionTimeLimit ([TimeSpan]::Zero) -RestartCount 999 `
    -RestartInterval (New-TimeSpan -Minutes 1) -StartWhenAvailable -AllowStartIfOnBatteries `
    -DontStopIfGoingOnBatteries -MultipleInstances IgnoreNew
if ($existing) { Unregister-ScheduledTask -TaskName $TaskName -Confirm:$false }
Register-ScheduledTask -TaskName $TaskName -Description 'The Aurora television server, started with Windows.' `
    -Action $action -Trigger $trigger -Settings $settings -RunLevel Limited `
    -User $credential.UserName -Password $credential.GetNetworkCredential().Password | Out-Null
Write-Host "Registered the task '$TaskName': $launcher --config $Config, at startup, as $user."

$port = 8642
try {
    $port = [int]((Get-Content $Config -Raw | ConvertFrom-Json).server.port)
} catch { }
if (Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue) {
    Write-Host "Port $port is in use by a server already running; the task starts with Windows from now on,"
    Write-Host "or once that one is stopped: Start-ScheduledTask -TaskName '$TaskName'"
} else {
    Start-ScheduledTask -TaskName $TaskName
    Write-Host "Started it. Its log: logs\tv-server.log in the state folder."
}
