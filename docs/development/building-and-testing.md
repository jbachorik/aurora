# Building and testing

## JDKs

- **Java 25** for everything (`gradle.properties`: `javaLanguageVersion=25`).
  Gradle's toolchain resolver fetches one when the machine has none.
- **Liberica JDK 25 Full** only for packaging the JavaFX app (`jlink`,
  `packageZip`); the README's *Installing a Full JDK locally* says how.
- **GraalVM 25** (Community is enough) only for the server's native
  executable, named by `GRAALVM_HOME`; on Windows `native-image` also needs
  the Visual Studio C++ build tools. The rest of the build ignores it.
- On a Windows machine where Unix-domain sockets cannot be made in the
  temporary folder, `JDK_JAVA_OPTIONS=-Djdk.net.unixdomain.tmpdir=C:\Temp\jdk-uds`
  lets Gradle and the server start (the native server reads it too, see
  `LauncherOptions`).

## Building

```bash
./gradlew -q :server:installDist     # server/build/install/aurora-tv-server
./gradlew -q :ingest:installDist     # ingest/build/install/aurora-ingest
./gradlew run                        # the JavaFX app
export GRAALVM_HOME=/path/to/graalvm-25
./gradlew -q :server:nativeCompile   # server/build/native/nativeCompile/aurora-tv-server(.exe)
```

The page's files are resources: after changing `app.js` or `style.css`, run
`installDist` again, restart the development server (it serves them from the
install) and reload the browser.

A native executable runs only on the system it was built on. Keep server code
native-friendly: no reflection-heavy libraries, resources registered under
`META-INF/native-image`. Java's imaging is not whole there, so photographs are
made with ffmpeg in the native build (`PhotoResizer.NATIVE`); try photo changes
on both.

## Tests

```bash
timeout 500 ./gradlew test --continue
```

JUnit 5, in each module's `src/test`. To count what ran across modules:

```bash
cat */build/test-results/test/*.xml \
  | grep -o 'testsuite name="[^"]*" tests="[0-9]*" skipped="[0-9]*" failures="[0-9]*" errors="[0-9]*"' \
  | awk -F'"' '{t+=$4; f+=$8+$10} END {print t" tests, "f" failed"}'
```

One test class: `./gradlew -q :server:test --tests '*ArtistInfoTest*'`; add
`--rerun-tasks` to run it again when nothing changed, which is how a timing
failure is shaken out (run it three times or more).

Tests use `@TempDir` folders and fakes (`FakeFfmpeg`, encyclopedias and models
as lambdas, fixed clocks); none reads the real library, the network or a real
settings file. JavaScript has no tests; at least check it parses:

```bash
node --check server/src/main/resources/mediacenter/server/web/tv/app.js
node --check server/src/main/resources/mediacenter/server/web/tv/settings.js
node --input-type=module --check < server/src/main/resources/mediacenter/server/web/app/app.js
node --input-type=module --check < server/src/main/resources/mediacenter/server/web/app/settings.js
```

The server serves the pages from its build: after changing one, run
`:server:installDist` again and restart the development server.

## CI

`.github/workflows/ci.yml` runs on every pull request and on `master`:
"repository guards" (no JDK), then `./gradlew --no-daemon clean test jlink` on
Windows and Linux with Liberica 25 Full, and on macOS (arm64) too for `master`
and for a run started by hand (Actions → CI → Run workflow, on the branch). A
failing run uploads the test report. `release.yml` builds and publishes the
app's images, then starts `server.yml`, which builds, tries and attaches the
server's packages (see
[running and deploying](running-and-deploying.md#packages-and-releases)).

Pull requests leave macOS out because GitHub's macOS arm64 runners are often
not to be had: a job that fails after 15 minutes with "The job was not acquired
by Runner" ran nothing and only needs running again.

## Failures that come from timing

Every one of these has failed CI on one system and passed on another:

- **"Failed to delete temp directory" after a test.** Something was still
  writing into the test's folder when it ended: a background thread of the
  server, or of the class under test. Parts with threads stop them with
  `Shutdown.now(executors…)` in `close()`, which waits up to five seconds; a
  test that starts background work waits for it to end before it returns
  (see `SoundtrackKeptTest.settled`, `ArtistInfoTest.settle`).
- **A state seen too early.** Publish a status (done, found) only after
  everything it stands for has happened, files removed included
  (`Conversions` once said done before deleting its working copy).
- **Windows-only behaviour.** `\\server\share` paths have a root only on
  Windows; tests of them carry `@EnabledOnOs(OS.WINDOWS)`.
- **Waiting by sleeping.** Wait for a condition in a loop with a limit, not a
  fixed `Thread.sleep`.
