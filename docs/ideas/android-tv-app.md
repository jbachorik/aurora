# Idea: a native Android TV / Google TV app

Not started. Written down so the thinking is not lost; nothing here is
decided until someone picks it up.

## What it would be

A proper Android app for Android TV and Google TV (one app covers both),
talking to the Aurora server the way the Samsung page does, over its HTTP
and JSON endpoints. Not a WebView around the server's page: native screens
and a native player.

- **Kotlin**, with **Compose for TV** (`androidx.tv`) for the screens, built
  for the D-pad's focus.
- **Media3 ExoPlayer** for video and music.
- Plain HTTP and the server's JSON; nothing else.

The server's "no frameworks" rule does not carry over: an Android app cannot
reasonably avoid AndroidX, Compose and Media3. Keep it to those.

The test device to hand is a Mi TV box.

## Why native rather than a WebView

- **Far less converting.** ExoPlayer plays MKV, HEVC, VP9, AC3/E-AC3 and DTS
  (passed through to the amplifier), embedded and external subtitles, and
  HLS. Most of the library would play as it is on the box. Today the server
  judges "ready for the television" against one profile, the Samsung's
  (`TvReadiness`: faststart MP4, H.264 or HEVC, AAC). The app would tell the
  server what it can play, and the server would answer per device, converting
  only what the device cannot play.
- **The Google TV home screen.** Unfinished episodes and films in "Continue
  watching" (the Watch Next API), from the resume points the server already
  keeps.
- **A proper player:** audio and subtitle track choice, smooth seeking, and
  music that keeps playing in the background.

## Phases

| Phase | Scope | Rough time |
| --- | --- | --- |
| 1. Videos | Server address on first run; browsing roots and folders with posters, titles and episode names; details; playing with resume, watched marks and the next episode; Continue watching | 2–3 weeks |
| 2. Server per device | The app says what it can play; listings and conversion follow; converting and streaming for the rest | 3–5 days |
| 3. Photos | Folders, viewer, slideshow with its music, captions and places, finding photographs by what they show | 1–2 weeks |
| 4. Music | Folders, player with lyrics, mixes and playlists, background playback | 1–2 weeks |
| 5. The rest | Labels, the details pane's extras, artist information | about a week |

Phase 1 alone is already useful. Parity with the Samsung page is roughly
6–9 weeks of work. Settings and the Status tab stay on the server's web page,
opened from the app.

## What it needs first

- **The Android tools:** the Android SDK (Android Studio or the command-line
  tools); Gradle fetches the libraries on the first build. Downloads, so they
  need the owner's yes.
- **The box:** developer options and network debugging on, so builds go on
  with `adb` and their logs can be read.
- **A home in the repository:** an `android/` folder is the suggestion. Its
  use of the server's endpoints means those get written down and kept stable,
  which nothing needs today.
- **Distribution:** `adb` for the house; the Play Store (a developer account
  and Google's TV app review) can come later.

## The cheaper alternative, for comparison

A WebView wrapper around the server's page, like the Samsung app: about two
to three days, plus two to four more if the WebView cannot play the HLS
stream of a conversion under way. It keeps the Samsung's conversion profile
and none of the native player's gains. The page would need Android's Back
handed to it, Android's media key codes, and to recognise itself as on a
television.
