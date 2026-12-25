1. Keep the core app pure Kotlin with platform Views (no UI frameworks, no Compose/Coil/aria2c); `youtubedl-android:library` (`yt-dlp` + `QuickJS`, no `ffmpeg`) is the sole runtime dependency
2. Goals are minimum APK size (`arm64-v8a` only, R8 + resource shrinking, native `MediaMuxer` instead of 35 MB `ffmpeg`) and instant cold startup (`yt-dlp` initializes lazily, never on launch or direct downloads)
3. Every algorithm and process must be efficient, optimized, and very fast to run even on a potato phone
