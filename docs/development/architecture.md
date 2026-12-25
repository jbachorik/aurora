# Architecture

## Modules

`settings.gradle.kts` includes `core`, `app`, `server` and `ingest`. All are
JPMS modules on Java 25. `core` has no UI and no third-party dependencies; the
JavaFX `app` and the two headless heads depend on it and not on each other.

| Package in `core` | Holds |
| --- | --- |
| `mediacenter.media` | Roots and their kinds (`MediaRootType`: movies, tv, photos, music), scanning, artwork, display names, `EpisodeOrder` (the order videos are watched in), `FilmParts` (a film in parts: `cd1`, `part2`), `Mp4Cut` (an MP4 from a moment on), `ExifDetails`, `AudioTags` |
| `mediacenter.history` | `watched.json` and `history.json`, shared with the JavaFX app |
| `mediacenter.config` | `TvSettings` (the headless heads' one configuration file) and the JavaFX app's settings |
| `mediacenter.json` | The JSON parser, writer and value records |
| `mediacenter.scrape` | TMDB/TVDB clients, the Ollama text and vision models, matching, model usage |
| `mediacenter.convert` | ffmpeg conversion plans, shared by ingest and the server |
| `mediacenter.logging` | Log set-up |

## The television server

`ServerMain` reads the settings (`--config`, else `tv.json` in the platform
data folder) and starts `TvServer`, which is one `com.sun.net.httpserver`
server on virtual threads. `TvServer` holds the handlers and wires the parts
together; each part is a class of its own that keeps what it learns in the
state folder and can be closed.

### Videos

- `Library` maps the page's paths (`Movies/Action/Heat (1995)`, forward
  slashes, the root's name first) onto disk and refuses anything outside the
  roots. Folders starting with `_` and the configured hidden names are not
  shown.
- `Listings` reads folders in the background with a time limit and caches
  them, so a stalled share answers "loading" instead of holding a request.
- `MediaFacts` learns, in the background, whether the television can play a
  file as it is (MP4, H.264/HEVC, AAC, index at the front) and how long it runs.
- `TitleScraping`, `EpisodeGuide`, `EpisodeAlignment` and `SeriesAlignment`
  give rows their titles, years, posters and episode names from TMDB.
- `ViewingState` keeps watched marks and resume points in the JavaFX app's own
  files. `Conversions` converts on request (off against the real library);
  a film in parts is converted whole, through ffmpeg's concat, into one file.
- A folder below a movies root is listed in release-year order where every
  film has its year (`TvServer.inReleaseOrder`); a run of episodes is in
  season and episode order (`EpisodeOrder`).

### Photographs

- `Photos` makes the copies for the screen (`PhotoResizer`, kept by
  `PhotoCache`), dates them (`PhotoDates`), and holds what is known about each:
  `PhotoNotes` (place from `Places`, the vision model's line and labels),
  `PhotoTurns` (photographs stored on their side), `ManualLabels`.
- `ShareTurns` decides when background work may read the shares: one piece
  at a time, only after a quiet spell without requests (`asked` marks each
  request but the status poll, the page-version check, model counts and the
  television's log), and resting after each piece to keep to a share of the time. The photo
  labeller, the tempo pass and title identification's reads go through it.
- `PhotoLabeller` labels every photograph in the background within a network
  budget, and finds turns first.
- `PhotoSearch` turns words in any language into a filter of the labels.

### Music

- `Soundtrack` finds the slideshows' music; `SmartSoundtrack` labels its
  albums with the text model and chooses music for a slideshow; `TrackMoods`
  labels tracks; `TrackTempo` and `TempoPass` measure tempo and loudness.
- `MusicPlaylist` makes playlists from words; `MusicMix` mixes tracks as a DJ
  would into HLS; `MusicVideos` makes music into video so the television's
  screen saver stays off.
- `MusicCovers` (Deezer), `MusicLyrics` (LRCLIB) and `ArtistInfo` (Wikipedia,
  with facts the text model picks out of the article) look things up once, in
  the background, and keep them; a miss is asked again after 30 days.
- Radio: `RadioDirectory` searches radio-browser, and gives its popular,
  genre and language lists, each kept a day; `RadioShelves` picks the genres
  and languages to list from the albums' labels; `RadioLikeness` turns names
  of artists or albums into genres, from their labels or the text model; `RadioStations` keeps the
  stations kept, and those found lately, which alone may be played;
  `RadioRelay` passes a station's sound on, over a plain HTTP/1.0 socket
  (the oldest stations answer `ICY 200 OK`, which no HTTP client takes),
  opening .pls and .m3u playlists, and taking the ICY titles out of the
  sound. The `:radio` folder in a music root is listed by `TvServer.listRadio`,
  like `:moods`.

### Endpoints

`TvServer`'s class comment lists them. The page's main ones:

| Endpoint | For |
| --- | --- |
| `GET /api/ls?path=` | A folder's rows, with what is known about each; `<folder>/:moods`, a name no folder on disk can have, lists the ready-made topics a folder offers; in a `tv` root, the series to continue (`continue`, and `continues` at its top) |
| `GET /api/continue`, `POST /api/continue` | Continue watching at the top of the library: `TvServer.seriesToContinue` (the series rows of #55's `SeriesProgress`, a series found by `seriesOf`) for roots of series, `filmsToContinue` for the others; a POST takes a row out (`SetAside`) |
| `GET /api/picks`, `POST /api/picks`, `/api/ls?path=:picks` | Today's pick (`DailyPick`): the library's titles come from the scraped folder in the state folder (`TvServer.ownedTitles`, weighed by `ViewingState`), TMDB's recommendations from `TmdbClient.recommendedMovies`/`recommendedSeries`; made once a day behind the answer, and the top of the library gets a `picks` row while there is one |
| `GET /media?path=` | A file, with Range support. `&from=` seconds sends an MP4 as one that begins there (`Mp4Cut`: a new index, then the original's bytes), and WebVTT with its times counted from there (`VttShift`): a television's player only ever reads from the beginning |
| `GET /api/start?path=&at=&after=` | Where that would really begin, at a keyframe; past `after`, for a jump forward |
| `GET /art`, `GET /photo` | Posters and covers, borrowed from the series or from inside where a folder has none (`TvServer.borrowedArtwork`); a photograph's copy for the screen |
| `POST /api/progress`, `POST /api/watched` | Resume points and watched marks; a folder marked not watched forgets its viewings too |
| `GET /api/photo-details`, `GET /api/music-details` | The details pane beside the list |
| `GET /api/photos`, `/api/photo-search`, `/api/soundtrack` | Slideshows and their music; `photo-search?topic=` plays a ready-made one |
| `GET /api/playlist`, `/api/mix`, `/mix/` | Playlists and mixes; `playlist?topic=` plays a ready-made one |
| `GET/POST /api/radio`, `GET /radio/stream` | Keeping stations, what one plays, and its sound; the stations are listed under `/api/ls` as `<root>/:radio` |
| `GET/POST /api/settings`, `/api/browse` | The settings page and its folder picker |
| `GET /api/status`, `GET/POST /api/usage` | The settings page's Status tab: background jobs, conversions, model use |
| `POST /api/tv-log` | Lines the television's page logs into the server's log |

### The pages

There are two, both under `server/src/main/resources/mediacenter/server/web/`,
both served as they are from the installed server with no build step, and
both using the same endpoints. `Pages` says which address is which file.

- **The television's**, in `tv/`, at `/tv/`: `index.html`, `style.css`,
  `app.js` for the library, slideshows and player, and
  `settings.html`/`settings.js` for its settings page (`/tv/settings`).
  `app.js` keeps to `var` and plain functions for the television's browser.
  A television asking for `/` is redirected to `/tv/`, which keeps the
  installed Samsung app working; its old addresses (`/settings`, `/app.js`)
  still answer.
- **The web app**, in `app/`, at `/`: for tablets, phones and computers.
  `app.js` (library, video page, player, photograph viewer, music bar) and
  `settings.js` (every setting, and the status) are ES modules; hash routes
  (`#/browse/…`, `#/video/…`, `#/settings/…`, `#/status`) keep it one page.
  Its plan is [web-app-plan.md](web-app-plan.md).

The remote's keys arrive as key codes (Back is 10009 on Tizen). The television
reports OK only when it is let go, so nothing depends on holding it. Rows with
details (photographs, tracks, music folders) show them in the pane on the
right: Right moves into them, Up and Down scroll, Right again opens the menu,
Left or Back returns. The footer (`#hints`) says which keys do what.

## The state folder

The settings' `stateDirectory`, by default `%APPDATA%\SimpleMediaCenter`
(shared with the JavaFX app). Among what is kept there:

| Kept | By |
| --- | --- |
| `watched.json`, `history.json` | `ViewingState` (the JavaFX app's own) |
| `tv-media-facts.json` | `MediaFacts` |
| `photo-cache/` (or the configured folder) | small copies of photographs |
| `dates.json`, `descriptions-2.json`, `photo-labels.json`, `turns.json` | `Photos` |
| `manual-labels.json` | `ManualLabels` |
| `continue-set-aside.json` | `SetAside` |
| `daily-pick.json` | `DailyPick`: the day's picks and spares, every title offered, and those turned down with the titles that led to them |
| `radio-stations.json` | `RadioStations`: the radio stations kept |
| `folder-places.json` | `FolderPlaces`: where each folder of photographs was taken, from its photographs' positions or its names |
| `mood-topics.json` | `MoodTopics`: the playlists and slideshows to pick by mood, and what was chosen for each |
| `places/` | the GeoNames list |
| `music-labels.json`, `music-track-labels.json`, `music-tempo.json`, `music-sound.json` | music labels and measurements |
| `music-covers/`, `lyrics/`, `artists/`, `music-mix/`, `music-video/` | lookups and made media |
| `episodes/`, `alignments/` | episode guides |
| `model-usage.json` | what the models were asked, for the settings page |
| `tools/ffmpeg/` | ffmpeg, when it was fetched |
| `logs/tv-server.log` | the server's log |

The server's own lookups and labels are written to a `.partial` beside the
file and moved into place, so a stop never leaves half a file; new state
should be written that way too. Some older stores, the JavaFX app's included,
write in place.
