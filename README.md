[한국어](README.ko.md) | **English** · [Pages](https://rubidus-api.github.io/retespice_apk/) · [Releases](https://github.com/rubidus-api/retespice_apk/releases) · [APK v0.1.5](https://github.com/rubidus-api/retespice_apk/releases/download/v0.1.5/retespice-0.1.5.apk) · [Manual](https://rubidus-api.github.io/retespice_apk/en/manual/) · [PDF(en)](https://github.com/rubidus-api/retespice_apk/releases/download/v0.1.5/retespice-manual-0.1.5-en.pdf) · [PDF(ko)](https://github.com/rubidus-api/retespice_apk/releases/download/v0.1.5/retespice-manual-0.1.5-ko.pdf)

# ReteSpice

A lightweight, pure-Java SPICE client for Android under the MIT license, inspired by RubraSpice (without WireGuard).

## Screenshots

| Live Viewer | Full-Screen Menu | Connections (Dark) | DeX Guard Preview |
| :---: | :---: | :---: | :---: |
| ![Live SPICE viewer](docs/screenshots/viewer-live.png) | ![Full-screen menu overlay](docs/screenshots/viewer-menu.png) | ![Dark mode Connections](docs/screenshots/connections-dark.png) | ![DeX guard margins preview](docs/screenshots/margins-dex-preview.png) |

## Status

`v0.1.5` released — 2-cell Floating Box (`[≡ | ⌨]`) with non-shrinking soft keyboard + centered Pan (`[✥]`) + floating/transparent keyboard support, opt-in MonPeek-style local crosshair cursor (`+`), triple-buffered zero-copy GPU `StreamOverlay` video presentation + 3-tier `MediaCodecModern` fallback & capability logs, initial black-screen fix, and long-session mouse/cursor stability (`CursorState` 2048 slots, `pixmapCachePixels`, `MOUSE_MOTION_ACK` coalescing, `MSG_MAIN_MOUSE_MODE` 4B/8B dedup, TCP `SO_KEEPALIVE`; 607 passing core tests). Builds on `v0.1.4` video/display optimization, `v0.1.3` custom/fixed guest resolution, `v0.1.2` live QEMU/Windows 11 GLZ fixes, pure-Java SPICE v2.2 core, verified TLS 1.3/1.2, neutral `document` palette, chili pepper (`#9B1B30`) + Android 13 monochrome icons, independent Samsung DeX guard margins, `vdagent`, Audio, WebDAV, and API 10 (Android 2.3.3), API 19 (Android 4.4), API 29 (Android 10), and API 33 (Android 13) emulator verification.

## Features

- **Pure-Java SPICE v2.2 Core (`src/core/`, zero `android.*`)**: Main, Display, Inputs, Cursor, `vdagent`, Audio Playback, Audio Record, and WebDAV channels; unified `MSG_LIST` handling; checked surface validation; `SET_ACK`/`ACK`/`PING`/`PONG` framing.
- **Security-First Transport**: verified TLS 1.3/1.2 by default via pure-Java TLS (`org.reteget.core.tls`, read-only vendor copy), custom CA PEM loading, SHA-256 certificate pinning (unknown/changed certificate prompts), explicit plaintext opt-in with no silent fallback, 1024-bit RSA-OAEP-SHA1 ticket encryption, TLS-only SASL `PLAIN`, and zero password storage or logging.
- **Image & Video Codecs**: pure-Java `BITMAP` (all 10 formats), `LZ_RGB`, `LZ_PLT`, `GLZ`, `ZLIB_GLZ_RGB`, `LZ4`, and `QUIC`; JPEG/MJPEG via `BitmapFactory`; hardware/software `MediaCodec` H.264/VP9/VP8/HEVC decoding (API 16+ / Android 4.1+) with capability probing, `MULTI_CODEC`, server GStreamer verdict logging, and 3-failure auto-drop back to MJPEG.
- **Mobile-First & Samsung DeX UI**: `document` light/dark palette (follows system theme by default with manual light/dark lock), full-viewport Direct Touch or Touchpad (relative cursor) mode, draggable edge-snapping Floating Box (`[≡]`) that always accepts direct finger touch, full-screen menu overlay (`Ctrl+Alt+M` / `Alt+F10`), RDP-style Floating Pan button (`[✥]`), menu-triggered Zoom Control Mode, Quick Keys bar, soft keyboard (IME) exclusion, S Pen hover/side button, physical mouse (+ API 26+ / Android 8.0+ `requestPointerCapture`), and XT Set 1 hardware keyboard (including Hangul/Hanja keys).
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
| Modern & DeX | API 26–36 (Android 8.0–16, `targetSdk 28` / Android 9) | Pointer capture, cutouts, Samsung DeX guard margins & keep-alive hints |

## Build & Test

Requires JDK and Android SDK command-line tools only (no Gradle, no AndroidX, no GMS, no NDK, single dex).

```sh
sh scripts/test.sh                 # Pure-Java unit, codec, loopback & soak tests
sh scripts/build.sh                # Two-pass javac, api-check (minSdk 9 / Android 2.3), single-dex debug APK
sh scripts/build.sh --unsigned     # Deterministic unsigned APK for reproducibility verification
sh scripts/emulator.sh <avd-name> dist/retespice-0.1.5-debug.apk
```

## Guest Setup

- **Auto-resize, clipboard & file transfer**: install and run `spice-vdagent` inside Linux or SPICE Guest Tools on Windows.
- **Shared folder (WebDAV)**: enable WebDAV in Global Settings, reconnect, and run `spice-webdavd` inside the guest (`org.spice-space.webdav.0`). Keep Read-Only enabled unless write access is required.
- Open the in-app **`?` (Guest Help)** dialog from Connections or the Viewer menu for a quick reference.

## License

MIT. See [LICENSE](LICENSE).
