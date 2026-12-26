[한국어](README.ko.md) | **English** · [Pages](https://rubidus-api.github.io/retespice_apk/) · [Releases](https://github.com/rubidus-api/retespice_apk/releases) · [APK v0.2.4](https://github.com/rubidus-api/retespice_apk/releases/download/v0.2.4/retespice-0.2.4.apk) · [Manual](https://rubidus-api.github.io/retespice_apk/en/manual/) · [PDF(en)](https://github.com/rubidus-api/retespice_apk/releases/download/v0.2.4/retespice-manual-0.2.4-en.pdf) · [PDF(ko)](https://github.com/rubidus-api/retespice_apk/releases/download/v0.2.4/retespice-manual-0.2.4-ko.pdf)

# ReteSpice

A lightweight, pure-Java SPICE client for Android under the MIT license, inspired by RubraSpice (without WireGuard).

## Screenshots

| Live Viewer | Compact Menu | Connections (Dark) | DeX Guard Preview |
| :---: | :---: | :---: | :---: |
| ![Live SPICE viewer](docs/screenshots/viewer-live.png) | ![Compact menu panel](docs/screenshots/viewer-menu.png) | ![Dark mode Connections](docs/screenshots/connections-dark.png) | ![DeX guard margins preview](docs/screenshots/margins-dex-preview.png) |

## Status

ReteSpice `v0.2.4` draws the guest screen with OpenGL ES on Android 5.0 and newer, so a small change sends only its own pixels to the GPU. It does less work for each video frame, keeps the Wi-Fi radio awake while the guest screen is visible, and lets the server choose the image compression, which sends less data when you scroll. Clicks and wheel turns act where the pointer is, and a video frame that does not fit in memory no longer ends the session. You can cancel a connection attempt, and an import asks before it changes saved connections or turns off TLS.

## Features

- **Pure-Java SPICE v2.2 Core (`src/core/`, zero `android.*`)**: Main, Display, Inputs, Cursor, `vdagent`, Audio Playback, Audio Record, and WebDAV channels; unified `MSG_LIST` handling; checked surface validation; `SET_ACK`/`ACK`/`PING`/`PONG` framing.
- **Security-First Transport**: verified TLS 1.3/1.2 by default via pure-Java TLS (`org.reteget.core.tls`, read-only vendor copy), custom CA PEM loading, SHA-256 certificate pinning (unknown/changed certificate prompts), explicit plaintext opt-in with no silent fallback, 1024-bit RSA-OAEP-SHA1 ticket encryption, TLS-only SASL `PLAIN`, no password logging, and optional PIN-protected password saving with a hardware-backed key (Android 8.0+).
- **Image & Video Codecs**: pure-Java `BITMAP` (all 10 formats), `LZ_RGB`, `LZ_PLT`, `GLZ`, `ZLIB_GLZ_RGB`, `LZ4`, and `QUIC`; JPEG/MJPEG via `BitmapFactory`; hardware/software `MediaCodec` H.264/VP9/VP8/HEVC decoding (API 16+ / Android 4.1+) with capability probing, `MULTI_CODEC`, server GStreamer verdict logging, and 3-failure auto-drop back to MJPEG.
- **Mobile-First & Samsung DeX UI**: `document` light/dark palette (follows system theme by default with manual light/dark lock), full-viewport Direct Touch or Touchpad (relative cursor) mode, draggable edge-snapping Floating Box (`[≡]`) that always accepts direct finger touch, compact menu panel (`Ctrl+Alt+M` / `Alt+F10`), RDP-style Floating Pan button (`[✥]`), menu-triggered Zoom Control Mode, Quick Keys bar, soft keyboard (IME) exclusion, S Pen hover/side button, physical mouse (+ API 26+ / Android 8.0+ `requestPointerCapture`), and XT Set 1 hardware keyboard (including Hangul/Hanja keys).
- **Independent DeX & Form-Factor Margins**: per-form-factor (`phone_portrait`, `phone_landscape`, `tablet`, `dex_external`) composable `autoInsets`, `immersive`, and `extraGuard` (`top/bottom/left/right` dp) with live preview shading and post-margin `MONITORS_CONFIG` auto-resize.
- **Guest Agent (`vdagent`)**: debounced `MONITORS_CONFIG` auto-resize, manual `Redraw Guest Screen` (`-8px` bounce), bidirectional clipboard (`bidirectional` / `host_to_guest` / `guest_to_host` / `off`) with manual Paste -> Guest button, SAF file upload, and incoming guest file receive (`off` / `ask` / `auto`, default `ask`) with Bidi/traversal/reserved-name sanitization.
- **Audio & Shared Folder**: `AudioTrack` S16 PCM playback (API 9+ / Android 2.3+) with `MediaCodec` Opus decoding (API 21+ / Android 5.0+) and optional `AudioRecord` microphone capture (API 23+ / Android 6.0+ runtime permission); in-process HTTP/1.1 WebDAV server (`spice-webdavd`, `org.spice-space.webdav.0`) with canonical-root sandboxing and read-only toggle.
- **Config Compatibility**: line-preserving in-place `retespice.ini` editor and RubraSpice `.ini` import/export. WireGuard is intentionally excluded: profiles carrying `wg_conf_sealed` display a warning on connect, ignore the tunnel, and preserve all WireGuard keys untouched in the INI file.
- **Bilingual UI**: English default and Korean (`values-ko`).

## Android Compatibility

| Tier | API Range | Notes |
|---|---|---|
| Best-effort floor | API 9–15 (Android 2.3–4.0) | Core TLS, software codecs + `BitmapFactory`, `AudioTrack` PCM, `RGB_565` tier option |
| Transitional | API 16–20 (Android 4.1–4.4) | Adds `MediaCodec` H.264/VP8, hover/stylus, `IMMERSIVE_STICKY`, SAF open document |
| Primary minimum baseline | API 21–25 (Android 5.0–7.1) | Full baseline (`ARGB_8888`, Opus, `WindowInsets`) |
| Modern & DeX | API 26–36 (Android 8.0–16, `targetSdk 34` / Android 14) | Pointer capture, cutouts, Samsung DeX guard margins & keep-alive hints |

## Build & Test

Requires JDK and Android SDK command-line tools only (no Gradle, no AndroidX, no GMS, no NDK, single dex).

```sh
sh scripts/test.sh                 # Pure-Java unit, codec, loopback & soak tests
sh scripts/build.sh                # Two-pass javac, api-check (minSdk 9 / Android 2.3), single-dex debug APK
sh scripts/build.sh --unsigned     # Deterministic unsigned APK for reproducibility verification
sh scripts/emulator.sh <avd-name> dist/retespice-0.2.4-debug.apk
```

## Guest Setup

- **Auto-resize, clipboard & file transfer**: install and run `spice-vdagent` inside Linux or SPICE Guest Tools on Windows.
- **Shared folder (WebDAV)**: enable WebDAV in Global Settings, reconnect, and run `spice-webdavd` inside the guest (`org.spice-space.webdav.0`). Keep Read-Only enabled unless write access is required.
- Open the in-app **`?` (Guest Help)** dialog from Connections or the Viewer menu for a quick reference.

## License

MIT. See [LICENSE](LICENSE).
