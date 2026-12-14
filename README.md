# OpenMirror

**Ad-free, open-source, 100% local Wi-Fi screen mirroring from Android & Chrome to Roku TV.**

Built by **Azuline Dev** so families can mirror their phones or computers onto Roku TVs they already own—without banner ads, paywalls, or weekly subscriptions.

## Features
- **⚡ Fast Screen Mode (`~200ms`):** Bypasses Roku's HLS video buffer using a double-buffered `Poster` frame loop over local Wi-Fi for near-instant scrolling, browsing, and UI mirroring (with optional live WAV PCM TV audio).
- **🎬 Video + Audio Mode (HLS):** Hardware `MediaCodec` H.264 + AAC 48kHz packed by a zero-bloat, pure-Kotlin MPEG-TS muxer (`TsMuxer.kt`) for smooth 30fps playback with synced TV audio.
- **Live Hot-Switching:** Switch modes or rotate between portrait and landscape mid-stream without dropping `MediaProjection` or re-prompting for permission.
- **Zero-Telemetry Privacy:** 100% local LAN (`phone/PC → Roku TV`). Nothing is ever sent to external servers.
- **Chrome / PC Companion:** Manifest V3 Chrome extension + zero-dependency Python/FFmpeg local bridge (`chrome-sender/`).

## Repository Layout
- `android-sender/` — Kotlin Android app (`com.openmirror.roku`, `minSdk 29`, `targetSdk 36`)
- `roku-receiver/` — BrightScript / SceneGraph Roku receiver channel (`rsg_version=1.3`)
- `chrome-sender/` — Manifest V3 Chrome extension + local Python WebSocket/HLS bridge
- `docs/` — Landing page & [Privacy Policy](https://azuline-dev.github.io/openmirror/privacy.html)

## Disclaimer
OpenMirror is an independent open-source project by **Azuline Dev** and is not affiliated with, endorsed by, or sponsored by Roku, Inc.

## License
[GNU GPLv3](LICENSE) — free software forever; derivatives must stay open source.
