# Asancart for Android

Open-source SMS listener for [Asancart](https://github.com/asancart) (آسان‌کارت). It reads bank deposit SMS on the shop owner's phone, parses them on the device, and reports each deposit (amount, time, card, and a reference when the bank needs one) to Asancart or any backend that implements the Device API. Account balance and SMS text never leave the phone.

Status: in development. Kotlin and Jetpack Compose, Persian right-to-left UI, Asancart theme, first screens (welcome, home with the default profile, activity, templates, settings), SMS capture and parsing, logging and crash reports, the Device API client (pairing, Cards refresh, unpair), and sending: the per-Profile queue with retries, heartbeats and the test heartbeat, and setup: pairing a Profile, Card Bindings with suggestions and a check on a real SMS, and the setup checklist. The editor for custom Parser Templates comes next.

## Build

App identity (DEC-035): application ID and Kotlin package `io.github.asancart.android` (debug builds add `.debug`), Apache-2.0, minSdk 24 (Android 7.0). The ID is fixed from the first published APK.


Needs JDK 21 (17 or newer works), the Android SDK with platform 37, and access to Google's Maven repository.

```sh
./gradlew :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease
```

The Platform address is a build setting, not code: release builds use `https://api.asancart.org`, debug builds a local backend, by default `http://10.0.2.2:8080` (the dev machine as seen from the Android emulator). Change it with `-Pasancart.platformApiUrl=<url>` or in `~/.gradle/gradle.properties`. Release builds talk HTTPS only, to the Platform and to any other service's address (`network_security_config.xml`); debug builds also allow HTTP, for a local backend.

The debug APK lands in `app/build/outputs/apk/debug/`, the unsigned release APK in `app/build/outputs/apk/release/`. Screen captures from the unit tests land in `app/build/outputs/screenshots/`. CI ([`.github/workflows/android.yml`](.github/workflows/android.yml)) runs the same tasks on every pull request and uploads the signed debug APK and the screenshots as artifacts.

## Parser Template fixtures

The official Parser Templates and their fixtures (bank SMS samples) live in the private Asancart documents repository and are not published here. To run the fixture checks locally, copy them from a documents checkout:

```sh
scripts/sync-parser-templates.sh ../documents     # Node 22.6+ and Python 3
```

That fills the ignored `fixtures/` folder and the stub Device API's template list. `:core:test` then runs every fixture, cross-bank negative and reference pair on the JVM; `:app:connectedDebugAndroidTest` runs the same suite on a device. Without the copy those tests are skipped; the engine's own unit tests and the capture tests always run.

Template patterns follow the regex dialect the admin panel, the server and the app share (REQ-DEV-041). Its cases (every allowed construct, every refused token, patterns that don't compile) are the shared set every engine runs, kept here in line with REQ-DEV-041: [`regex-dialect-cases.json`](core/src/testFixtures/resources/io/github/asancart/android/core/template/fixtures/regex-dialect-cases.json). `:core:test` runs them on the JVM, the instrumented tests on Android's own regex engine, and `node scripts/check-dialect-cases.mjs` checks their expectations against JavaScript `RegExp`, the admin panel's engine.

## Layout

| Path | What |
|---|---|
| [`app/`](app) | The Android app: Compose UI, theme, Android adapters |
| [`core/`](core) | Plain Kotlin, no Android: Profiles, Parser Templates, normalization, Transfer Reports, queue, heartbeat, Device API contract, its HTTP client and a stub. Runs as JVM unit tests |
| [`design/`](design) | Clickable wireframe and full mockups |
| [`docs/design-brief.md`](docs/design-brief.md) | UX decisions, screen list |

Packages:

| Package | Role |
|---|---|
| `core.profile` | Profiles (stored as JSON in app storage), API targets, Card Bindings, the rule for turning a profile on; pairing, Cards refresh and removal with unpair (`ProfileConnections`); what a Card Binding may be and which need repair (`BindingRules`), and what its setup suggests (`BindingSetup`) |
| `core.sms`, `core.template` | Incoming SMS, normalization and Parser Template engine (schema v1) |
| `core.queue`, `core.heartbeat` | Transfer Reports and the rules for sending them (`ReportSender`: batches, results, backoff, `401`), heartbeats (`HeartbeatSender`) |
| `core.time` | Waits measured with the time since boot, so a change of the phone's clock moves none |
| `core.deviceapi` | Typed Device API (`/v1/device`): `HttpDeviceApi` over `HttpURLConnection` (no library), and an in-memory stub for tests and demos |
| `profile` | Device credentials sealed with an Android Keystore key, per Profile |
| `capture` | SMS receiver and inbox re-scan (Android side); the queue, sent reports and send state in SQLite |
| `sending` | Runs the queues and heartbeats; persisted JobScheduler jobs wake the app when one is due and a network is up (they survive reboots and wait out airplane mode), and one is set before a report is queued or sent, so a process that ends leaves none waiting |
| `log` | Rolling file log (5 × 1 MB), the log filter, log export, ACRA crash reports; never SMS text, balances or credentials |
| `ui` | Screens, components and the theme (`ui/theme`, colours copied from the Asancart tokens) |

## Rules

- No Google Play Services or Firebase. The build fails if any dependency pulls one in.
- SMS text, balances, account digits and credentials stay on the phone and out of logs: every log line, field and crash trace the app writes goes through `LogRedactor`.
- Release builds write no crash trace to logcat: ACRA's own log is off, ACRA ends the process instead of handing the crash to Android's handler, and a main-thread crash is caught (`MainThreadCrashGuard`) before Android 8+ logs it. Android itself still logs an uncaught exception of another thread, or one thrown before the app has started. On Android 8.0 and 8.1 (API 26, 27) it also logs an uncaught coroutine exception, the main thread's included: kotlinx-coroutines-android hands it to Android's logging pre-handler (`AndroidExceptionPreHandler`) first, except in a scope with its own `CoroutineExceptionHandler`, such as the app's `appScope`. So no secret ever goes into an exception message (Device credentials are checked before they reach a header). Debug builds keep the full traces in logcat.
- Logs stay on the phone; Settings → Logs shares the newest 1 MB as one text file. Crash reports (ACRA) go only to Profiles whose user turned them on. ACRA loads its own collectors through the app's plugin list (`AcraSetup.PLUGINS`), so a collector left out of it sends empty reports the Platform refuses. A report no target took stays stored (at most 5, for 7 days) and goes out again on a later start.
- No secret in a commit. Run the secret scan before every push; this repository is public, so a pushed secret is known to everybody at once. CI repeats it over the branch's whole history.
  ```sh
  git fetch origin && python3 .github/scripts/secret_scan.py --range origin/main..HEAD     # last line: secret scan passed: ...
  ```
  A finding names the commit, file and line, never the value: `SECRET 1a2b3c4d5e conf/x.txt:4: assigned secret (sha256 …)`.
  - A real secret, not pushed yet: take it out of the commit itself (`git commit --amend`, or make the branch again). A commit on top leaves it in the history. Already pushed: it is known, so first change it wherever it is used, then tell the maintainers privately, not in an issue.
  - A value made up for a test: add the finding's SHA-256 and the reason to `.github/scripts/secret_scan_allowed.txt`.
- UI copy is Persian, in `res/values/strings.xml`; colours, fonts and radii come from the Asancart tokens only.

## Design

View online: **[asancart.github.io/android](https://asancart.github.io/android/)** ([wireframe](https://asancart.github.io/android/wireframe.html), [full design](https://asancart.github.io/android/mockups.html)).

| Path | What |
|---|---|
| [`design/wireframe.html`](design/wireframe.html) | Grayscale clickable wireframe with notes per screen: what it does, which spec it follows, open points |
| [`design/mockups.html`](design/mockups.html) | Full design: every screen in light and dark, plus a clickable phone |
| [`design/prototype/`](design/prototype) | Shared screen code, sample data, tokens. Both pages render from it |
| [`docs/design-brief.md`](docs/design-brief.md) | Decisions, screen list, open points |

Open either HTML file straight from a checkout. `node design/build.mjs` writes self-contained copies to `design/dist/`.

## How it works

1. Install, tap Start. A default profile is created at once.
2. Pick the service: Asancart (preset) or another compatible service.
3. Scan the QR code from the shop dashboard (or type the code).
4. Set up a listener per card (bank SMS sender and parser template), grant permissions.
5. Turn the profile on and send a test signal. The phone shows as online in the dashboard.

## Specs

Product rules live in the Asancart documents: Android app (`REQ-APP-*`), Device API (`/v1/device`: pair, reports, heartbeat, parser templates), device pairing flow F-04, brand tokens.

## Licence

The app is open source under [Apache-2.0](LICENSE). The Asancart name and logo are not covered by this licence; see [asancart/brand](https://github.com/asancart/brand). Bundled fonts are under the SIL Open Font License: see [NOTICE](NOTICE).
