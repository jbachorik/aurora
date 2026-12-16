# Conventions

## Code

- Java 25, JPMS modules, records and sealed interfaces where they fit.
  Ordinary imports; no fully qualified names in code.
- No frameworks and no third-party runtime libraries. HTTP is
  `com.sun.net.httpserver`; JSON is `mediacenter.json` (`Json.parseObject`,
  `Json.write`, the `JsonValue` records).
- Background work runs on virtual threads. A class with threads can be closed,
  and closing waits for them (`Shutdown.now`). Anything slow (a share, ffmpeg,
  a model, a web service) never holds a request: answer with what is known and
  let the page ask again.
- Every setting lives in `TvSettings` with its default and is read from and
  written to `tv.json`. Only a setting someone would change from the sofa gets
  a field on the settings page (`settings.js`); addresses, models, prices,
  timeouts and paths are edited in the file. An online service's address is a
  setting too.
- A job that runs in the background keeps an `Activity` up to date (working n
  of m, resting, waiting for its next pass) and is listed in
  `TvServer.statusJobs`, with what turns it on when it is off, so that the
  Status tab shows it.
- Something looked up online is looked up once, in the background, kept in
  the state folder, and a miss is asked again only after a while (30 days for
  covers, lyrics and artists).
- External calls name the program generically (`User-Agent: Aurora media
  center`), never a person.
- A model is asked only for what cannot be had otherwise, and its answers are
  kept: the details panes show what is known and never ask a model themselves.
  Where a model reads a source (Wikipedia), it is told to use only that.

## Comments and names

Comments and Javadoc say what a thing is for in plain English, in whole
sentences, the way the existing code does ("Folder listings that never make a
request wait on the share."). They explain why, not what the next line does.
Log lines and messages on the page are sentences a person reads ("Found
Metallica on Wikipedia: Metallica", "Not labelled by the model yet").

## Tests

Every change in behaviour comes with tests in the module it changes. Tests
build their own media and settings in `@TempDir`, use fakes for ffmpeg, models
and web services, and fixed clocks. See [building and
testing](building-and-testing.md) for the failures that come from timing and
how to avoid them.

## Commits and pull requests

- Small, logical commits, each building and passing its tests, authored as
  `Jaroslav Bachorik <j.bachorik@btrace.io>`.
- The subject says what changed for the user, as a sentence ("Carry a series
  on into its next season when one ends"); the body says why and how.
- User-facing changes update [README.md](../../README.md) in the same commit.
- Work goes to a branch and a pull request against `master`; the pull
  request's description says what is in it and how it was tried.

## Documentation

[README.md](../../README.md) is for people using the programs: what each does,
its keys, its settings. These guides are for people changing them. Both are
written in the same plain prose, and both are kept true: a guide that
disagrees with the code is a bug.

## Learned the hard way

**ffmpeg and photographs**

- Read a JPEG with `-f image2`. Without it ffmpeg reads the file as an MJPEG
  stream and stops at a picture embedded in it (some phones store a second
  one), leaving the last rows green.
- HEIC photographs need `-filter_complex` (unlabelled), not `-vf`. ffmpeg
  already applies HEIC's own rotation; turning them again by EXIF turns them
  twice.
- A change to how copies are made bumps `Photos.COPIES_VERSION`, so the old
  copies are made again.

**Names and the models**

- How names number episodes and cut films is read in code (`EpisodeOrder`,
  `SeriesEvidenceCollector`, `MovieEvidenceCollector`) and told to the models
  in `NamingConventions`. A reading added to one belongs in the other: a model
  that does not know a bare `S07` in a Russian rip is episode 7 reads it as
  season 7, and contradicts the evidence it is checked against.

**Vision models**

- Asked how far a photograph is turned, the model answered "90" for nearly
  every turned photograph. Shown the four turns side by side in a grid and
  asked which is upright, it was right every time. `PhotoTurns` asks that way,
  twice with the grid laid out differently, and turns a photograph only when
  both answers agree.
- Models wrap JSON in code fences; parse leniently
  (`OllamaTitleService.withoutCodeFence`).
- A thinking model left to reason took longer than the 30 s allowed for a
  title. Every Ollama request asks for the least reasoning (`Reasoning`):
  `"think": false`, `"low"` for gpt-oss, which cannot stop, and no field at
  all for a model that refuses it.

**The television**

- Samsung's browser may drive the page with a pointer; OK arrives only when
  let go, and Back is key code 10009.
- The screen saver stays off only while a video with sound plays, which is
  why music and slideshows play as video.
- After a new server is deployed, the page on the television must be opened
  again.
