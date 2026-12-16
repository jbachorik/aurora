<#
.SYNOPSIS
  Installs, upgrades and removes the Aurora TV server's installer on a
  throwaway Windows machine, and checks the service each time.

.DESCRIPTION
  Made for CI's Windows runners, run as administrator. It creates a local
  user, installs the service as that user and as the local service account,
  checks that the server answers on port 8642, that an unattended upgrade
  without the password is refused rather than moved to another account, and
  that removing it removes the service. Never run it on a machine whose
  AuroraTV service matters: it installs and removes that service.
#>
param(
    [Parameter(Mandatory)] [string] $Installer,
    # The same installer with a higher version, to upgrade to.
    [Parameter(Mandatory)] [string] $Upgrade
)
$ErrorActionPreference = 'Stop'
$logs = Join-Path (Get-Location) 'install-logs'
New-Item -ItemType Directory -Force $logs | Out-Null

function Invoke-Msi([string] $name, [string[]] $arguments) {
    $log = Join-Path $logs "$name.log"
    $process = Start-Process msiexec.exe -ArgumentList ($arguments + @('/qn', '/l*v', "`"$log`"")) -Wait -PassThru
    Write-Host "$name -> $($process.ExitCode)"
    return $process.ExitCode
}

function Assert-That([bool] $condition, [string] $what) {
    if (-not $condition) { throw "Failed: $what" }
    Write-Host "ok: $what"
}

function Wait-Answer([int] $seconds = 90) {
    $until = (Get-Date).AddSeconds($seconds)
    while ((Get-Date) -lt $until) {
        try {
            if ((Invoke-WebRequest -UseBasicParsing -TimeoutSec 5 http://127.0.0.1:8642/api/ls).StatusCode -eq 200) {
                return $true
            }
        } catch { }
        Start-Sleep -Seconds 2
    }
    return $false
}

# The service's account, with a local one's ".\" spelled out as this computer's name.
function Get-Account {
    $name = (Get-CimInstance Win32_Service -Filter "Name='AuroraTV'").StartName
    Write-Host "the service runs as $name"
    if ($name -like '.\*') { $name = "$env:COMPUTERNAME\" + $name.Substring(2) }
    return $name
}

$user = 'aurora-ci'
$password = 'A1' + [guid]::NewGuid().ToString('N') + '!z'
# Not `net user /add`: for a password this long it stops to ask a question nobody is there to answer.
$account = ([ADSI]"WinNT://$env:COMPUTERNAME,computer").Create('User', $user)
$account.SetPassword($password)
$account.SetInfo()
& net user $user | Out-Null
Assert-That ($LASTEXITCODE -eq 0) "the user $user exists"
$domain = $env:COMPUTERNAME
$installerPath = (Resolve-Path $Installer).Path
$upgradePath = (Resolve-Path $Upgrade).Path

try {
    # As a user.
    Assert-That ((Invoke-Msi 'install-as-user' @('/i', "`"$installerPath`"", "SERVICEUSER=$user", "SERVICEDOMAIN=$domain", "SERVICEPASSWORD=$password")) -eq 0) 'installs as a user'
    Assert-That ((Get-Account) -eq "$domain\$user") "runs as $domain\$user"
    Assert-That (Wait-Answer) 'the server answers'
    $made = Get-ChildItem "C:\Users\$user*\AppData\Roaming\SimpleMediaCenter\tv.json" -ErrorAction SilentlyContinue
    Assert-That ($null -ne $made) "the server made its settings in the user's profile"
    Assert-That ($null -ne (Get-NetFirewallApplicationFilter | Where-Object Program -like '*aurora-tv-server.exe')) 'the firewall lets the server in'
    Assert-That ((Get-ChildItem "$env:ProgramData\Aurora TV server\logs" | Measure-Object).Count -gt 0) 'WinSW writes its logs'

    # An unattended upgrade with nobody to give the password is refused, and changes nothing.
    Assert-That ((Invoke-Msi 'upgrade-without-password' @('/i', "`"$upgradePath`"")) -ne 0) 'a silent upgrade without the password is refused'
    Assert-That ((Get-Account) -eq "$domain\$user") 'and the service still runs as the user'
    Assert-That (Wait-Answer) 'and still answers'

    # With it, the upgrade keeps the account.
    Assert-That ((Invoke-Msi 'upgrade-with-password' @('/i', "`"$upgradePath`"", "SERVICEPASSWORD=$password")) -eq 0) 'upgrades with the password'
    Assert-That ((Get-Account) -eq "$domain\$user") 'the upgraded service runs as the user'
    Assert-That (Wait-Answer) 'the upgraded server answers'

    Assert-That ((Invoke-Msi 'remove' @('/x', "`"$upgradePath`"")) -eq 0) 'removes'
    Assert-That ($null -eq (Get-Service AuroraTV -ErrorAction SilentlyContinue)) 'the service is gone'
    Assert-That (-not (Test-Path "$env:ProgramFiles\Aurora TV server\aurora-tv-server.exe")) 'the program is gone'

    # With no account given, as the local service.
    Assert-That ((Invoke-Msi 'install-as-local-service' @('/i', "`"$installerPath`"")) -eq 0) 'installs with no account'
    Assert-That ((Get-Account) -eq 'NT AUTHORITY\LocalService') 'runs as the local service'
    Assert-That (Wait-Answer) 'the server answers'
    Assert-That ((Invoke-Msi 'remove-local-service' @('/x', "`"$installerPath`"")) -eq 0) 'removes again'
    Assert-That ($null -eq (Get-Service AuroraTV -ErrorAction SilentlyContinue)) 'the service is gone again'
} finally {
    # Next to the installer's own logs, so CI keeps them together.
    Copy-Item "$env:ProgramData\Aurora TV server\logs\*" $logs -ErrorAction SilentlyContinue
    & net user $user /delete | Out-Null
}
