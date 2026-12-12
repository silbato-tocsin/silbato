# Silbato

An Android app for rapid-response networks. Mount a phone on the dash, load your network's spreadsheet of documented enforcement vehicles, and Silbato reads plates offline and alerts when a listed vehicle passes. Every match is a *possible* match that a person verifies before anything is shared.

*Silbato* means whistle, after the whistles neighborhoods use to warn each other.

## What it does

1. **Load any spreadsheet, as many as you like.** Each one becomes a named list you can turn on or off; all active lists are checked together, and a match says which list it came from. Loading a file under an existing list's name saves it as a new version (the last 3 older versions are kept, with plates added and removed shown, and you can go back).
    CSV, TSV, semicolon-separated, or Excel (.xlsx). No required format. Silbato guesses which column holds plates (English or Spanish headers, or no headers at all), shows its guess, and you confirm or change it. Make, model, color, state, and notes columns are picked up when present. Plates are cleaned automatically, so `7abc 123` and `7ABC-123` are the same plate.
2. **Read plates on the phone.** A plate detector and a plate-reading model run fully on-device. No server, no account, and the app has no internet permission.
3. **Match forgivingly.** Exact matches, matches where the camera confused look-alike characters (8/B, 0/O, 5/S, 2/Z, 6/G, 1/I/L), and optionally matches one character off.
4. **Cut false alarms.** An alert needs either one very confident exact read or the same vehicle read in several frames within a few seconds. The same vehicle won't alert again for 10 minutes.
5. **Export.** Confirmed matches can be exported as CSV (time, list, listed plate, match type, rough area, listed vehicle, and a blank "verified" column for your own use). Only matches ever appear; the app can't export non-matching plates because it never has them. After exporting you're offered a one-tap clear.
6. **Alert.** A distinct sound, vibration pattern, and on-screen banner for the driver, and/or a report queued for a verifier, sent through Signal in one tap once parked or by a passenger.

## Privacy rules

**Fixed, not a setting:** plates that don't match the list are never saved, logged, or sent. The scan screen shows a live count of plates seen so you can tell scanning works; it lives in memory, remembers a plate only as a salted hash for about 8 seconds so one plate isn't counted twice, and resets whenever you leave the screen. Brackets: yellow = plate found but not read reliably, green = read and not on the list, red = on the list. A camera frame lives in memory for one analysis pass and is discarded.

**Adjustable per network:**

| Setting | Options | Default |
|---|---|---|
| Location on a match | None / approximate area (~1 km) / exact | Approximate |
| Who gets alerted | Driver / verifier / both | Both |
| Delete pending matches after | 1, 6, 24, 72 hours | 24 hours |
| "One character off" matches | On / off | On |

Also: no cloud backup of app data, a one-tap wipe, and no Google Play Services dependency (built for GrapheneOS and F-Droid).

## Project layout

```
core/   Pure Java matching engine: spreadsheet reading, column detection, plate matching,
        false-alarm filtering, location rounding, report text. No Android code, so it ports
        to iOS, desktop footage processing, or dashcams.
app/    Android app (Kotlin): CameraX scanning, on-device ONNX models, alerts, settings.
docs/   DESIGN.md (decisions and open questions), MODELS.md (getting the plate models).
samples/ Fake watchlists for testing.
```

## Status

| Part | State |
|---|---|
| Core matching engine | Working, all tests passing (`./scripts/test-core.sh`) |
| Android app | Written, **not yet compiled or run on a device** |
| Plate models | Fetched with one script; config checked against the models, and the reader read a test plate correctly in Python. See [docs/MODELS.md](docs/MODELS.md) |

## Build

Requires Android Studio (or the Android SDK plus Gradle 8.x).

```
./scripts/test-core.sh            # core tests, needs only a JDK
# fetch models per docs/MODELS.md, then:
gradle :app:assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

Or skip local setup: push to GitHub and download the APK the Actions workflow builds. See [docs/INSTALL.md](docs/INSTALL.md).

## Legal

Plate-reader use is regulated in some states. In California, see Civil Code 1798.90.5 and following (security, a published usage policy, limits on sharing). Networks should review their use with legal support before deploying. This is not legal advice.

## License

GNU Affero General Public License v3.0 (AGPL-3.0-only). See [LICENSE](LICENSE). Any modified version, including one run as a service, must share its source.
