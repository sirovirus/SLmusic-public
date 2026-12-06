# SLmusic

SLmusic is a music player for Android phones, Android TV and Windows that streams audio straight from
your own NAS or file server. You can browse folders — and even ZIP archives — and start playback without
downloading or unpacking anything first.

## Features

- **Network sources**: SMB (SMB2/3, including servers that require SMB3 encryption), FTP/FTPS and WebDAV,
  plus local phone storage. Each server can have an internal and an external address; the app tries both.
- **Streaming with range reads**: seeking works on remote files; ZIP archives are browsed and played in place.
- **Playback**: ExoPlayer (Media3) as the main engine with gapless playback, libVLC as a fallback for rare
  codecs, queue / shuffle / repeat, background playback with media session controls, resume on restart.
- **Lyrics**: embedded tags, `.lrc` files next to the track, and online lookup (LRCLIB and other providers)
  with synchronized highlighting and manual search.
- **Sound**: 10-band equalizer with presets, a "vocal focus" processor, and a night-mode compressor.
- **Album art** from tags, folder images or the Cover Art Archive.
- **Offline downloads** of tracks and folders.
- **Android TV**: full D-pad / remote navigation (Leanback).
- **Security**: credentials stored with Android Keystore-backed encryption; self-signed TLS certificates
  can be pinned per server.
- **"Copy diagnostics"**: a built-in log viewer that exports recent request/decision/error logs with
  paths, queries and secrets masked, so bugs can be reported easily.

## Project layout (Kotlin)

The app code is written in **Kotlin** (Android and desktop). There is no Rust component in this repository;
the only non-Kotlin files are a small Java test stub and the Bash packaging script.

| Path | What it is |
| :--- | :--- |
| `app/` | Android app (min SDK 24, target SDK 35). `data/` network clients, ZIP reader, cache, DB (Room); `domain/` player engines, lyrics, EQ; `service/` playback & download services; `ui/` activities. |
| `desktop/` | Windows / desktop app (Swing + vlcj, JVM 21). Reuses the shared Kotlin sources from `app/` for networking, ZIP, lyrics and EQ. |
| `desktop/packaging/` | Script that builds the Windows x64 ZIP (bundled JRE + VLC). |
| `0_plan.md` | Original design plan (Korean). |
| `CHANGELOG.md` | Release notes (Korean). |

## Build

Requirements: JDK 17 for the Android build, JDK 21 for the desktop build, and the Android SDK.

```bash
# Android: point local.properties at your SDK first
echo "sdk.dir=/path/to/Android/sdk" > local.properties
./gradlew :app:assembleDebug          # APKs: app/build/outputs/apk/debug/ (copies in build/apk/)
./gradlew :app:testDebugUnitTest      # unit tests

# Desktop (Windows / Linux, JVM 21)
cd desktop
../gradlew -p . run                   # run the desktop app
../gradlew -p . test                  # desktop tests
bash packaging/make_windows_zip.sh    # Windows x64 ZIP -> <repo root>/build/release/
```

If your JDK is not the default one, add `-Dorg.gradle.java.home=/path/to/jdk`.
On ARM64 Linux hosts you may also need `-Pandroid.aapt2FromMavenOverride=/path/to/aapt2`.

Live tests that talk to real servers are skipped unless you opt in with environment variables
(for example `SLMUSIC_WEBDAV_LIVE=1` plus `SLMUSIC_WEBDAV_HOST`, `SLMUSIC_WEBDAV_AUTH_FILE` and
`SLMUSIC_WEBDAV_EVIDENCE`).
