# OpenMirror — Privacy Policy

**Developer:** Badger Developer  
**Contact:** delbadger.dev@gmail.com  
**Effective Date:** December 2026

## 1. Zero Data Collection
OpenMirror is a 100% local-network, ad-free, open-source screen-mirroring utility. We do **not** collect, store, log, analyze, sell, or transmit any personal data, screen frames, audio, or device identifiers to any external server or third party.

## 2. How Permissions Are Used
- **Screen Capture (`MediaProjection`) & Internal Audio (`RECORD_AUDIO`):** Used solely to capture your display and media audio in real time and stream them directly over your local Wi-Fi network (LAN) to the Roku TV you select. Stream buffers exist only transiently in RAM and are discarded immediately when mirroring stops.
- **Local Network / Wi-Fi State:** Used solely to discover Roku devices on your local Wi-Fi via SSDP and serve the local stream to your TV.
- **Notifications (`POST_NOTIFICATIONS`):** Used solely to display the mandatory Android foreground service notification while mirroring is active, including a one-tap Stop button.

## 3. Protected Content
OpenMirror uses Android's standard `MediaProjection` API and automatically respects Android's `FLAG_SECURE` and DRM protections.

## 4. Independence Disclaimer
OpenMirror is an independent open-source project by Badger Developer and is not affiliated with, endorsed by, or sponsored by Roku, Inc.
