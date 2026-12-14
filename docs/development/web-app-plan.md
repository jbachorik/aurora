# Plan: a web app for tablets, phones and computers

The server's page was made for a television's remote. This plan adds a second
page for everything else: a tablet on the sofa, a phone, a laptop. It is used
by touch and mouse, fits any screen, and edits every setting. The television
keeps its own page.

## Where things live

| Address | What |
| --- | --- |
| `/` | The web app. A television's browser asking for `/` is sent to `/tv/`. |
| `/tv/` | The television's page, as it was at `/`. |
| `/tv/settings` | The television's settings page, as it was at `/settings`. |
| `/api/…`, `/media`, `/art`, `/photo`, `/live/…`, … | The same endpoints for both pages. Nothing moves. |

**The Samsung app already installed** opens `http://<server>:8642/`. Its user
agent says Tizen, so the server sends it to `/tv/` and it keeps working with
no reinstall. The app's own code is changed to open `/tv/` directly; it takes
effect the next time the app is built and installed. The redirect stays, for
installs that are older and for a television's browser opened by hand.

A television is recognised by the same user-agent test the page already uses
(`SMART-TV`, `Tizen`, `Web0S`, `webOS`, `HbbTV`, `BRAVIA`, `NetCast`). An old
address of the television's (`/settings`, `/app.js`, `/style.css`) still
works, so that a page loaded before the change finds its way.

## What the web app is built from

- **No framework and no build step**, as for the television's page. Modern
  JavaScript is fine here (modules, `const`, arrow functions, `fetch`,
  `async`): tablets and computers run current browsers, unlike a television.
- **CSS written by hand**, with custom properties, grid and flexbox, and a few
  breakpoints. Tailwind was considered: it would need its standalone CLI (a
  download) and a build step in Gradle and CI. It can still be brought in
  later without changing the markup's structure much; the decision is the
  owner's.
- **Hash routes** (`#/browse/<path>`, `#/settings/<tab>`, `#/status`), so the
  server serves one page and the back button works.
- The files live in `server/src/main/resources/mediacenter/server/web/app/`;
  the television's move to `web/tv/`.

## Phases

Phases 0 to 2 are done, with a first part of 3 (a photograph viewer and a
music bar); the rest is to come.

### 0. Make room (done)

- Move the television's files to `web/tv/` and serve them at `/tv/`; their own
  links (`/settings`, back to `/`, `keepawake.mp4`) follow.
- Send televisions asking for `/` to `/tv/`; keep the television's old
  addresses working.
- Point the Tizen app at `/tv/`.
- Tests: a television's user agent is redirected; a browser's is not; `/tv/`,
  `/tv/settings` and the old addresses answer.

### 1. Browse and watch (done)

- A grid of posters for folders and videos, the media roots at the top, a
  breadcrumb trail, and a list view for long folders.
- A video's page: poster, title, year, overview, episode name, watched mark
  and resume point; Play and Resume; mark watched or not.
- Playing in the browser's own `<video>`: the resume point is saved as it
  plays (`/api/progress`), the next episode is offered at the end, subtitles
  beside the video are offered.
- A video the television could not play is played if this browser can
  (`canPlayType`); otherwise converting is offered as on the television, and
  its live stream is played where the browser plays HLS.

### 2. Settings and status (done)

- **Every setting**, from what `/api/settings` sends, in sections: the fields
  the television's page shows with its labels and help, and every other one
  with a label made from its name and a field fitting its value (a switch, a
  number, text, a list). The media roots have their own editor. Keys stay
  masked, as on the television.
- Saving is the same `POST /api/settings`: checked, backed up, restarted.
- **Status**: what `/api/status` and `/api/usage` say, refreshed every few
  seconds.

### 3. Photographs and music (begun: a viewer with swiping, and a music bar playing a folder's tracks)

- Photographs: a grid of small copies (`/photo` at a thumbnail size), a viewer
  with swipe and arrow keys, the slideshow with its music, details and places.
- Finding photographs by what they show (`/api/photo-search`).
- Music: an album's tracks, a player bar that keeps playing while you browse,
  lyrics, mixes and playlists (`/api/playlist`, `/api/mix`).

### 4. Playback that follows the device

The server's one test for "ready" (`TvReadiness`) is the Samsung's. A browser
differs: Safari plays HEVC and HLS; Chrome and Firefox, depending on the
machine, less or more. The page would tell the server what it can play
(`canPlayType` for the codecs that matter), and the server would answer
`tvReady` and offer converting for that device. The same work serves the
Android TV app idea (`docs/ideas/android-tv-app.md`).

### 5. A password

Anyone on the network can change settings today, from either page. With every
setting in reach of any phone in the house, a password on the settings (not
on watching) is worth having: one, set in `tv.json`, sent as a cookie after a
small login form. The television's page would ask for it only on its settings
page.

## What is not changing

- The television's page, apart from its address and its own links.
- The endpoints, apart from additions.
- The live server and the installed Samsung app: nothing is deployed until
  the owner says so.
