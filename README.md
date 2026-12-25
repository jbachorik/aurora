Media Center
============

A lightweight, full-screen **10-foot media-center frontend** for an older
Windows 7 laptop connected to a TV.

It is **not a media player**. It provides sofa-friendly navigation over local
disks and SMB/UNC network shares, hands the selected file to VLC, waits for VLC
to exit, and then brings itself back with the previous selection focused.

```
Movies → choose title → Enter → watch → quit VLC → choose another title
```

* Target machine: **Windows 7 SP1 x64**, no Java installed
* Development: **macOS** or Linux
* Runtime: **Java 25 + JavaFX**, shipped as a self-contained `jlink` image


Quick start
-----------

```bash
./gradlew run          # run the media center
./gradlew test         # unit tests
./gradlew packageZip   # self-contained application image + ZIP
```

The build needs a **Liberica JDK 25 Full** distribution — the "Full" variant
bundles the JavaFX modules *and* the JavaFX jmods that `jlink` requires, so the
project itself declares no JavaFX dependency and the production image never
depends on anything downloaded at build time. See [Installing a Full JDK
locally](#installing-a-full-jdk-locally) for how to get one — `run` and `test`
work on any JDK 25, only the packaging tasks need the Full variant.

Changing the code? Start with [AGENTS.md](AGENTS.md) and the guides in
[docs/development](docs/development/).

On first run open **Settings** → **Media folders** → **Add**, then either browse
for a folder or type a network path such as `\\synology\video\Movies` (a share
Windows has not mapped cannot be browsed to, so both ways are supported). VLC is
located automatically; if it is somewhere unusual, point Settings at `vlc.exe`.


What the TV machine needs
-------------------------

The media center itself ships self-contained; the programs it drives do not.
Three of them, only the first strictly required:

| Program                       | For                                          |
|-------------------------------|----------------------------------------------|
| **VLC**                       | playing everything                           |
| a **Chromium-family browser** | website tiles (Chromium, Chrome, Edge, Brave, Vivaldi, Opera — see the notes on branded Chrome below) |
| **yt-dlp**                    | the *Watch in Aurora* button on website pages |

One script installs whatever is missing and leaves the rest alone:

```bash
scripts/install-dependencies.sh        # Linux (apt, dnf, pacman, zypper) and macOS (brew)
```

```bat
scripts\install-dependencies.bat       # Windows, via winget; Edge already counts as the browser
```

VLC and yt-dlp are found automatically (the PATH plus the usual install
spots); the browser is chosen in Settings. A yt-dlp installed as the
standalone binary keeps itself current with `yt-dlp -U`, which is the first
thing to try when a site stops resolving. On the original Windows 7 target
there is no winget — install [VLC](https://www.videolan.org) and drop
[yt-dlp.exe](https://github.com/yt-dlp/yt-dlp/releases) anywhere on the PATH
(or point `ytDlpPath` in `config.json` at it) by hand.


Using it
--------

| Key                | Action           |
|--------------------|------------------|
| `← ↑ ↓ →`          | move selection   |
| `Enter`            | activate / play  |
| `Esc`, `Backspace` | back             |
| `Home`             | home screen      |
| `F5`               | refresh          |
| `W`                | toggle watched (on a folder: clear the marks below it) |

A video that has been played carries a **watched mark**: a check instead of the
play symbol and a dimmed title, so what is still unseen stands out. Playing a
file marks it automatically; `W` on a video line flips the mark by hand, and
`W` on a folder line clears every mark inside that folder and all of its
subfolders — handy before a rewatch of a whole series.

Single click selects, double click plays. Nothing important is mouse-only, so
a cheap USB or Bluetooth remote that emulates a keyboard is enough. The pointer
hides itself after five seconds of stillness and comes back on the first
movement.

It starts **full screen with no window decorations**, which is the default and
can be turned off in Settings. `Esc` is the Back key here, so it deliberately
does not drop out of full screen; leave with the **Exit** tile or `Alt+F4`. If
full screen ever misbehaves on the target machine there is an escape hatch that
does not need Settings:

```text
MediaCenter.exe --windowed
```

The **Sleep** tile suspends the computer and takes effect at once — there is
no confirmation, because waking it again is one keypress. The media center is
still running, and still on the home screen, when the machine comes back.
macOS sleeps through `pmset`, Linux through `systemctl suspend` (falling back
to `loginctl suspend` where there is no systemd), and Windows through
`powrprof`. One Windows caveat is outside the media center's control: where
hibernation is enabled, Windows hibernates instead of sleeping.


Slow network shares
-------------------

Before a video plays, the media center **measures how fast its file can
actually be read** — a bounded probe of a couple of seconds at most, invisible
on a healthy link. The measured rate is compared against the file's own
bitrate (its size over the duration read from the MP4 or Matroska header), and
what happens next depends on the verdict:

* **Fast enough** — the file plays from where it is, as always. While it
  streams, whatever bandwidth the picture leaves over quietly carries the
  **next episodes in the queue** into the local cache — throttled to that
  surplus, so the copy can never cause the stutter it exists to prevent. An
  episode whose copy is guaranteed to finish before the player reaches it is
  handed to the player as its local copy outright.
* **Too slow** — the file is copied into a local **network media cache**
  first, and playback starts as soon as the head start is large enough that
  the player can never catch up with the copy. The maths covers the **next
  episode in the queue too**, so an evening of episodes survives a share that
  cannot quite keep up. While this runs the screen shows a buffering card —
  title, progress bar, percentage and an estimated wait — with two keys:
  **Enter** starts playback immediately over the share (stutters accepted),
  **Esc** calls the whole thing off and returns to browsing. A copy already
  under way keeps running in the background either way.
* **Far too slow** — when building that head start would take more than a
  couple of minutes, the film starts immediately over the share, stutters and
  all, with a banner saying so — and the cache quietly takes a full copy in
  the background, so the *next* viewing plays from the local disk.

The built-in player resolves each episode at the moment it starts, so a copy
that landed during the previous episode is picked up at the boundary and the
run walks off the network as the cache fills behind it.

**Rescuing a stuttering stream (built-in player).** A file the built-in
player streams directly is measured as it starts; one that measures too slow
gets a **rescue copy** downloading behind the picture, and the overlay says
so: *"Downloading a local copy — pause a while, then resume to switch over."*
That line means exactly what the viewer would do anyway: **pause** (a stalled
player leaves the copy the share's whole bandwidth), wait a little, and press
**Space** — if the copy is far enough ahead that playback can no longer catch
its front, the resume reopens the local file at the very same position and
the rest of the film never touches the network again. A share that was fine
at the start but degrades mid-film is covered too: pausing a directly-played
network file is itself the cue to start the rescue copy. The external VLC
window cannot be switched mid-flight; there, quitting VLC and pressing play
again picks the partial download back up — the head start already copied is
credited, so the second attempt starts after a short top-up rather than a
full re-buffer.

Independently of the pre-play buffering, a network file that has been played
**twice or more** earns a permanent local copy — so the titles a household
keeps returning to stop depending on the network (or its restrictions)
altogether. Whenever a fresh local copy exists, it is preferred automatically;
a copy is dropped the moment the original changes on the share, and the
least-recently-used copies are evicted when space runs short.

The cache is the **Network media cache** row in Settings: Off, 5, 10 (the
default) or 25 GB. Off stops all copying; existing copies are still served
until the space is reclaimed. Copies live under the application data directory
(see [Where it keeps things](#where-it-keeps-things)) and one copy runs at a
time, so buffering never competes with itself for the bandwidth that was
already scarce.


Website tiles
-------------

Websites can sit on the home screen as first-class tiles — for catalogues that
live on the web rather than on a disk. The worked example is
[Mosfilm](https://cinema.mosfilm.ru), whose entire back catalogue is streamed
free and officially by the studio itself: add a tile named `Mosfilm` with the
address `cinema.mosfilm.ru` (Settings → **Websites** → **Add**; `https://` is
assumed) and it appears in a **Websites** row under the home actions.

Activating a tile behaves like playback: the media center steps out of the
way, the configured browser opens the site **full screen in app mode**, and
when the browser is closed the media center returns. Three things make the
page sofa-friendly:

* **Browser scale** (Settings, default 150%) asks the browser to draw
  everything larger — a device-scale hint, so a desktop page reads from
  across the room.
* The site opens in a **profile of the media center's own**, so the
  television keeps its own logins and cookies, apart from anyone's desktop
  browsing — and so the launch is never swallowed by a browser instance that
  is already running, which would ignore the kiosk flags.
* App mode drops the tabs and the address bar; the page is all there is.

The full treatment needs a Chromium-family browser (Chrome, Chromium, Edge,
Brave, Vivaldi, Opera) configured in Settings. Firefox is opened in its kiosk
mode without the scale hint; any other browser just gets the address. Sites
that require DRM (the big subscription services) work precisely *because*
this is a real browser and not an embedded engine.

**Full screen on a site:** `F` puts the player on the whole screen. The
site's own fullscreen button often cannot: the kiosk hands the page a window
that already fills the screen, which fools any player that reads its
fullscreen state off the window instead of off `document.fullscreenElement` —
the VK player Mosfilm embeds is one of them, and its button then does nothing
at all. `F` asks for fullscreen directly, going around the site's own idea of
the matter. Press it again to come back. It comes from the same bundled
extension as `Ctrl+Q`, so it shares that extension's limits below. On branded
Google Chrome, where the extension cannot load, the kiosk opens **maximized
instead of fullscreen**: a maximized app window does not fool the players, so
their own fullscreen buttons keep working — at the price of a title bar
whenever no film is playing. Prefer Chromium, Edge or Brave for the borderless
version.

**Watching in Aurora's own player:** on a page with a video, the extension
draws a small **▶ Watch in Aurora** button in the corner (`W` presses it too).
It hands the page's address back to the media center, which extracts the
actual stream with [yt-dlp](https://github.com/yt-dlp/yt-dlp) and plays it in
VLC — native fullscreen, the usual keys, no browser quirks — closing the
browser on the way. This needs `yt-dlp` installed (on the PATH, or point
`ytDlpPath` in `config.json` at it) and works for sites whose streams are not
DRM-protected: Mosfilm's free catalogue qualifies, the big subscription
services do not — for those the page itself remains the player. When a page
does not resolve, the button says so and the site keeps playing in the
browser; a stale yt-dlp is the usual reason (`yt-dlp -U` updates it). The
same thing is reachable from a phone as `POST /api/watch` with
`{"url": "…"}` on the remote-control server.

**Leaving a site:** `Ctrl+Q` closes the browser and the media center returns
— the same key that quits VLC, provided by a tiny bundled extension the
kiosk launch loads into its own profile. `Ctrl+W` (close window) works
everywhere as the fallback, including branded Google Chrome, which has
stopped honouring `--load-extension`, and Firefox, which does not sideload
extensions at all.


Remote control
--------------

The home screen shows a **QR code** in its bottom-right corner. Scanning it
with a phone on the same network opens a small web page with two operations:
paste an address and **open it on the TV** in the same kiosk browser the
website tiles use, or **stop** whatever is showing and return to the main
menu. Opening a second address simply replaces the first.

Underneath sits a small REST API, so the remote can grow without the page:

```
GET  /api/status          what the kiosk browser is showing
POST /api/open            {"url": "https://…"} — open it full screen
POST /api/stop            close the browser, back to the menu
```

The server listens on port **8765** and needs the same browser configured in
Settings as the website tiles. There is deliberately no authentication — it
is reachable only from the home network, and the worst a caller can do is
open a web page on the television. If the QR code does not appear, the
machine had no LAN address to advertise (or the port was taken); the log
says which.


Photographs
-----------

A folder that contains photographs — directly, or in any folder beneath it —
gets a **Slideshow** tile first in its grid. Activating it walks every
photograph under that folder, depth first in folder order, showing each one
full screen and advancing on its own; once the walk has reached the end it
loops back to the first.

The walk does not follow symbolic links to directories — a link pointing back
up the tree would let it go on for ever — so a folder whose only photographs
live under a symlinked subdirectory gets no Slideshow tile, even though the
grid still lets you browse into that subfolder and see them there.

`Enter` on a single photograph opens it the same way, except the arrows move
only through the photographs in *that* folder, there is no auto-advance, and
reaching either end simply stops rather than wrapping around.

| Key                 | In the viewer                          |
|---------------------|-----------------------------------------|
| `← →`               | previous / next photograph             |
| `Enter`, `Space`    | toggle auto-advance (slideshows only)  |
| `Esc`, `Backspace`  | back to the grid                       |

A manual `←`/`→` resets the interval rather than cancelling it, so pausing to
look at one picture does not make the next automatic advance arrive early. The
caption shows the file name and a counter: `2 of 380+` means there are at
least that many, either because a slideshow is still walking the folder tree
in the background or because the walk stopped short of the whole library;
`2 of 380` — no `+` — means the walk finished and that really is all of them.

The interval is a **Slideshow** row in Settings offering 5s and 10s; a
hand-edited `config.json` can hold anything, but the stored value is clamped to
2–60 seconds rather than rejected outright.

Supported formats are JPEG, PNG, GIF and BMP — the ones JavaFX itself can
decode. **HEIC is not shown at all.** That is what a recent iPhone produces by
default, and JavaFX cannot decode it, so a HEIC file is invisible rather than
shown as a broken frame — worth knowing before "my photos are missing" turns
into a support question. EXIF orientation is honoured, so a portrait
photograph taken on a phone displays the right way up rather than sideways.

A film's artwork — poster, folder and cover images, and any per-film sidecar —
is never listed as a photograph, wherever it sits in the folder tree.


Series and movie identification (optional)
------------------------------------------

Folders on a **TV** or **Movies** root can be identified online as they are
browsed, so a shelf of ripper-named folders gains real posters and synopses
without anyone renaming anything. It is **off by default** — scraping sends
folder names to services on the internet — and lives behind a **Series
scraper** row in Settings. Which pipeline a folder goes down is decided by
the root it sits under: the root's type has already said out loud what its
folders hold, which is the same declaration episode chaining trusts.

Three steps, each falling back gracefully to the next:

1. **What is on disk.** A TV folder is read into evidence: episodes per
   season (from `Season 1`-style folders or from `S01E01` tags) and a few
   episode file names, read the way the television orders episodes (see "Playing on a
   television"); a folder with no episode structure is not a series. Nor is
   a folder that groups other titles, such as "Animated" holding several
   series and one named "Show.S01-16", which reads like a season: when a
   folder holds two or more folders and not all of them are seasons, the
   decision model (below) is asked whether it is one series or a
   collection, and without a sure answer the folders are counted — more
   that are not seasons than seasons make a collection. A folder identified
   before this was asked is looked at again once per run, and a
   collection's old identification and poster are forgotten. On the
   server, a TV folder that holds films instead — one video, or videos that
   each carry a year, as in an anthology of films — has its films
   identified as films, and so does a folder of numbered shorts that each
   carry their own year when no series fits them (old cartoon shorts that
   the databases list as films, not as a series). A
   Movies folder must be the one-folder-per-film shape — exactly one video
   (a ripper's `sample.mkv` is ignored), no season folders, no episode tag —
   and yields the folder name, the file name, and the release year when
   either carries one ("(2017)", or the trailing year of a dotted name;
   never a leading one, so "2001 - A Space Odyssey" keeps its title).
   A title cut into numbered files (`Part 1` … `Part 5`, `CD1`/`CD2`,
   `1.of.2`, `1-ja.serija.iz.4`) is one title, looked up by its folder's
   name and checked against the parts' running times together; a name such
   as "Part 4" alone says nothing of which film it is.
   Anything that qualifies as neither is never sent anywhere.
2. **What it is called.** An Ollama model reads those names into a clean
   title — `Breaking.Bad.S01-S05.COMPLETE.1080p.x265` becomes "Breaking
   Bad", `BR2049.2160p.HDR.x265-GRP` becomes "Blade Runner 2049". The
   endpoint is Ollama's hosted service by default (its free tier needs the
   API key), or point it at an Ollama in the house (`http://localhost:11434`,
   no key). With neither, the cleaned folder name is the search term.
3. **What the database knows.** The title is searched on TheTVDB or TMDB —
   an API key to one of them is the one thing there is no scraping without,
   either database serves series and films alike, and with both keys set
   TheTVDB is used. TMDB keys are the easy ones to get: create an account at
   [themoviedb.org](https://www.themoviedb.org), then **Settings → API** —
   free for personal use, and the dialog takes either the short "API Key" or
   the long "Read Access Token". TheTVDB's v4 key comes from
   thetvdb.com/api-information, when their account creation cooperates.
   Every leading candidate is then cross-checked against what the disk
   showed. A series is checked by **shape**: a season
   holding more episodes than the candidate ever aired rules it out, which
   is how the American *The Office* is told from the British one. A film has
   no shape, so it is checked by **year**, which is what tells *Dune* (2021)
   from *Dune* (1984) — and a much-remade title with no year anywhere is
   left unidentified on purpose. Where VLC is configured, a film gets one
   more witness: libVLC — the same library the built-in player binds — reads
   the file's **running time** without playing a frame, and it is weighed
   against each candidate's official runtime. Leniently, because cuts and
   credits move runtimes honestly: close enough counts for a candidate,
   twice the length counts against it, and the extended-edition middle
   ground says nothing — it separates two candidates the names cannot,
   never overrules an exact title. No VLC, no opinion, everything else
   still works. Either way, a match that is not clearly ahead of the
   runner-up is discarded — a wrong poster is worse than none.

What was learned shows up in four places. Each identification announces
itself in the status banner as it happens. An identified folder's line is
**re-captioned with the real title** — "Breaking Bad" where the disk says
`Breaking.Bad.S01-S05.COMPLETE.1080p`. The same title **heads the page**
when the folder is browsed into, with the on-disk path a glance away in the
header's subtitle. And selecting the folder puts its **year, status and
synopsis under the poster**. The disk name still governs the sort
throughout, so the shelf keeps its order.

Whether identified or not, every browse line carries its entry's cleaned
**display name** — extension gone, dots and underscores spaced, ordering
prefixes, leading `SxxEyy` tags and a parent folder's echoed name dropped —
so `Breaking.Bad.S01E01.Pilot.mkv` inside "Breaking Bad" reads simply
"Pilot".

On disk, it is written into the title's folder itself: a hand-editable
`aurora-series.json` or `aurora-movie.json` (title, year, overview, status,
the database and its id) and a `poster.jpg` — but never over artwork that is
already there. That file is the whole database: the metadata travels with the folder,
every machine that can see the share sees it, and deleting the file is how
you ask for a re-scrape. Scrapes run one at a time in the background; a
folder that found no confident match is retried on the next start, when the
missing season — or the year a rename adds — may have arrived.

Films that sit as **loose video files** directly on a Movies shelf get
folders of their own first: `Movies/Heat.1995.mkv` becomes
`Movies/Heat.1995/Heat.1995.mkv` — the folder named exactly after the file,
no cleverness — with its subtitles and sidecar artwork moved in alongside,
and the new folder queued for identification right away. Watched marks and
the recently-played list follow the moved file, so tidying never un-watches
anything. It is a pure rename on the same volume, and the caution is broader
still than the scraper's: a file with an ordering prefix or episode tag is
part of a run and never folded away, a folder *named for* one of its videos
is already that film's home — extras beside it and all — and is left whole,
and samples, collisions and any doubt leave a file exactly where it was.

### Setting up Ollama

Ollama is optional — without it, folder names are searched as they are,
which is fine for tidy libraries and hopeless for
`BrBa.COMPLETE.720p.x264-GRP`. There are two ways to have it, and the settings
dialog (**Settings → Series scraper → Configure…**) takes either:

**The hosted service (the default endpoint).** Nothing to install; a title
guess is one tiny request, so the free tier's limits are far more than this
feature ever uses.

1. Create an account at [ollama.com](https://ollama.com).
2. Create an API key at [ollama.com/settings/keys](https://ollama.com/settings/keys).
3. Paste it into **Ollama API key**. Leave the endpoint
   (`https://ollama.com`) and the model (`gpt-oss:20b`) as they are — any
   other model the hosted service offers works too.

Without a key the hosted endpoint turns requests away, and the media center
knows it: it skips the call entirely rather than waiting out a timeout per
folder, and scrapes with the folder name alone.

**An Ollama in the house (no account, no key).** The
[open-source Ollama](https://ollama.com/download) running on any machine that
is on when the media center is — a desktop, the NAS if it has the memory. A
small model is entirely enough for reading folder names:

```bash
ollama pull llama3.2     # ~2 GB; qwen3:4b works too
```

Then set **Ollama endpoint** to where it listens — `http://localhost:11434`
on the same machine, `http://desktop:11434` or `http://192.168.1.20:11434`
across the LAN — put that model's name into **Ollama model**, and leave the
API key empty. One caveat for the across-the-LAN case: Ollama binds to
localhost unless told otherwise, so on the machine running it set
`OLLAMA_HOST=0.0.0.0` (an environment variable) before starting it.

Either way, a quick check that the endpoint answers, from any machine that
can reach it:

```bash
curl http://desktop:11434/api/tags        # local: lists the pulled models
```

Nothing else is needed — the media center speaks Ollama's standard chat API,
which is the same for both.


How it is put together
----------------------

```
JavaFX Media Center
        |
        +-- MediaScanner ........... local disks, UNC/SMB paths
        +-- ArtworkResolver ........ local poster/folder/cover images
        +-- ScrapeService .......... Ollama title guess, TheTVDB/TMDB metadata
        +-- PlaybackHistory ........ recently played
        +-- PlayerLauncher ......... external VLC process
        +-- PlatformServices ....... VLC discovery, sleep, data directory
```

Four Gradle subprojects, each a Java module. `core` is everything that knows
about media but not about screens, and depends on nothing but the JDK; `app` is
the JavaFX media center and everything that packages it; `server` and `ingest`
are the two headless programs described under *Playing on a television*, each
depending on `core` alone. The root build file holds only what all share: the
Java release, the compiler flags and the test setup.

```
core/src/main/java/
    module-info.java               module media.center.core
    mediacenter/media/             MediaRoot, MediaItem, MediaScanner, artwork
    mediacenter/scrape/            evidence, Ollama, TheTVDB/TMDB, matchers
    mediacenter/config/            ApplicationSettings, SettingsStore, Theme
    mediacenter/history/           PlaybackHistory, HistoryStore
    mediacenter/json/              small JSON reader/writer
    mediacenter/logging/           the rotating log file every head writes

app/src/main/java/
    module-info.java               module media.center
    mediacenter/                   Main, MediaCenterApp
    mediacenter/ui/                views, shell, tile grid, artwork cache
    mediacenter/ui/components/     tiles, grid, motion, activation gate
    mediacenter/playback/          PlayerLauncher, VlcPlayerLauncher, service
    mediacenter/platform/          Windows / macOS / Linux services
    mediacenter/remote/            remote-control HTTP server, QR encoder
```

`./gradlew run`, `test`, `jlink` and `packageZip` work from the root as they
always did; the application image and the archive are written under
`app/build/`.

**Dark by default, light available.** A media center is normally used in a dim
room, the player it hands over to is fullscreen black, and posters read better
against a dark page — so dark is the default, as it is in Kodi, Plex and every
TV interface. Light suits a bright room. Switch it in Settings; the choice is
remembered.

The layout rules live in `mediacenter.css` and carry no colours of their own:
every colour is a `-mc-*` variable supplied by `theme-dark.css` or
`theme-light.css`, exactly one of which is applied alongside it. Focus is shown
as a tinted fill plus a coloured outline plus a small lift, because on a light
page an outline alone does not carry across a room.

Design rules the code follows:

* **The JavaFX thread never does I/O.** Scanning, artwork lookup, waiting for
  VLC and saving settings all run on virtual threads and marshal results back
  through `FxTasks`. A disconnected NAS cannot freeze or crash the UI.
* **VLC does the playing.** By default VLC is started as its own process, with
  a `ProcessBuilder` argument list — never a composed shell string — so spaces,
  Unicode names and UNC paths need no quoting. Settings can instead switch on
  the **built-in player**, which binds the same install's libVLC through
  `java.lang.foreign` (no JNA, no extra modules) and draws each decoded frame
  into the page itself — same codecs, same subtitles, but the queue, the
  overlay and per-episode history belong to the application. It answers to
  `Ctrl+Q` as well as `Esc`, so leaving whatever has taken the screen — VLC's
  own window, the kiosk browser, or this page — is one key everywhere.
  Photographs are the one thing played by neither: a still image is not
  playback, and the application decodes and draws them itself.
* **No dependencies at runtime.** The JDK and JavaFX cover everything; the
  handful of small JSON files are read and written by `mediacenter.json`.
* **Errors are readable from the sofa.** Stack traces go to
  `logs/application.log`, the screen gets one plain sentence.
* **Input is treated as remote input.** Activation ignores key auto-repeat, so
  a held Enter — or a remote whose button sticks — cannot relaunch a film the
  moment the media center returns from playback. See `ActivationGate`.
* **Motion is feedback, never decoration.** Focus lifts, pages slide the way
  you travelled, artwork fades in when it finishes decoding. Everything is
  under a quarter of a second and nothing delays input.
* **Only the modules actually used.** In particular `javafx.media` is *not*
  required — this application never decodes media. The linked runtime image
  contains 13 modules (the application's own `media.center.core` being the
  latest addition).


Where it keeps things
---------------------

| Platform | Directory                                        |
|----------|--------------------------------------------------|
| Windows  | `%APPDATA%\SimpleMediaCenter\`                   |
| macOS    | `~/Library/Application Support/SimpleMediaCenter/` |
| Linux    | `$XDG_CONFIG_HOME/SimpleMediaCenter/`            |

```
config.json      VLC path, browser, full screen, theme, media roots, website tiles
history.json     recently played
media-cache/     local copies of network media, and the index that tracks them
logs/            application.log (rotating, 3 x 1 MiB)
```

`config.json`:

```json
{
  "vlcPath": "C:\\Program Files\\VideoLAN\\VLC\\vlc.exe",
  "fullScreen": true,
  "theme": "DARK",
  "slideshowSeconds": 5,
  "browserScalePercent": 150,
  "mediaRoots": [
    { "id": "…", "name": "Movies", "path": "\\\\synology\\video\\Movies", "type": "MOVIES" }
  ],
  "websites": [
    { "id": "…", "name": "Mosfilm", "url": "https://cinema.mosfilm.ru" }
  ]
}
```

A corrupt file is moved aside as `config.json.corrupt` and the application
starts with defaults rather than refusing to run.

SMB credentials are **not** handled here: Windows owns share connectivity, and
nothing resembling a credential is ever logged.


Building the application images
-------------------------------

A `jlink` runtime image only runs on the platform it was linked for, so there is
no cross-building: each platform is built on its own runner with its own
Liberica JDK 25 Full.

| Runner            | Artifact                           | Runs on                |
|-------------------|------------------------------------|------------------------|
| `windows-2022`    | `Aurora-MediaCenter-windows-x64`   | Windows x64            |
| `macos-15`        | `Aurora-MediaCenter-macos-aarch64` | Apple Silicon Macs     |
| `macos-15-intel`  | `Aurora-MediaCenter-macos-x64`     | Intel Macs             |
| `ubuntu-22.04`    | `Aurora-MediaCenter-linux-x64`     | Linux x64              |

Both macOS architectures are built because an arm64 image cannot run on an Intel
Mac at all — Rosetta translates x86_64 to arm64, not the other way round.

Two workflows, because the images are expensive and nothing in CI consumes
them:

| Workflow | Runs on | Does |
|---|---|---|
| `ci.yml` | pull requests, pushes to `master` | compile, test and `jlink` on all three platforms |
| `release.yml` | a `v*` tag, or run by hand | full validation, then `jpackage` + zip attached to a release |

CI stops at `jlink` on purpose: linking is what catches a broken module graph or
a JDK without the JavaFX jmods, and it costs seconds.

### The icon

Two different icons, for two different things. The taskbar button of a *running*
window comes from the application itself, which loads the PNGs under
`app/src/main/resources/mediacenter/ui/icon/` — several sizes, because handing a
window manager only the large one leaves it to squeeze 256 pixels into 16. The
installed application, its shortcut and its `.exe` take the icon `jpackage`
embeds, and every desktop insists on its own container:

| Platform | File                      |
|----------|---------------------------|
| Windows  | `packaging/MediaCenter.ico`  |
| macOS    | `packaging/MediaCenter.icns` |
| Linux    | `packaging/MediaCenter.png`  |

All of them are generated from `packaging/icon-source.png`. On a Mac, `sips`
resizes and `iconutil -c icns` builds the macOS container; the `.ico` is a
handful of PNGs in an icon directory, which Windows has read since Vista.

### Cutting a release

Tag a commit as a release candidate and let the pipeline decide whether it
becomes a release:

```bash
git tag v1.2.3-rc1 && git push origin v1.2.3-rc1
```

```
v1.2.3-rc1
    ↓  full test suite + application image on every supported platform
    ↓  each image checked: bundled runtime executes, JavaFX natives present
    ↓  all three pass
tag the same commit v1.2.3
    ↓
GitHub release v1.2.3, notes generated from the commits and merged PRs
    ↓
Aurora-MediaCenter-{windows-x64,macos-aarch64,macos-x64,linux-x64}.zip attached
```

If any platform fails, nothing is promoted and no release appears — fix it and
tag `-rc2`. The images attached to the release are the ones that were
validated, not a rebuild of them.

Tagging `v1.2.3` directly skips the candidate step and does the same thing in
one go.

Running the workflow by hand builds the images and leaves them as workflow
artifacts **without creating a release** — that is the way to get a build onto
the laptop without cutting one. Each artifact is named for its platform and the
time the run started, `Aurora-MediaCenter-windows-x64-20260823-1530`, so two
downloads of the same commit can be told apart in a downloads folder.

GitHub wraps every artifact in a zip of its own. Windows therefore uploads the
image unwrapped, and its download is a single zip holding `MediaCenter/`. macOS
and Linux cannot do the same: the uploader drops the executable bit and follows
the symbolic links inside a `.app` bundle, so those two upload the zip the build
made and their download is a zip inside a zip. Release assets are always the
plain per-platform zip. GitHub lets a manual run pick a tag rather than
a branch, so publishing from one is possible, but it has to be asked for by
ticking `publish`; fetching a build for testing cannot create a release by
accident.

One thing worth knowing before editing `release.yml`: the promoted `v1.2.3` tag
is created with `GITHUB_TOKEN`, and GitHub deliberately does not start a
workflow for such a tag. That is why validation and publication live in the same
run rather than the release tag triggering a second one.

Locally, `./gradlew packageZip` always builds for the machine you are on and
names the archive after it.

Download `Aurora-MediaCenter-windows-x64.zip` from the release, copy it to the
laptop, unzip, and run `MediaCenter.exe`. No JDK, JRE, `JAVA_HOME`, PATH change
or JavaFX installation is needed on the target machine.

CI can prove that the Windows build links, packages and is structurally
self-contained. It **cannot** prove Windows 7 compatibility — the runners are
modern Windows Server. Smoke-test a new artifact by hand on the laptop:

```
launch → UNC share opens → browse → play → quit VLC → UI returns → desktop
```


### Running the macOS image

The macOS images carry only jpackage's ad-hoc signature, because a Developer ID
certificate requires a paid Apple Developer Program membership. macOS refuses to
open such an application when it has been *quarantined*.

Quarantine is applied by whatever downloaded the file, and command-line tools do
not apply it — so downloading a release without a browser sidesteps the problem
entirely, and is the recommended way to fetch a build:

```bash
gh release download v1.2.3 -p 'Aurora-MediaCenter-macos-*.zip'

unzip Aurora-MediaCenter-macos-aarch64.zip     # Apple Silicon
unzip Aurora-MediaCenter-macos-x64.zip         # Intel

open MediaCenter.app
```

`curl -LO <asset-url>` works the same way. Pick the archive that matches the
machine: an arm64 image cannot run on an Intel Mac at all, and Rosetta does not
help — it translates x86_64 to arm64, not the other way round.

#### If it was downloaded with a browser

Clear the attribute once, after unzipping:

```bash
xattr -dr com.apple.quarantine MediaCenter.app
open MediaCenter.app
```

That is once per download, not once per launch: the attribute is stored on disk,
so the unzipped application keeps working afterwards, including after moving it
to `/Applications` and after a reboot. `-r` matters, because the files inside the
bundle carry the attribute too, not just the `.app` itself.

#### "Damaged" is a different problem

If macOS calls the application *damaged* rather than *from an unidentified
developer*, quarantine is not the cause: the bundle itself is broken, usually
because archiving lost the symbolic links or the executable bits and invalidated
the ad-hoc signature. These tell the two apart:

```bash
codesign --verify --deep --strict MediaCenter.app ; echo "exit: $?"
ls -l MediaCenter.app/Contents/MacOS/MediaCenter
```

Development notes
-----------------

`./gradlew run` and `./gradlew test` work on any JDK 25: when the selected JDK
does not bundle JavaFX, the build falls back to the OpenJFX artifacts from Maven
Central. That fallback is for development only — `jlink` needs real jmods:

```bash
./gradlew packageZip                                  # Liberica Full JDK
./gradlew packageZip -PjavafxJmods=/path/to/jmods     # any other JDK
```

### Looking at the interface

The tests cover no layout — there is no rendered scene in them — so a screen is
checked by having the application draw itself into a PNG and quit:

```bash
./gradlew run --args="--snapshot=/tmp/home.png"
./gradlew run --args="--snapshot=/tmp/browse.png --snapshot-keys=ENTER,ENTER"
```

`--snapshot-keys` presses those keys first, a second and a half
apart, which is how a screen below the home page is reached. The image comes
from the scene rather than from the desktop, so nothing has to be watching: no
screen-recording permission is involved — macOS refuses that outright to an
unsigned parent process — and the television the application really runs on has
nobody sitting in front of it.

`mediacenter.ui.PngWriter` encodes the file by hand. `ImageIO` would have meant
adding `java.desktop` to the module graph, and a debugging flag is no reason to
grow the runtime image.

The screen still has to be awake. JavaFX draws through the window server, so a
display that has gone to sleep — `ioreg -n IODisplayWrangler -r -d 1` reporting
`CurrentPowerState=0` — produces no image and the run hangs until it is killed.

### Installing a Full JDK locally

`jlink` and `jpackage` fail with **No JavaFX jmods found** when the selected
JDK is a plain one. The standard Liberica build ships no `javafx.*.jmod` — only
the "Full" variant does, and on SDKMAN those carry `.fx` in the identifier:

```bash
sdk install java 25.0.4.fx-librca
ls "$(sdk home java 25.0.4.fx-librca)/jmods" | grep javafx   # expect 7 files
```

Gradle detects every SDKMAN candidate and picks the highest matching Java 25,
so installing it is normally all it takes. The one thing that overrides that is
`JAVA_HOME`: whenever it points at a JDK that satisfies the toolchain, Gradle
uses it and ignores the rest. A shell left on a plain JDK 25 by `sdk use` keeps
failing, so either switch the shell or name the jmods directory explicitly:

```bash
sdk use java 25.0.4.fx-librca                                       # this shell
./gradlew packageZip -PjavafxJmods="$(sdk home java 25.0.4.fx-librca)/jmods"
```

The override is a plain directory of jmods; it does not have to come from the
JDK doing the linking, so a Gluon JavaFX jmods download works the same way.

To build and test against a different Java release (for example on a machine
that has no JDK 25 yet):

```bash
./gradlew test -PjavaLanguageVersion=21 -PjavafxVersion=21.0.12
```

The tests cover the logic that does not need a rendered scene: extension
recognition, display-name normalization, artwork resolution, settings and
history serialization, media-root configuration, error messages, and the whole
playback lifecycle through a fake `PlayerLauncher`. They never need a NAS or a
real VLC installation.


Playing on a television, without the JavaFX application
-------------------------------------------------------

Two headless programs share the application's non-UI code (the `core`
module). Both read one file, `tv.json`, from the data directory —
`%APPDATA%\SimpleMediaCenter` on Windows, `~/.config/SimpleMediaCenter` on
Linux, `~/Library/Application Support/SimpleMediaCenter` on macOS — or from
wherever `--config <file>` points. The server writes a new one when there is
none, naming no library yet: its page then shows only **Settings**, where the
library's folders are added. [`config.example.json`](config.example.json)
lists every key. The ingest tool needs a library to file into, so it refuses a
file that names none.

### The television server

```bash
./gradlew :server:installDist
server/build/install/aurora-tv-server/bin/aurora-tv-server --config tv.json
```

An HTTP server (port 8642 by default) that shows the library exactly as the
folders are on disk and lets a television's browser play the files directly.
Released versions come ready to install, for Windows, Linux, macOS and Docker;
see *Installing it* below.
Open `http://<this machine>:8642/` on the television: arrows move, OK opens or
plays, Back goes up. Down from the last row goes round to the first; up from
the first reaches the settings button, and up again the last row. The
television's page lives at `/tv/`; a television asking for `/` is sent there,
so the address stays the same on it. A film alone in its folder is the film:
OK on the folder plays it (or asks whether to resume), and the web app opens
the film's page; the folder's menu still has "Open the folder". Headings and
the path above them use the titles films and series are known by, not their
release's folder names.

A film that came in parts is one film. In a `movies` root, files of one folder
named alike but for the number after `cd`, `disc`, `disk`, `dvd` or `part`
(`Film.cd1.avi` and `Film.cd2.avi`, `Going.Postal.Part1.avi`, `Urga (CD1).avi`,
`Part 1.avi` to `Part 5.avi`), numbered from 1 without a gap, are listed as
one row, as long as the parts together. Anything else that differs keeps them
apart, so "Deathly Hallows Part 1 (2010)" and "Part 2 (2011)" stay two films.
With converting on, the film is offered for converting, which makes one MP4 of
its parts (below); afterwards it has one timeline, one resume point and one
watched mark. Without converting, the parts play one after another, and the
film is watched once its last part is. Parts in folders of their own (`CD1/`,
`CD2/`) are not joined.

When the connection drops for a moment, the television's player does not
stay stuck: once the picture has stood still for 12 seconds (a little longer
on each further try), or the video fails after it has played, the page says so
and opens the video afresh where it had got to, after 1, 3, 5, 10, 20 and 30
seconds if need be, before it gives up. The server's log says how each sending
of a video to the television went: how much of it, and how long it waited for
the share and for the television. A video still converting is left to wait for its next part.

No folder is an empty box. One without a picture of its own borrows one: a
season its series' poster (and so do its episodes), a folder of photographs
its first photograph, and any other the first picture found inside it, up to
two folders down, so a genre shows one of its films and a root one of its
genres'. Right after the server starts, while the shares are still being read,
a picture may only appear the next time the folder is shown.

The same address on a tablet, a phone or a computer opens the **web app**,
made for touch and a mouse: the library as posters or a list, a video's page
with Resume, Play and Mark as watched, playing in the browser with the next
episode offered at the end, photographs with swiping, music that keeps
playing while you browse, **every** setting, and the status. Watched marks
and resume points are the server's, so a film stopped on the television goes
on from there on the tablet. A file the television cannot play is tried in
the browser, which may play it; where it cannot, converting is offered as on
the television. The plan for the web app is
[docs/development/web-app-plan.md](docs/development/web-app-plan.md).

Each film and folder row has a menu: open it with its "⋯" button, the right
arrow or a right click, and close it with the left arrow or Back. Where the row
has details beside the list (photographs and music), the channel keys (CH ▲▼)
scroll them while the focus stays on the row.

A folder's menu plays everything in it and in its folders, in order, from the
start or from the first video not yet watched. Videos are in the order they
are watched: where every video in a folder names its place (`S01E02`, `1x02`,
`Episode 2`, `1. díl`, `Tom 2`, a leading `02 - `, a `- 001 -` between
dashes, `201` for season 2, episode 1, or a bare `S07` with no episode after it),
by season and episode; otherwise by name, numbers read as numbers. In a folder
of films below a `movies` root, a trilogy's say, the films (and, apart from
them, the folders) are in the order they came out where every one has its year
from TMDB; a root's own list stays by name. In a folder of episodes, and
anywhere in a root of the kind `tv`, the next video follows the one that ends:
in its last five seconds a small "Up next" in a corner names it, and Back
then stops instead. When a
season's folder is done, the next folder beside it carries on from its first
episode, where its name reads as a season ("Season 2", `S02`, "2. řada",
"Staffel 3", or just "2"), and "Up next" names it; a folder of extras after the
last season is not played.

Paused, a video shows a row of controls under its time: Previous, −10 s,
Resume, +30 s, Next, Stop, and, where there is a choice, Audio and Subtitles.
Left and Right walk the row and OK uses the one in focus; Play, Rewind,
Fast-forward, Stop and Back do what they always do. Presses of −10 s, +30 s,
Left and Right in a row add up on the bar and make one jump once they stop;
on the television the server sends the video from that point on, as its player
can only read a file from the beginning. That can only be from a keyframe, so a
jump, or playing on from where a video stopped, may land some seconds earlier
(in most films up to ten or so); the time shown is where it really is, and a
jump forward never ends up behind where it set out, except at the very end of a
video. Previous goes back to the
start of the video, or, in its first fifteen seconds, to the video before it
in the folder; Next goes on to the one after, and each keeps where the other
stopped. Every subtitle file beside the video is offered (`Film.vtt`,
`Film.en.vtt`, `Film.cs.vtt`, named by their language), and Off; the choice,
and the audio language, carry on to the next episodes. Audio tracks can be
chosen only where the television's browser lets a page choose them.

Samsung's TV browser may use the arrows to move a pointer, with OK clicking
whatever is under it. The page works that way too: pointing at a row selects
it, one click opens or plays it, and the "⋯" button opens the menu. It cannot
use a held OK, because that browser reports OK only once it is let go.

- **On a video:** mark it watched or not watched. If it stopped part-way,
  you can also play it from the beginning or forget where it stopped.
- **On a folder:** mark everything inside it, subfolders included, as watched
  or not watched. Hidden folders are left alone.

While a video plays, the television tells the server where it is every ten
seconds, and again when it is stopped or the television is switched off, so
switching off mid-episode keeps the place. A video that gets stuck is opened
again where it was, a little further on each time if it sticks at the same
point; after a few tries it stops there and says so.

Marking a video watched forgets where it stopped, as finishing it would. The
marks are the JavaFX application's own, in the shared `watched.json`.
Marking a folder not watched starts it over: where its videos stopped, and
which was seen last, are forgotten too.

In a root of the kind `tv`, a series goes on where it stopped. Its folder, and
each season's, starts with **Continue**, naming the episode that comes next;
the top of the root starts with **Continue *series*** for each series seen
lately, the last seen first. The episode seen last decides, by where it was
left: in its first third it starts again from the beginning, in its middle
third it plays on from where it stopped, and in its last third, or finished,
the first episode after it not yet watched plays; the rest of the series
follows, leaving out episodes already watched. Episodes that play one after
another follow the same thirds, and choosing one left part-way asks first,
with the answer the thirds suggest offered first (for one in its last third,
**Play the next episode**). Films play on from where they stopped. A series seen long ago,
gone from the history of the last 60 viewings, goes on after its last episode
marked watched. A series not begun, or watched to its end, offers none.
A series is the folder that holds its episodes, or the folder above when that
one is a season among seasons, however deep: in a folder of cartoons, "The
Simpsons" is the series, not the folder of cartoons, which offers no Continue.

The top of the library starts with **Continue watching**, on the television
and in the web app: those same series from every root of the kind `tv`, and
the films stopped part of the way (past their first 30 seconds) from the other
roots of videos, up to eight, the last seen first. A series plays on through
the rest of it, as its own Continue does; a film plays from where it stopped.
Not wanting to go on with one, take it out: on the television, the row's menu
(Right, or the ⋯) has **Remove from Continue watching**; in the web app, the
card's ✕; a series' own Continue row, in its folder and its seasons', has the
same in its menu. It stays out everywhere, there, at the top of its root and
in its folder, until something of it is played again; what was watched, and
where it stopped, are kept (`continue-set-aside.json`).

On the television the top of the library is in sections, each a heading to
open or fold with OK: **Continue watching** starts folded, the **Library**
open, and Today's pick is one row between them. Inside Today's pick, **Films**
and **Series** start folded too. What was opened or folded stays so until the
page is loaded again.

Below it comes **Today's pick**: five films and five series the library does
not have, chosen each day for the taste the library shows. Nothing is
downloaded; each is its poster, its name and year, how well it is liked, its
story, and a line on why it fits. It needs a TMDB key (Settings); the text
model, where one is set up, does the choosing.

Each day some of the library's titles that TMDB identified are taken as
seeds, those watched to the end most often, and TMDB is asked what it
recommends to those who liked each. Left out are what the library has, what
was offered on an earlier day, and what few people voted for or liked (below
6.8 of 10, or fewer than 300 votes for a film, 150 for a series), which is
most of what is merely new; what several seeds lead to comes first. The text
model is then told what was watched and what else is kept, and chooses among
the best two dozen, saying why each fits; without a model they are taken as
they rank.

Not interested in one, say so: on the television, OK on a pick (or its menu)
has **Not for me**; in the web app, the card's **Not for me** button. It goes
for good, another takes its place, and it teaches the days to come: the
library's titles that led to it count for less as seeds, and the model is told
what was turned down so that it steers away from the like. The day's pick, what
was offered and what was turned down are kept in `daily-pick.json`.

To read more about one, set **Look up today's films at** and **Look up
today's series at** in Settings (`scraper.pickFilmSearchUrl`,
`scraper.pickSeriesSearchUrl`) to a search address with `{title}` where the
title goes, for instance `https://www.google.com/search?q={title}%20{year}`;
`{year}` is its year. Each film or series then has **Look it up**, where the
address for its kind is set: on the television in
its menu, opening the address in the television's own browser while Aurora
waits behind it; in the web app a button that opens it in a new tab. The
television needs the Aurora app from version 1.1.0 for this, built and
installed again as in the development guides.

#### Titles and posters

In roots of the kind `tv` or `movies`, the server identifies folders the way
the JavaFX application does (above): the folder name, read by Ollama when it
has a key, is looked up on TMDB or TheTVDB, and the candidates are checked
against what is on disk. A folder that is identified shows the title and year
it is known by, with its story beside the poster, and gets a poster where it
has no cover of its own. Folders are offered as they are listed, one at a
time in the background; the next visit shows what was learned.

Unlike the application, the server keeps everything it learns in its state
folder, under `scraped/`, one small folder per title (a `subject.txt` in each
says which). The media is only ever read, and no file is moved.

The keys live in the `scraper` section of `tv.json`, or on the settings page's
Titles and keys tab. A TMDB or TheTVDB key is the one that is needed; keys a file
still keeps under `ingest`, where they used to be, are read from there and
move on the next save.

```json
"scraper": {
  "enabled": true,
  "tmdbApiKey": "…",
  "ollamaApiKey": "…",
  "jevApiKey": "…"
}
```

With a `jevApiKey`, a folder the matcher would not settle gets a second
opinion: TypeSafe's Jev decision model, through DefAPI's
`/api/v1/decisions`, is asked which of the candidates it is, with "none of
these" as an answer, and a pick counts only at 80 % probability or more. It
is asked only after the matcher declined, so it adds matches and never
overturns one.
The same model is asked whether a TV folder with folders inside is one
series or a collection of several, and its answer counts at the same 80 %.

A name can belong to a cartoon and a live-action film alike — Disney's
*Hercules* and the one with Dwayne Johnson. When the candidates a name could
be are of both kinds (TMDB's genres say which is which), the server looks at
the file: ffmpeg takes three stills from around the middle, at 40, 50 and 60 %
of its length, clear of intros and credits, and an Ollama vision model
(`ollamaVisionModel`, `gemma4:31b` by default) says of each whether it is
animated. The majority rules out the other kind before the matching. Only
files with such a conflict are looked at, and the stills are read from
ffmpeg's output: nothing is written.

Episodes of a series TMDB identified show their names alone, as "Pilot", with
"Season 1, episode 1" and their own stories beside the list. A season is
fetched once, when one of its episodes is first listed, and kept under
`scraped/episodes/`. Where TMDB has no English name for an episode, only
"Episode 40", the name in the series' own language is used.

Where a file's name does not find its episode, the whole series is lined up
with TMDB's episode list, once, in the background, and kept under
`scraped/alignments/`. Seasons the disk numbers differently but holds alike
(as many, with as many episodes each, in order) take TMDB's numbers. Otherwise
the files whose names found their episodes anchor the rest: between two
anchors, files and episodes pair off in order where there are as many of each,
and where there are not, the Ollama model is asked to pair them by their
titles. It is asked only where TMDB names the episodes, and again only when
the files or TMDB's list change.

The settings page's Status tab counts what the language models were asked:
requests and tokens per service and model, kept in `model-usage.json` in the
state folder, with a button to start counting afresh. Ollama reports its
tokens; for Jev they are guessed from the length of the text, about four
characters to a token, unless it reports them. The cost is the tokens at the
prices set in `tv.json` beside the keys (`ollamaPricePerMillionTokens`, 0 for a
subscription; `jevPricePerMillionTokens`, DefAPI's 0.084 dollars). With
`ollamaPriceOnDefapiPerMillionTokens` set, the table also says what Ollama's
work would have cost on DefAPI.

The television's browser passes the remote's keys, Back included, to the page
only in full screen, so on a television the page goes full screen at the first
key press. That browser spends a Back on leaving full screen without telling
the page, so leaving full screen counts as Back: it stops the film, closes the
dialog or goes up a folder, and the page goes straight back to full screen. Back also works if full screen is left: playing a film or opening a
dialog adds an entry to the browser's history, and the browser's own Back
closes it.

A file is offered for playing when it is an MP4 with H.264 or HEVC video, AAC
audio and its index in front; every other video is listed, greyed, as "can't
play here" (in the web app "not for the TV") — or as "convert & play" when
converting on demand is switched on (below). Whether a file qualifies is read from its
header in the background and remembered, so a slow share delays a badge, never
a page.

| Request | Answer |
| --- | --- |
| `GET /api/ls?path=<relative>` | folders and files: name, size, `tvReady`, duration, watched, resume position, artwork; in a `tv` root, the series to continue |
| `GET /api/continue` | Continue watching: the series to go on with and the films stopped part-way, as `{title, series?, next}`; `pending` while a folder it needs is being read |
| `GET /api/picks` | Today's pick: `{entries: [{kind: "film" or "series", id, title, originalTitle?, year?, overview, poster?, art?, rating, votes, language?, why, because, search?}], pending?}`; `search` is the title's lookup address when `scraper.pickFilmSearchUrl` or `scraper.pickSeriesSearchUrl`, for its kind, is set; `pending` while the day's is still being chosen, meanwhile the last day's |
| `POST /api/picks` | `{"kind": …, "id": …}`: turns a pick down for good; answers with the day's picks, a spare in its place |
| `GET /api/ls?path=:picks` | Today's pick as a folder of `pick` rows, as the television opens it from the top of the library |
| `POST /api/continue` | `{"path": …}`, a row's `series` or film: takes it out of Continue watching, and a series' Continue out of its folder, until something of it is played again |
| `GET /media?path=…` | the file, with `Range` support (`206`, `Accept-Ranges`) |
| `GET /art?path=…` | the folder's or file's cover, found the way the application finds it; a folder without one borrows one (below), a folder of photographs redirects to its first photograph's small copy |
| `POST /api/progress` `{path, position, duration}` | stores where the viewing stopped; marks watched at 90 % |
| `POST /api/watched` `{path, watched}` / `{path, forgetResume: true}` | marks a video, or everything inside a folder, watched or not (a folder not watched forgets its viewings too); forgets where a video stopped |
| `POST /api/convert` `{path}` / `GET /api/convert?path=…` | starts converting a video, or says how it is going |
| `GET /live/<id>/<file>` | the live HLS stream of a conversion under way |
| `GET /api/settings` / `POST /api/settings` | every setting; saves a change and restarts |
| `GET /api/status` | what runs in the background: labelling, the music's passes, conversions, ffmpeg |
| `GET /api/ls?path=<music root>/:radio` | Favorites, then the ready-made lists; `…/:radio/:favorites` the stations kept; `…/:radio/:find:<words>` those the directory finds; `…/:radio/:popular`, `…/:radio/:genre:<genre>`, `…/:radio/:language:<language>` a list's stations; `…/:radio/:like:<names>` stations like artists or albums |
| `POST /api/radio` `{keep: id}` / `{drop: id}`, `GET /api/radio?playing=<id>` | keeps a station found or lets one go; what a station says it is playing |
| `GET /radio/stream?id=…` | a station's sound, passed on as it comes, what it says it plays taken out |

Folders whose names start with `_`, and the names under `hiddenFolderNames`,
are not listed. Watched marks live in the same `watched.json` the JavaFX
application uses; resume positions are stored in `history.json`, which the
application reads and preserves. There is no authentication: it is meant for
a home network.

#### Photographs

A root of the kind `photos` shows its folders' photographs (JPEG, PNG, GIF,
BMP, and through ffmpeg HEIC, HEIF, WebP, AVIF and TIFF) after their folders.
OK on one shows it full screen, Left and Right step through the folder's,
stopping at the first and the last, and OK, Play or Pause starts and stops
them moving on by themselves. Stopped, a thin line along the bottom names the
keys. Every folder
starts with a "Slideshow" row, also in a folder's menu, that shows every
photograph in it and in its folders in the order they were taken: the date
taken in a JPEG's EXIF header, else the file's time. The slideshow starts once
every photograph is found and dated; the dates are kept beside the small copies
(`dates.json`), so the next time only new photographs are read. In the
television app the screen saver stays off while a slideshow moves on by itself.

Beside the list, a photograph's pane shows it small and, below, all that is
known about it: what the vision model saw (its line, tags and how many people),
where and when it was taken, the labels given it by hand, what its camera wrote
(camera and lens, exposure, focal length, size, position and altitude) and the
file. The channel keys scroll those details from the list, and Right opens the
photograph's menu as on any row. With a pointer, the wheel scrolls them, and a
click holds them for Up and Down to scroll until Left or Back. Nothing is asked
of the model for them (`/api/photo-details`). A photograph's day is written the
same way in the list and in the viewer, as "28 Oct 2023".

Music has the same pane (`/api/music-details`). Beside an album's folder: its
cover, then artist, album, year, genre, number of tracks and size from its
files; what the model made of the album (moods, energy, genres, decade,
language, what it suits); the labels given by hand; and each track with its
moods, energy and tempo. An artist's folder lists its albums, each as the model
labelled it. Beside a track: what the model made of it, its measured tempo,
loudness and liveliness, its album's label, the labels given by hand and the
moods and energy the mixes use for it. Only the slideshows' music folder is
labelled by the model; what it has not labelled yet is left out of the pane,
not listed as missing.

Beside an artist's folder (one whose albums are in folders of their own) the
pane shows the artist's picture, what Wikipedia says about them (its short
description and the article's opening) and, where Ollama is set up, up to five
facts the model picked out of the article, taken only from what it says; then
the albums, each as the model labelled it. The article is looked up once, in
the background, and kept in the state folder (`artists/`); an artist nothing
was found for is asked about again after 30 days. Turn it off with
`music.artistInfo`. `music.artistInfoUrl` is English Wikipedia's address; the
check that a page is about music reads English words, so another language's
Wikipedia would find little.

In a corner beside each photograph are a line about it, where it was taken
and when; one whose GPS position names its place has that and no line. The
line is written by Ollama's vision model (`scraping.ollamaVisionModel`)
from the 640-pixel copy when the photograph is first shown or is next in line,
two at a time, and kept in `descriptions.json` beside the small copies; its
tokens count under model usage. `photos.describe` turns it off; without Ollama
there is none. The place is the nearest town to the photograph's GPS position,
with its country, or the country alone farther than 25 km from any, from
[GeoNames](https://www.geonames.org/)' list of places of a thousand people or
more (CC BY 4.0), downloaded once to `places` in the state folder
(`photos.placesUrl`): the positions never leave this computer. `photos.places`
turns it off.

Most cameras write no position, so a photograph without one takes its
folder's place, for searching, the slideshows to pick by mood, and beside it,
marked "(from its folder)". Where most of a folder's own photographs with a
position agree on a town, or failing that a country, that is its place.
Otherwise the text model reads the folder's names from the top of the photo
library down, as it already does when labelling, and says where they name a
place; names of people, events or years are none. Its answer is kept only as
far as it holds: the country must be a real one, and the town in GeoNames'
list for that country, or the country alone is kept. The folders' places are
kept in `folder-places.json` in the state folder, and the status page shows
the work.

A slideshow can have music: `photos.soundtrack` names a folder whose tracks
(MP3, AAC, FLAC, Ogg, Opus, WAV), and those of its folders, play shuffled
while it runs, fading in and out, pausing with it. Down pauses the music
alone, to talk over the photographs, and plays it again; Channel Up and
Down skip a track forward and back. OK pauses the slideshow and plays it on,
saying, paused, which photograph and track it is at. Only that folder's files are served.

With Ollama set up, the music is chosen to suit the photographs
(`music.smartSoundtrack`, on by default). Ollama's text model labels each
album in the soundtrack folder once, in the background, with up to three
moods (calm, cheerful, romantic, nostalgic, melancholic, epic, energetic,
dark, festive, dreamy, playful, solemn) and how lively it is, from its
artist, album, genre and track names; the labels are kept in
`music-labels.json` in the state folder. When a slideshow starts, the model is
told the folder's name, when and where its photographs were taken and the
lines already written about them, and says which moods suit them. The albums
sharing those moods, with none that clash and near in liveliness, are played;
the first track's caption names the moods. If nothing suits, or the model
takes more than 25 seconds, the whole folder plays shuffled as before. Both
questions are counted in the model usage.

Slideshow music stays soft, in the background. Only tracks no livelier than
`music.slideshowEnergy` play (1, very quiet, to 5, loud and fast; 2 by
default), by the liveliness the model gave the track itself, or else its
album; tracks not labelled yet wait until they are. A slideshow whose
photographs the model would give livelier music gets the calmest of what it
asked for. `music.slideshowSkip` names artists and genres never played behind
a slideshow: an artist by its folder name (`Artist`, or `Artist - Album`), a
genre by any part of the genres its album was labelled with, so `metal` also
skips heavy metal; by default metal, punk, hardcore and industrial. Should
nothing be left soft enough, every track not skipped plays rather than none.
Both are on the settings page, under Music.

The television gets each photograph made for its screen: turned the right way
up, no larger than the screen (4K at most), as a JPEG of a few hundred
kilobytes, made when it is first asked for. The next two are made while one is
on show. The copies are kept on this computer's disk, in `photo-cache` in the
state folder (`photos.cacheDirectory`), within `photos.cacheMegabytes` (2048 by
default): past it, the copies looked at longest ago go. `photos.slideshowSeconds`
(8 by default) sets the slideshow's pace. The photographs themselves are only
read.

#### Music

Photographs can be found by what they show. With `photos.labelAll` (on by
default, with `photos.describe` and Ollama set up), the vision model labels
every photograph in the photo roots in the background, one at a time: a line
about it, up to a dozen English tags, and how many people are in it, kept in
`photo-labels.json` beside the small copies, with where and when it was
taken. Reading the photographs from their share is held to
`photos.labellingMegabits` (20 by default), so the rest of the network stays
usable; the roots are gone through again every six hours for new ones.

The background work that reads the shares (labelling photographs, measuring
the music's tempo, and the frames and running times that identify films)
gives way to whoever is using the server. It waits until nobody has asked
the server for anything for `server.backgroundQuietSeconds` (60 by default),
reads one file at a time, and rests after each long enough to keep to
`server.backgroundPercent` of the time (25 by default). A NAS read by a dozen
things at once can slow to a crawl for all of them, the television included.
It is why a restart, which starts these passes over, no longer makes the
television wait. Once
some are labelled, a photo root's top starts with "Find photographs…": what is
typed there, or dictated with the television keyboard's microphone, in any
language ("more, Dominikána, bez ľudí"), is turned by the text model into
English tags, places, people and dates, and the photographs that match play
as a slideshow, in the order they were taken.

In the **✦ Moods** folder at the top of the photographs (on the television
it wears a sun in sunglasses; in music, a grinning record in headphones),
apart from the folders on disk, are a handful of ready-made slideshows to pick by mood,
without typing: the sea and beaches, snow and mountains, celebrations
and the like, as suits the photographs. The text model is shown the labels,
counted (tags, countries, seasons, with or without people), proposes five to
ten broad topics, and each is turned into a search ahead of time; those
finding fewer than thirty photographs are left out. Picked, one plays every
photograph it finds, shuffled anew each time. They are made once two
hundred photographs are labelled, and again once a quarter more are, and kept
in `mood-topics.json` in the state folder. The status page shows the making.

While labelling, the vision model also finds photographs stored on their side
or upside down without their EXIF saying so (a scanned print, a copy saved
without its header), and they are shown the right way up; the files are not
changed (`photos.turnByModel`, on by default). Asked about one photograph, the
model calls nearly every upright one upright but cannot tell which way a turned
one is turned; so one it calls turned is shown to it again as four copies, each
turned, in a grid, twice with the copies in other places, and it is turned only
where both answers agree. What was found is kept in `turns.json` beside the
small copies; photographs whose EXIF says how they stand are taken at its word.
It needs ffmpeg, which makes the grids.

A root of the kind `music` lists its folders' tracks (MP3, AAC, FLAC, Ogg,
Opus, WAV) after their folders, named without their numbers and without an
artist or album the folders above already name. A folder's picture is its
cover: `cover.jpg` and the like, else any picture in it. OK on a track plays
the folder from it on; a folder's menu plays, or shuffles, everything in it
and its folders. The music plays on while the library is browsed, shown at
the bottom: Play/Pause pauses it, Rewind and Fast-forward go a track back and
on, Stop stops it. A video pauses it; a slideshow started while it plays has
it rather than its own soundtrack.

A music root's top starts with "Make a playlist…": what is typed, or dictated,
in any language ("klidná hudba na deštivý večer", "Weihnachten") goes to the
text model with every album, by its folders' names and what it was labelled
with for slideshows (moods, energy, genres, decade, the language it is sung
in, the occasions it suits), and the albums that clearly suit are played.
Where the player can play HLS, as the television's can, a playlist plays as a
mix, as does "Mix like a DJ" in a music folder's menu: one stream, each track
running into the next. Each track's tempo is found once with ffmpeg and kept
(`music-tempo.json` in the state folder); the order puts tempos that go
together next to each other (the same, twice or half, three to two, four to
three), the next one nudged up to 8% into step over an eight-second fade;
where none is near, the next is one of like mood, faded in over four seconds.
The tracks are made into the stream's segments, with a black picture, when
first asked for and two ahead, kept in `music-mix` for the last three mixes;
the stream can be skipped through and sought in as a film.

The slideshows' music, whose albums are labelled, also offers ready-made
playlists in its own **✦ Moods** folder, picked by mood or moment without
typing; one picked opens the music playing, with its cover and words.
The text model is shown how many albums have each mood, energy, genre,
occasion, decade and language, proposes five to ten broad topics, and the
albums for each are chosen ahead of time, as for a typed request; picking one
shuffles their tracks, or mixes them, at once. They are made once twenty
albums are labelled, and again once a quarter more are (`mood-topics.json`).

Mood in a mix is the track's own where it is known. In the background, the
text model is asked about the slideshows' music forty songs at a time, by
artist, album and title, for each song's moods and energy
(`music-track-labels.json`); while finding a track's tempo, its loudness and
busyness are measured too (`music-sound.json`), a rougher energy used with
the album's until the song has its own label.

"Labels…" in the menu of a photograph, a track, or a folder of either gives
it labels of your own, typed with commas between (`manual-labels.json`; the
media is not touched). A folder's labels are its contents' too. A photograph
search finds photographs by them, a playlist's request weighs them above the
model's labels, and labels that are moods (calm, dreamy, festive…) set the
moods a mix goes by. No words take a thing's labels away.

While music plays, every folder starts with a "Now playing" row: the cover
full size, the time, and the words, the line being sung lit and kept in the
middle where they are timed. A music folder without a picture gets its
album's cover, or for an artist's folder the artist's picture, from Deezer's
catalogue (`music.coverArtUrl`, no key), matched by artist and album from the
tracks' own tags (MP3's ID3, FLAC's Vorbis comments) or else the folders'
names, and kept in `music-covers` in the state folder. The words come from
[LRCLIB](https://lrclib.net) (`music.lyricsUrl`, no key), kept in `lyrics`.
Only artist, album and track names are sent; something not found is asked
about again after thirty days. `music.coverArt` and `music.lyrics` turn them
off.

On the television, Now playing dims after ten seconds without a key: the
screen at about a tenth of its light, and the title, pulsing slowly, drifting
about its lower right quarter, so nothing stays in one place on the panel. Any
key brings the light back and does nothing else, so OK does not pause and Back
does not close. Up steps through how it dims: dark, dark with ripples
spreading from drops of water, dark with a low fire, and not at all; the
television remembers which. The words scroll with Channel up and down.

#### Radio

A music root's top also has **Radio**: internet stations, found in
[radio-browser](https://www.radio-browser.info)'s free directory
(`music.radioDirectoryUrl`, no key) by their name or by what they play
("jazz", "BBC", "Czech"), the most listened to first. Only streams the pages
can play are offered: MP3 or AAC, working when the directory last looked, not
HLS. OK plays one and opens Now playing, where Down keeps it among your
stations, or lets it go, as its menu does (`radio-stations.json` in the state
folder); the arrows do nothing on a station. The stations kept are in
**Favorites**, always first in Radio, in the order they were kept. In the web app, Radio has a
search box, and each station a ★ Keep or Remove.

Nothing has to be kept or looked for: after Favorites, Radio has
ready-made lists. **Popular** is the stations listened to most. Then come
the genres most of the music is in, up to twelve, and the languages it is
sung in, up to six (not English, which nearly every station is in), each
from what the albums were labelled with for slideshows (`music-labels.json`;
labels made earlier count even with the model off) and given only to a genre
or language of three albums or more. Each opens the stations of that genre
or language listened to most; a genre of few stations takes in those of the
broader genre after its own, "irish folk" those of "folk". A list is asked
of the directory once a day, and yesterday's is shown where it does not
answer.

For radio like an artist or an album, "Radio like this" in a music folder's
menu (a button in the web app) opens stations like it; so does typing "like"
and names in Find stations: "like Pink Martini, Koop and Moby". A name that is
the folder of an artist or an album in the library, a year before it or not,
is played as its albums were labelled, the first genres of each counting
most and a genre on one album of several left out. Names not in the library
are asked of the text model (only the names are sent), which says what radio
stations playing such music are tagged with; its answers are kept while the
server runs. Up to four genres are played, their stations taken in turn.

A station plays through the server, which passes its sound on as it comes:
the page never reaches the station itself, and the server relays only
stations kept or found lately. Most stations say what they play inside the
stream; the server takes that out of the sound and the player shows it, in
the bar and full size in "Now playing", which opens on the television as a
station starts; Back goes back to the stations, the station playing on. A
paused station goes on from what it plays now. Unlike tracks, a station is not
made into video for the television, and the black video that otherwise keeps
the screen on is not played over it (the television plays one thing at a
time, and it would silence the station), so on Samsung's televisions the
screen saver may come on while it plays; the sound goes on. `music.radio` turns Radio off.

#### Settings page

The settings worth changing from the sofa can be changed at
`http://<this machine>:8642/tv/settings`, or with **⚙ Settings** at the top
right of the library: **Up** from a folder's first line reaches it, and **OK**
opens it. In the television app, the page goes back to the library when the
app is sent to the background (another input, the Home screen, the
television switched off), so the app never comes back on Settings; changes
not yet saved are let go. The page has these tabs:

- **Library**: the media roots and the hidden folders.
- **Photographs**: the slideshow's pace and music, describing, labelling,
  turning and placing photographs.
- **Music**: covers, lyrics, artists, choosing music to suit a slideshow, and internet radio.
- **Converting**: converting on or off, and which folders are only streamed
  or never converted.
- **Titles and keys**: finding titles and posters, and the API keys.
- **Status**: what the server is doing in the background, refreshed every
  few seconds: how many photographs are labelled and of about how many, the
  music's tempo and labelling passes, each conversion asked for since the
  server started, whether ffmpeg is there, and what the language models were
  asked. A job that is off says what turns it on.

Every other setting (the server's address and port, the state folder, the
models, services and prices, caches, timeouts, ffmpeg's paths, the ingest
tool) is set in the web app's settings (`http://<this machine>:8642/#/settings`
on a tablet or computer), or in `tv.json` itself, as text, read when the
server starts; the television's page keeps whatever it does not show as it
is.

The page works with the television's remote as well as with a phone or a
computer:

- **Up and down** move between fields; **left and right** move along a line.
- **OK** opens a field for typing, ticks a box or presses a button. OK again,
  up or down, or putting the television's on-screen keyboard away with its
  Done key or Back, ends the typing and keeps what was typed; Escape on a
  keyboard puts back what was there.
- **Back** returns to the library, after a warning if there are unsaved
  changes.

Lists take one entry per line, each with its own Remove button.

Saving does the following:

- **Checks** the change as the server checks the file at start, and refuses
  values it would otherwise quietly replace, such as a port above 65535.
- **Backs up** the previous file as `tv.json.bak`.
- **Writes only what differs from the defaults.**
- **Restarts** the server inside the same process. If the new settings do not
  start, for example because the port is taken, the backup goes back and the
  server starts as it was.

API keys are shown only as `********`. Leave the mask to keep a key, type a
new one to replace it, or empty the field to remove it.

Anyone on the network can change settings. The conversion settings decide
which originals get replaced, so keep it to a network you trust. A
page from another website cannot change settings behind your back: a save has
to come from the server's own page.

#### Converting on demand

With `"conversion": {"enabled": true}` in `tv.json`, choosing a video the
television cannot play converts it. Playback starts after a few seconds from a
live HLS stream that grows while ffmpeg encodes. When the encode is done, the
MP4 **takes the original's place and the original is deleted**. Watched marks
and resume points move to the new file.

It is off by default because it changes the library. What it does:

- **Least work:** H.264 or HEVC video is copied untouched and only the
  container changes. Anything else is re-encoded on the graphics chip
  (QuickSync, `h264_qsv`).
- **A film in parts becomes one file.** Its parts are read one after another
  (ffmpeg's concat) into `Film.mp4`, named without the part, or after the
  folder where the name was only the part. Parts made differently (another
  picture codec, another number of audio tracks) are refused. The result must
  run as long as the parts together; once it is in place every part is
  deleted. The first part's resume point and watched mark move to it, and
  subtitle files beside the parts stay as they are.
- **Every audio track is kept.** Text subtitles inside the file become
  `Film.<language>.vtt` beside it, and SubRip files beside the original get
  a WebVTT twin.
- **Checks before the original goes.** The result must:
  - run as long as the original, to within 3 s or 0.1 % (so an episode
    that lost its closing credits is refused, and the original kept)
  - have as many audio tracks
  - pass the television test
  - decode from end to end without an error (`verifyDecode`, on by default)

  The copy on the share is checked again before the original is deleted.
  A file with picture subtitles (DVD or Blu-ray) is streamed but never
  replaced, because an MP4 cannot carry them.
- **Stream-only folders.** Videos under `streamOnlyFolders` — your own
  recordings, say — are converted only to be watched. Nothing is written
  beside them and nothing is replaced. The finished file stays in
  `workDirectory` and is played from there until nobody has asked for it for
  30 minutes; the next viewing converts it again. Resume points stay with
  the original.
- **What stops it before anything is written:**
  - a folder under `excludedFolders` (relative to the media root)
  - less free space than the new file plus `minimumFreeSpaceGb`
  - an MP4 of the same name already beside the original
- **One conversion at a time.** The rest wait their turn, and a conversion
  finishes even when the viewer stops watching.
- **Surviving a stop.** Each swap is written to `tv-conversions.json` in the
  state directory first. A server stopped half-way finishes it (when the new
  file is complete) or undoes it on the next start, so the share always holds
  at least one complete copy.

It needs ffmpeg and ffprobe. At start the server looks for them in this
order:

1. the conversion section's `ffmpegPath`, or the ingest section's
2. the copy it fetched before, in `<stateDirectory>/tools/ffmpeg`
3. the folder the server runs from
4. the `PATH`

If none of those has them, it fetches them in the background (`downloadFfmpeg`,
on by default). The source is a static build for Windows x64, Linux x64 or
Linux ARM64 from `ffmpegDownloadUrl`, by default the
[BtbN FFmpeg builds](https://github.com/BtbN/FFmpeg-Builds), about 200 MB for
Windows. The archive is checked against the SHA-256 published with it, and
only `ffmpeg` and `ffprobe` are kept, once they have been seen to run. Until
then the server works as usual and offers nothing for converting. On Linux
the system's `tar` unpacks the archive. Other platforms have no download:
install ffmpeg there yourself. These builds are GPL-licensed and are kept
beside Aurora, not linked into it. The live stream and the result are
written to `workDirectory` (local disk) before the result is copied to the
share. A browser that cannot play HLS waits with a progress dialog and then
plays the finished file.

#### Installing it

Each [release](https://github.com/jbachorik/aurora/releases) carries the
server built for each system, started with the computer and again if it ever
stops. On first start it makes its own settings, naming no library yet: open
`http://<that machine>:8642/settings` from the television or any computer at
home and add the library's folders there.

**Windows.** Run `Aurora-TV-server-<version>-windows-x64.msi`. It asks which
account the server runs as: the one that can open the library's folders and
network shares, whose profile also keeps its settings
(`%APPDATA%\SimpleMediaCenter`). Windows needs that account's password to
start the server, and the installer does not keep it, so a new version asks
again. With the password left empty the server runs as the local service
account, which cannot open network shares. The installer lets the server
through the firewall from the local network, and removing it in **Settings** →
**Apps** removes the service; the settings and the state folder stay. Unattended:

```powershell
msiexec /i Aurora-TV-server-<version>-windows-x64.msi /qn SERVICEUSER=<user> SERVICEDOMAIN=<computer or domain> SERVICEPASSWORD=<password>
```

An unattended upgrade of a server that runs as a user needs `SERVICEPASSWORD`
again (or `USELOCALSERVICE=1`); without it the upgrade is refused and the
server left as it is. What the server writes to its console is kept in
`%ProgramData%\Aurora TV server\logs`. The same installer can also come
through winget, `winget install jbachorik.AuroraTVServer --interactive`, once
its manifest is accepted there; `--interactive` is what lets it ask for the
account.

**Linux.** Unpack `Aurora-TV-server-<version>-linux-x64.tar.gz` (or
`-linux-arm64`, for a Raspberry Pi or an ARM NAS) and run `sudo ./install.sh`
in it. The server goes to `/opt/aurora-tv-server` and runs under systemd as
the system user `aurora`, which must be able to read the library (add it to
the files' group, or mount the share for it); its settings are in
`/var/lib/aurora/.config/SimpleMediaCenter`. Install ffmpeg with the system's
packages. `journalctl -u aurora-tv-server` shows what it writes; running
`install.sh` from a newer release updates it.

**macOS** (Apple silicon). Unpack `Aurora-TV-server-<version>-macos-arm64.tar.gz`
and run `./install.sh` in it as yourself. The server runs whenever you are
logged in, with your mounted shares and your settings
(`~/Library/Application Support/SimpleMediaCenter`); ffmpeg comes from
`brew install ffmpeg`. Its output is in `~/Library/Logs/aurora-tv-server.log`.

**Docker**, for a NAS or a home server, x64 or ARM, with ffmpeg inside:

```bash
docker run -d --name aurora-tv --restart unless-stopped -p 8642:8642 \
  -v /volume1/video:/media/video:ro -v /volume1/photo:/media/photo:ro \
  -v aurora-tv:/config ghcr.io/jbachorik/aurora-tv-server
```

Mount the library under `/media`, read-only unless the server is to convert
files in place, and add `/media/video` and the rest on the settings page. The
settings and the state folder live in the `/config` volume. The server runs as
user 1000 in the container; give it `--user <uid>:<gid>` when the files need
another.

#### As a single executable

The server can also be built with GraalVM's `native-image` into one file that
needs no JDK, starts in milliseconds and runs in about 30 MB:

```bash
GRAALVM_HOME=/path/to/graalvm-jdk-25 ./gradlew :server:nativeCompile
server/build/native/nativeCompile/aurora-tv-server --config tv.json
```

Only this task needs GraalVM (for JDK 25, Community edition is enough); the
rest of the build keeps its own JDK. On Windows `native-image` also needs the
Visual Studio C++ build tools. The executable runs only on the OS and CPU it
was built on.

Java's imaging is not whole in a native executable, so there photographs are
made small with ffmpeg instead, turned upright by their EXIF orientation as
Java turns them; ffmpeg is found, or fetched, when `conversion.enabled` is on.

A native executable has no `java` launcher, so it applies the `-D` settings
from `JDK_JAVA_OPTIONS` itself — on a machine where Unix-domain sockets cannot
be created in the temporary folder, `-Djdk.net.unixdomain.tmpdir=<short folder>`
there is what lets the server start. `-D` options can also be given on its
command line.

#### Starting with Windows, by hand

The installer above does all of this; this is the same done by hand, for a
server built from these sources. On Windows the native executable runs as a
service, started with Windows before anyone logs in, by
[WinSW](https://github.com/winsw/winsw) 2.x. Lay it out like this:

```
aurora-tv\
    tv.json                      the server's settings
    native\
        aurora-tv-server.exe     and the files built beside it
        aurora-tv-service.exe    WinSW, renamed
        aurora-tv-service.xml    packaging\windows\aurora-tv-service.xml
```

then, in a PowerShell run as administrator:

```powershell
cd aurora-tv\native
.\aurora-tv-service.exe install
New-NetFirewallRule -DisplayName "Aurora TV server" -Direction Inbound -Protocol TCP -LocalPort 8642 -Profile Private,Public -Action Allow
```

In `services.msc`, set **Aurora TV server** to log on as the user whose network
shares and settings it uses, and start it. It restarts by itself if it stops.
Its own log is `logs\tv-server.log` in the state folder; warnings, starts and
stops also go to Windows' Application event log. To put a new build in place:

```powershell
Stop-Service AuroraTV; Copy-Item "server\build\native\nativeCompile\*" "aurora-tv\native\" -Force; Start-Service AuroraTV
```

and open the page on the television again. Without a native build,
`packaging\windows\install-service.ps1` starts the JVM build at startup as a
scheduled task instead.

#### The television app

The television's browser can open the page by its address, but the app
`packaging/tv-app` opens it full screen from the television's own app list and
hands every key of the remote to it. It needs Tizen Studio with the TV
extension, a Samsung certificate profile made in its Certificate Manager, and
the television in developer mode:

```powershell
packaging\tv-app\build.ps1 -Server http://<this machine>:8642 -Television <the television's address> -Install
```

If the server's computer gets a new address, the app finds it by itself:
when neither the address it was built with nor the one it found last
answers, it asks every address of the television's network on the same
port, takes the one where Aurora answers, and remembers it. That takes up
to half a minute, once.

The app only opens the server's page, so a new server reaches the television
without building the app again, and without opening the app again: the page
notices that the server has new pages and loads them at the first moment
nobody would notice — never during a film, a slideshow or music.

### The ingest tool

```bash
./gradlew :ingest:installDist
ingest/build/install/aurora-ingest/bin/aurora-ingest --config tv.json --dry-run
```

Takes finished downloads from the watched folders, works out what each is,
converts it to what the server plays, and files it into the library's existing
folders. This is the only place ffmpeg is used.

- **Identification** uses the scraper's parts: the episode tag and the name,
  the language model when one is configured, a metadata database when a key is.
- **Destination** comes from the folders that exist. An episode of a series
  that already has a folder goes into it, into its season, with no model
  involved. For anything else the model is shown the existing category folders
  and asked to pick; below `confidenceThreshold`, or with no model, the file
  goes to the library's `_inbox`. Folders under `excludedFolders` are never a
  destination.
- **Conversion** does as little as needed: H.264/HEVC video is copied into an
  MP4 and only non-AAC audio re-encoded; other video is encoded with QuickSync
  (`h264_qsv`). A source ffmpeg chokes on is retried tolerantly in software and
  accepted when at least 85 % of its running time survives, flagged *partial*
  in the ledger. The source is copied to the local work directory first, every
  ffmpeg run has a time limit, and the output's duration is checked against the
  source's. `.srt` files beside the video become `.vtt` beside the MP4.
- **Nothing is deleted or overwritten.** The converted file is written as
  `.part` and renamed; the download is then moved to `_ingested` inside its
  watched folder. If it is still in use it stays, and later runs try again.
- A JSON **ledger** in the state directory keeps anything from being ingested
  twice.

| Option | Meaning |
| --- | --- |
| `--dry-run` | print identification, destination and conversion per file; touch nothing |
| `--watch` | keep running, looking again every `pollSeconds` |
| `<path>…` | ingest these files or folders instead of the watched ones |
| `--in-place <dir>` | convert library files where they are; originals go to `_originals/<same path>` |


Not implemented on purpose
--------------------------

In the JavaFX application: no Plex/Jellyfin/DLNA, no SMB client, no
transcoding, no subtitle downloading, no user accounts, and no exact
resume-position tracking — VLC handles its own resume. Series parsing, search
and favourites are possible later additions.
