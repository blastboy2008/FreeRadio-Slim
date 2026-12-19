# FreeRadio-Slim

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
- Daily background station status refresh.
- Unavailable stations are displayed in grey. They are removed from the local catalogue and favorites after seven days of continuous reported failure; stations that recover are restored automatically.

## Station health checks

The app schedules a one-time check after first launch and then a repeating WorkManager task with a 24-hour interval. The job requires a network connection.

For Radio Browser directory stations, the app reads the directory's `lastcheckok` and `lastchecktime` fields. Radio Browser documents that its service checks streams at least daily and reports the online state. For custom stations, the app checks the direct stream URL using a lightweight HTTP HEAD request, with a small ranged GET fallback.

When a station is first detected as unavailable, the app stores the failure start time. A successful later check clears that timer. If it remains unavailable for seven days, the station is removed from the local catalogue, the custom station list (if applicable), and favorites.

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
- Seamless pre-buffered station switching needs further integration and testing.
- A legal music discovery/download catalogue is not included; the current Music tab plays files already stored on the device.
- In-app updates require a hosted HTTPS manifest and APK signed with the same release key.
- Radio Browser is a community directory and does not guarantee that every station worldwide is listed.

## Repository structure

- `app/` — Android application source.
- `RadioStationHealthWorker.kt` — daily background health refresh and seven-day cleanup.
- `AppStrings.kt` — Russian and English UI strings.
- `.github/workflows/android-apk.yml` — CI build workflow.
- `README.md` — Russian documentation.
- `README_EN.md` — this English documentation.

## API references

- [Radio Browser API](https://docs.radio-browser.info/)
- [Android WorkManager periodic work](https://developer.android.com/reference/androidx/work/PeriodicWorkRequest)
