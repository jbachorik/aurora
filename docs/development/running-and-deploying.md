# Running and deploying

## A development server

Run development servers on port **8650**, with a configuration of their own
and a state folder of their own, never the live server's.

- **Start from a copy of a settings file made in code**, changing only what
  must differ (roots, `stateDirectory`, `server.port`), and never print it:
  it carries the model's API key. A file without `scraper` keys runs with no
  model and no TMDB, which suits most work on the page.
- **A fresh state folder downloads things.** When converting is on
  (`conversion.enabled`, with `conversion.downloadFfmpeg`) and ffmpeg is
  nowhere to be found, the server fetches it into `state/tools/ffmpeg`
  (`FfmpegInstaller`); with `photos.places` it fetches GeoNames' list of towns.
  Both need their owner's yes. To avoid them, copy an existing `tools/ffmpeg`
  folder into the new state folder (or name one in `conversion.ffmpegPath` and
  `conversion.ffprobePath`) and set `photos.places` to false. Photographs, mixes
  and music videos use ffmpeg even with converting off.
- **Test media is made, not borrowed.** ffmpeg makes clips that the
  television can play, when its index is at the front:

  ```bash
  ffmpeg -f lavfi -i testsrc=duration=3:size=320x240:rate=25 \
         -f lavfi -i sine=frequency=440:duration=3 \
         -c:v libx264 -pix_fmt yuv420p -c:a aac -shortest -movflags +faststart "Show S01E01.mp4"
  ```

  Real photographs and music may be read from the shares (read-only), for
  example as a root of a development configuration.

Start and stop it:

```bash
server/build/install/aurora-tv-server/bin/aurora-tv-server --config <dev-config>.json
```

```powershell
Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
  Where-Object { $_.CommandLine -like '*<dev-config>.json*' } |
  ForEach-Object { Stop-Process -Id $_.ProcessId -Force }
```

Find your own process by its command line: other Java and Gradle processes on
the machine belong to other projects, and Universal Media Server and the Omada
Controller run there too.

A browser at `http://127.0.0.1:8650/`, with a 1600×900 window, stands in for
the television; the arrow keys, Enter and Escape act as the remote. The page
sends what it logs to the server's log (`/api/tv-log`, lines starting
"Television:"), which is how the television itself is watched.

## The live server

The library's owner runs the server on their Windows machine as a service, on
port 8642:

- `C:\Users\<user>\aurora-tv\native\`: the native executable, WinSW's
  `aurora-tv-service.exe` and `aurora-tv-service.xml` (a copy of
  [`packaging/windows/aurora-tv-service.xml`](../../packaging/windows/aurora-tv-service.xml)),
  and `logs\` with what the server writes to its console.
- `C:\Users\<user>\aurora-tv\tv.json`: its settings. Do not print it.
- Its state folder is the default `%APPDATA%\SimpleMediaCenter`; its own log is
  `logs\tv-server.log` there, and warnings, starts and stops also go to the
  Application event log.
- Both logs are UTF-8. Windows PowerShell 5.1 reads a file without a byte
  order mark in the old code page, which garbles Cyrillic and other names:
  read them with `Get-Content -Encoding UTF8`.

Deploying a new build is the owner's to do, in an elevated PowerShell, after a
native build:

```powershell
Stop-Service AuroraTV; Copy-Item "<repo>\server\build\native\nativeCompile\*" "C:\Users\<user>\aurora-tv\native\" -Force; Start-Service AuroraTV
```

A page left open on the television loads the new one by itself: it asks
`/api/pages-version` (a fingerprint of the page files) when the app comes back
from the background and every five minutes, and reloads once nothing is
playing, no dialog is open and the remote has rested a minute (at once when
the app has just come back).

Installing the service once (elevated): put WinSW 2.x beside the executable as
`aurora-tv-service.exe` with the XML, run `aurora-tv-service.exe install`, and
set the service to log on as the user whose shares and settings it uses
(`services.msc`, Log On). Opening the port is also the owner's step:

```powershell
New-NetFirewallRule -DisplayName "Aurora TV server" -Direction Inbound -Protocol TCP -LocalPort 8642 -Profile Private,Public -Action Allow
```

`packaging/windows/install-service.ps1` is the older way, a scheduled task
that starts the JVM build; it is kept for machines without a native build.

## The television app

`packaging/tv-app` is a Tizen web app that opens the server's page full
screen. `build.ps1 -Server http://<server>:8642` builds the signed `.wgt`;
add `-Television <address> -Install` to install it on a television in
developer mode. It needs Tizen Studio with the TV extension and a Samsung
certificate profile. A new server version reaches the television without
building the app again.
