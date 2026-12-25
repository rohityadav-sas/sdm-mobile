# Changelog

## v1.0.0

- Pure-Kotlin Android download manager (`arm64-v8a`) with platform Views, SQLite, `MediaStore`, and zero UI frameworks.
- Multi-connection HTTP/HTTPS engine with pause/resume, atomic checkpoints, Wi-Fi-only `JobScheduler` background queue, and global speed limiting.
- Native YouTube HLS downloader with out-of-order parallel segment fetching, dedicated background writer, persistent ready segments on pause, and pure-Kotlin/native `MediaMuxer` muxing (no 35 MB `ffmpeg` library).
- Lazy `yt-dlp` + `QuickJS` integration for Instagram, Facebook, TikTok, Dailymotion, X/Twitter, Reddit, Twitch, Vimeo, and more, with in-place **Settings → Update yt-dlp** and per-format `cookies` header forwarding.
- Standalone translucent floating share popup (`ShareActivity`) with pre-download remote thumbnails, duration badges, and accurate size estimates.
- Built-in ad- and popup-blocking browser with automatic media detection, 1-tap HLS downloads, and lightweight native video player.
- Custom notification layout (`DecoratedCustomViewStyle`) displaying title, downloaded/total size, speed, ETA, percentage, unclipped progress bar, and Pause/Resume actions.
