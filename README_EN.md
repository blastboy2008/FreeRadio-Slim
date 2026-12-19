# FreeRadio-Slim

<p align="center"><img src="docs/logo.svg" alt="FreeRadio-Slim logo" width="180"></p>

**Language:** [Русский](README.md) | **English**

FreeRadio-Slim is a dark-themed Android internet radio app built with Kotlin, Jetpack Compose and AndroidX Media3.

- **Package:** `com.freeradio.slim`
- **Minimum Android:** 8.0 (API 26)
- **Station directory:** [Radio Browser](https://www.radio-browser.info/)

## Features

- Browse internet radio stations, search by name and filter by genre.
- Filter stations by country. The country list is loaded from Radio Browser country codes.
- Background playback through Media3 MediaSession with system media controls.
- Favorites and user-added radio stations.
- Import M3U/M3U8/PLS playlists.
- Browse and play audio files stored on the device.
- Russian and English application UI. The selected language is saved on the device.
- The full catalogue is downloaded once in the background and stored locally in SQLite.
- After the initial import, sync uses the Radio Browser `lastchangeuuid` cursor and downloads only changed records, not the full catalogue again.
- The initial local catalogue combines the working Radio Browser list, the IPRD full-playlist snapshot, and separate IPRD country playlists for 25 popular countries, including Russia, the United States and Kazakhstan; duplicate streams are merged by URL.
- The playback queue is exposed through Android MediaSession, enabling previous/next station and Play/Pause controls on the lock screen.
- When a station provides ICY or ID3 metadata, the current song title and artist are shown in the app and Android media controls.
- Daily background station status refresh.
- Unavailable stations are displayed in grey. They are removed from the local catalogue and favorites after seven days of continuous reported failure; stations that recover are restored automatically.

## Station health checks

After first launch, the app schedules an initial background catalogue import. Radio Browser pages and the IPRD full playlist are stored in the local SQLite database. The page offset is saved after each import batch, so the import can resume after a temporary network interruption.

After the first import, the app stores the latest `changeuuid` and checks once per day for updates using the Radio Browser `/stations/changed` cursor API. Only new and changed records are fetched in batches; previous catalogue pages are not downloaded again. 72FM supplies country and genre playlist metadata, while Radio Browser is the source for daily incremental catalogue updates.

For Radio Browser directory stations, the app reads the daily `/stations/broken` list. Radio Browser documents that its service checks streams at least once per day. The local status of all Radio Browser stations is updated from that list in one request. Additional IPRD and user-provided streams are probed in batches using HTTP HEAD, with a small ranged GET fallback when HEAD is unsupported.

When a station is first detected as unavailable, the app stores the failure start time. A successful later check clears that timer. If it remains unavailable for seven days after the first observed failure, it is removed from the local catalogue, custom station list (if applicable), and favorites. IPRD-only and user-added streams are checked in batches, so their removal may occur later than seven calendar days.

**Scheduling note:** Android WorkManager periodic tasks are not exact alarms. Android may delay a check because of battery optimizations, Doze mode, or the network constraint. The app therefore removes a station only after it has actually observed an uninterrupted seven-day failure period, not simply because the device was offline for a week.

## Build the debug APK

### GitHub Actions

1. Open the [Actions tab](https://github.com/blastboy2008/FreeRadio-Slim/actions).
2. Select **Build Android APK**.
3. Click **Run workflow** or wait for the automatic run after a change to app source.
4. Open a completed run and download the **FreeRadio-Slim-debug-apk** artifact.

The workflow uses JDK 17, Gradle 8.9 and Android SDK 35, then runs:

```bash
gradle --no-daemon :app:assembleDebug
```

### Android Studio

Open the repository in Android Studio with JDK 17 and Android SDK 35 installed. Build the `app` configuration, or run the Gradle command above.

The debug APK is generated at:

```text
app/build/outputs/apk/debug/app-debug.apk
```

## Release signing

The workflow creates a **debug APK for testing**. Public distribution requires a release APK signed with your own keystore. Every update installed over an existing version must use the same signing key. Never commit the keystore or its passwords to Git.

## Current MVP limitations

- Full audio equalizer and Bass Boost integration with Android AudioEffect is not yet implemented.
- The 5/20/60-second buffer profiles still need full device and network testing.
- Lock-screen station switching uses the current playback queue; Android media controls expose previous/next station buttons alongside Play/Pause.
- Song titles appear only when a station actually sends ICY metadata.
- A legal music discovery/download catalogue is not included; the current Music tab plays files already stored on the device.
- In-app updates require a hosted HTTPS manifest and APK signed with the same release key.
- Radio Browser is a community directory and does not guarantee that every station worldwide is listed.

## Repository structure

- `app/` — Android application source.
- `RadioStationHealthWorker.kt` — daily background health refresh and seven-day cleanup.
- `RadioCatalogSyncWorker.kt` — initial catalogue import and incremental-only updates.
- `RadioCatalogDatabase.kt` — local SQLite catalogue database.
- `docs/logo.svg` — project logo.
- `AppStrings.kt` — Russian and English UI strings.
- `.github/workflows/android-apk.yml` — CI build workflow.
- `README.md` — Russian documentation.
- `README_EN.md` — this English documentation.

## Data sources and references

- [Radio Browser API and station directory](https://docs.radio-browser.info/) — primary directory and daily stream health status.
- [IPRD radio directory](https://github.com/iprd-org/iprd) — initial M3U snapshot and country playlists.
- [72FM radio playlists](https://github.com/AlonDrilich/radio-playlists) — genre and country playlist index.
- [Android WorkManager](https://developer.android.com/reference/androidx/work/PeriodicWorkRequest) — background work scheduling.
