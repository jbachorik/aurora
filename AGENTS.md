# Working on Aurora

Notes for anyone, person or coding agent, changing this repository. What the
programs do for their users is in [README.md](README.md); this file and the
guides it links are about building, testing, running and changing them.

## What is here

| Module | What it is |
| --- | --- |
| `core` | Everything the heads share, with no UI: media model and scanning (`mediacenter.media`), watched and resume state (`history`), settings (`config`), the JSON library (`json`), titles and metadata (`scrape`), ffmpeg conversion (`convert`), logging. |
| `app` | The JavaFX 10-foot media center that hands files to VLC. Its behaviour does not change because of the other heads. |
| `server` | The television server: an HTTP server, the page a Samsung (Tizen) television's browser uses (`/tv/`), and a web app for tablets, phones and computers (`/`), for videos, photographs and music. |
| `ingest` | Files new downloads into the library, converting them; dry-run unless told otherwise. |
| `packaging/tv-app` | The Tizen app that opens the server's page full screen. |
| `packaging/windows` | Running the server with Windows: the installer (`installer/`, WiX), the WinSW service definition for doing it by hand, and the older scheduled-task script. |
| `packaging/linux`, `packaging/macos`, `packaging/docker`, `packaging/winget` | The server as a systemd service, a launchd agent, a container image and a winget package; built and tried by `.github/workflows/server.yml`. |

## The commands

```bash
./gradlew test                      # every module's tests
./gradlew -q :server:installDist    # the server, to run on the JVM
./gradlew run                       # the JavaFX media center
GRAALVM_HOME=<graalvm-25> ./gradlew :server:nativeCompile   # the server as one executable
```

Details, and how to count what the tests did: [building and testing](docs/development/building-and-testing.md).

## Rules that are not negotiable

- **Media is read-only.** Never write, move, rename or delete anything in the
  library's shares (`\\nas\video`, `\\nas\photo`, `\\nas\music`) or the
  download folders while developing. Ingest runs dry unless its owner says
  otherwise, and the server's converting stays off against the real library.
- **Never print a settings file**: not `tv.json`, not a development copy, not
  "filtered" or summarised. They hold API keys, and printing one once meant
  rotating every key. Read the one non-secret field you need, in code, and
  print only it, or only whether it is set.
- **Nothing hardcoded.** Paths, addresses, ports and services come from the
  settings, with defaults in `TvSettings`; the ones worth changing from the
  sofa also get a field on the settings page.
  Tests never depend on real paths or the network.
- **No frameworks.** `com.sun.net.httpserver`, virtual threads, the project's
  own JSON library; no third-party runtime dependencies. This also keeps the
  native executable possible.
- **Downloads need their owner's yes.** That includes the server fetching
  ffmpeg or the GeoNames list into a fresh state folder; see
  [running and deploying](docs/development/running-and-deploying.md) for how
  to start a development server without either.
- **The live server is someone's television.** It runs as a Windows service on
  port 8642. Do not stop, restart or redeploy it without asking; development
  servers use port 8650. Stop only processes you started, found by their
  command line.
- **Administrator steps are for the owner**: installing services, opening the
  firewall, copying into the service's folder. Give the exact command instead.

## The guides

- [Architecture](docs/development/architecture.md): the modules, the server's
  parts and endpoints, the page, and what is kept in the state folder.
- [Building and testing](docs/development/building-and-testing.md): JDKs, the
  native build, CI, and the test failures that come from timing.
- [Running and deploying](docs/development/running-and-deploying.md):
  development servers, the Windows service, the television app.
- [Conventions](docs/development/conventions.md): how code, comments, commits
  and documentation are written here, and what was learned the hard way about
  ffmpeg, photographs and vision models.

When a change alters what a user sees or sets, update [README.md](README.md)
in the same commit; when it alters how the project is built, run or changed,
update these guides.
