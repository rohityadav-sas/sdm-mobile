# Smart Download Manager for Android

[![Release](https://img.shields.io/github/v/release/rohityadav-sas/sdm-mobile?label=release)](https://github.com/rohityadav-sas/sdm-mobile/releases/latest)
[![License: GPL-3.0](https://img.shields.io/badge/license-GPL--3.0-blue.svg)](LICENSE)

A blazing-fast, lightweight Android download manager (`arm64-v8a`, **~19 MB**) built with a pure-Kotlin core (platform Views, `HttpURLConnection`, SQLite, `MediaStore`, `WebView`, `MediaExtractor`, `MediaMuxer`) and lazily initialized `youtubedl-android:library:0.18.1` (`yt-dlp` + `QuickJS`, **no FFmpeg**, no Compose/Coil/aria2c). Targets Android 16 (API 36) and supports Android 7.0+ (API 24).

Companion Android app to [SDM Desktop](https://github.com/rohityadav-sas/sdm).

## Download

Get the latest signed `arm64-v8a` APK and `SHA256SUMS` from [Releases](https://github.com/rohityadav-sas/sdm-mobile/releases/latest).

## Features

- **Instant cold startup & low memory:** Pure platform Views and zero heavy frameworks; `yt-dlp`/Python initializes lazily only when needed.
- **Fast multi-connection engine:** Parallel byte-range downloads, global bandwidth limiting, Wi-Fi-only `JobScheduler` background queue, and crash-safe resume checkpoints.
- **Stream & video support:**
  - **Direct files & HLS/DASH:** Native multi-connection Kotlin engine with dedicated background writer and head-of-line hedging.
  - **YouTube:** Fast native Kotlin HLS + `MediaMuxer` with `sgovp`/`sgoap` revision resume and persistent out-of-order ready segments across pauses, plus automatic `yt-dlp` fallback.
  - **Other sites (Instagram, Facebook, TikTok, Dailymotion, X/Twitter, Reddit, Vimeo, Twitch, etc.):** Handled via `yt-dlp` + `QuickJS` + native `MediaMuxer`, with in-place **Settings → Update yt-dlp** updates (no APK rebuild required).
- **Lightweight share popup:** Sharing a link opens a translucent floating popup with remote thumbnail, duration badge, quality picker, and accurate size estimate without launching the full app.
- **Built-in browser & player:** Ad- and popup-blocking browser with automatic media detection, 1-tap HLS downloads, and a lightweight native video player.
- **Rich download notifications:** Shows title, downloaded/total size, live speed, ETA, percentage, progress bar, and Pause/Resume controls on both active and paused downloads.

## Build

```sh
./scripts/apk.sh --release
```

Output: `app/build/outputs/apk/release/app-release.apk`

For local release signing, run `./scripts/setup-keys.sh` (generates `signing/key.p12` and `keystore.properties`, both ignored by Git).

## Versioning & Releases

`sdm.version` in [`gradle.properties`](gradle.properties) is the **single source of truth**:

- `versionName` is read directly from `sdm.version` (`X.Y.Z`).
- `versionCode` is derived automatically as `X * 10000 + Y * 100 + Z`.
- Pushing a bumped `sdm.version` to `main` triggers [`.github/workflows/ci.yml`](.github/workflows/ci.yml), which builds and signs the `arm64-v8a` release APK, generates `SHA256SUMS`, creates the `vX.Y.Z` tag, and publishes a GitHub Release using the matching section of [`CHANGELOG.md`](CHANGELOG.md).

Required repository secrets for signed CI releases: `SDM_KEYSTORE_BASE64`, `SDM_STORE_PASSWORD`, `SDM_KEY_ALIAS`, `SDM_KEY_PASSWORD`.

## UI checks

On Android 10 or newer, run the screen checks with an empty **SDM Debug** history (uses in-memory sample transfers and leaves the release app untouched):

```sh
./scripts/apk.sh --debug --install
adb shell am instrument -w com.sdm.app.debug/com.sdm.app.ScreenChecks
```

## License

Licensed under the [GNU General Public License v3.0](LICENSE).
