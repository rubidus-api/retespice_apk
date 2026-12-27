# Changelog

All notable changes to this project will be documented in this file.

This project follows Keep a Changelog.

## [0.2.6] - 2026-12-27

### Fixed

- With `renderer=canvas` on Android 8.0 and newer, the picture fills the screen again after every turn of the display. Before, sometimes only a part of the old size was drawn until the next change.
- On Android 10 and older, turning the display no longer makes the app take the keyboard for open, which moved the floating controls.

## [0.2.5] - 2026-12-27

### Fixed

- Importing a file with `renderer=canvas` or `renderer=auto` under `[settings]` now applies that choice. Before, an import took over connections only, so there was no way to leave OpenGL on a normal device. Other settings of the file are still not applied.

## [0.2.4] - 2026-12-26

### Changed

- On Android 5.0 and newer the guest screen, the video and the pointer are drawn with OpenGL ES. A small change sends only its own pixels to the GPU instead of the whole screen. Session Info shows `Render: GL`.
- If OpenGL does not work on a device, the app goes on with the former way by itself. `renderer=canvas` in the settings file chooses it for good.
- A change beside a playing video no longer waits until the current video frame is decoded.

### Fixed

- The Integer scale and 1:1 with a whole zoom are sharp again on Android 10 and newer.

## [0.2.3] - 2026-12-26

### Fixed

- A click or a turn of the wheel right after moving the pointer acts at the new place, not at the old one.
- Lifting one finger after a two-finger scroll no longer presses the left button or moves the pointer. In zoom mode the picture no longer jumps.
- Closing the margin dialog with Cancel or Back ends its red preview and restores the margins. Before, Auto stopped following the screen.
- Ctrl, Alt and Win of the quick keys no longer look pressed after the app has released them, and a held hardware Ctrl is not released early while text is being typed.
- Settings are saved also when the settings section of the file has no entries yet. A file that starts with a byte order mark keeps its first connection.
- Switching TLS on for a connection also changes the older `use_tls` entry, which could switch it off again.
- An upload whose file cannot be read gives its place back and tells the guest.
- A received file whose name starts with `.recv-` is kept. A file name with control characters no longer hides the whole shared folder.
- When there is not enough memory for a video frame, that frame is left out instead of ending the session. When there is none for the guest screen, the app says so.
- With several guest monitors the pointer is drawn in the right place on the second one, and there is a way back when that monitor goes away.
- Turning a tablet keeps what was typed in the connection editor.
- The clipboard and Auto resolution work also when the guest agent starts while the app is still connecting.

### Security

- A server can no longer keep the app busy with one drawing command that covers the screen thousands of times, or fill its memory with oversized agent messages.
- Release builds no longer pass the signing password on the command line.

## [0.2.2] - 2026-12-26

### Changed

- The app is now made for Android 14 (`targetSdk 34`, before 28). Newer phones no longer have that reason to warn about an app for an older Android version. Old devices stay supported down to the same version as before.

### Fixed

- The app named itself 0.2.0 on its first screen although 0.2.1 was installed.
- Choosing a file no longer ends the app on devices without a file picker.

## [0.2.1] - 2026-12-26

### Changed

- Videos in the guest need much less work while the controls of the player show or something beside the video changes: only the changed parts are copied, and memory for frames is reused.
- The Wi-Fi radio stays awake while the guest screen is visible, so answers to clicks and keys do not wait in the access point. The app asks for the permission `WAKE_LOCK` for this; Android grants it without a question.
- The default image compression is now automatic (`auto_glz`) instead of LZ, which sends less data for scrolling and photos. A saved LZ setting changes too, because it was the old default; it can be chosen again in Settings.
- The network receive window can grow as far as the system allows.

### Fixed

- A fast wheel turn scrolled only one step per event; now the whole distance counts, and touchpads with fine steps no longer send too many.
- With the pointer captured, quick mouse movements lost a part of their distance.
- Old picture parts could flash beside the video when the player controls appeared.

## [0.2.0] - 2026-12-25

### Changed

- The largest source files are split into parts with one task each: reading drawing messages, drawing, image cache, video, screen, keys and files. The app looks and works as before; a replay of recorded drawing messages gives the same picture as 0.1.16.
- A running session works with its own copy of the settings and gets every change as a whole.

### Fixed

- Several failures in video, sound and closing that were ignored without a trace are now written to the log.

## [0.1.16] - 2026-12-25

### Added

- Connecting has a Cancel button, and Back cancels too. One attempt ends after 60 seconds at the latest.
- The log shows messages that the server sends to the user.

### Changed

- Import asks first when it would change saved connections, and shows the old and new address and whether TLS is turned off. It names the entries it leaves out.
- Renaming a connection to a name in use is refused; before, it silently replaced the other connection. The editor stays open so that nothing typed is lost.
- Android backup holds the connections, CA files and trusted certificates only. Files from the guest and the shared folder are left out.
- Export warns when the text holds a password or a sealed WireGuard setting, and Android 13 or later hides it in the clipboard preview.

### Fixed

- A connection that comes up while the app is in the background is shown when you return. If its screen is gone, the connection is closed and the password wiped.
- Closing the certificate question with Back wipes the typed password and PIN.
- An older screen can no longer overwrite newer settings with its own copy.
- Unused CA files and old temporary files are deleted. In the shared folder, clients idle for five minutes give up their place when another one needs it.

## [0.1.15] - 2026-12-25

### Fixed

- Sending a file to the guest: files over about 10.7 MB could arrive cut off without a message. All files up to 16 MB now arrive complete, and the app stays usable while it reads them, also from a cloud folder.
- Files from the guest: names of more than about 80 Hangul characters can be saved. A transfer that ends early is reported as failed and leaves no partial file. At most four files wait at a time, and the app asks about one after the other.
- When the server reads slowly, keys and mouse buttons no longer stay pressed in the guest. Pointer moves and wheel steps are combined instead.
- Copying text or changing the resolution no longer waits for a file that is being saved.

### Changed

- Guest clipboard text over 1 MB is not copied, and the app says so.

## [0.1.14] - 2026-12-25

### Fixed

- Leaving or reconnecting no longer freezes the app when the server has stopped reading. Keys and mouse buttons that are still down are released in the guest.
- Running out of memory, or an unexpected error in one part of a session, ends that session with a message instead of the whole app. A server can no longer make the app reserve up to 64 MB with one message header.
- When the server closes the main connection, the microphone and all other channels stop at once.
- If the server closes only the input channel, the app now says that keys, mouse and touch no longer work.
- Microphone: an error no longer keeps a CPU core busy, and recording works again after a quick stop and start. Opus sound comes back after a decoder error.
- A server that answers very slowly can no longer hold a connection attempt open: the TLS handshake, the login and the first answer may take 30 seconds each. A broken server key shows a connection error.

### Changed

- All guest screens and hidden drawing areas together now have a memory limit.

## [0.1.13] - 2026-12-25

### Fixed

- Shared folder with write access: moving or copying a file or folder onto itself, over its parent folder or into itself deleted files or filled the storage. These requests are now refused. Changing only upper and lower case in a name works.
- Shared folder: when a replacement fails, for example because the storage is full, the old file stays. One failed request no longer ends sharing for the whole session. Symbolic links are not followed.
- Parts of the guest screen could keep an old picture after a large image was drawn, because cached images took far more memory than they needed.
- Connections and trusted certificates are no longer lost when the app or the device stops while saving. If the certificate records cannot be read, the app says so and leaves the file alone.
- Unusual drawing coordinates from a server no longer end the session.

## [0.1.12] - 2026-12-25

### Changed

- **Auto** is now the first display mode button in the viewer menu, before **Fit**.

## [0.1.11] - 2026-12-24

### Added

- The **Auto** display mode is back: the guest resolution follows the area inside the margins, also after a rotation or size change. This is what **Fit** did in 0.1.10. If you used **Auto** before 0.1.10, choose it again in the menu.

### Changed

- **Fit** only scales the picture again and leaves the guest resolution alone. A fixed resolution is released with **Auto**, not with **Fit**.

### Fixed

- Connecting while a video was playing in the guest could crash the SPICE server (0.15 and 0.16) and the VM with it. ReteSpice now sends its video codec preference only after the server has set up the display.

## [0.1.10] - 2026-12-24

### Changed

- **Fit** now asks the guest for a resolution that fills the area inside the margins, and asks again when the display is rotated or its size or margins change. This needs the guest agent; without it the picture is scaled as before. On very small displays the guest gets the same shape with a shorter side of 600 px. Guests with more than one monitor keep their resolutions. To keep one resolution, use **Resolution... → Keep fixed**.
- The menu always opens at the top of the display.

### Removed

- The **Auto** display mode, because **Fit** now does the same. A saved **Auto** setting becomes **Fit**.

### Fixed

- On Samsung DeX the Floating Box on the top edge has its normal height again and touches the display edge.
- In full screen on Android 4.4 to 10, the space of the hidden navigation bar is no longer left empty.

## [0.1.9] - 2026-12-24

### Added

- When a connection drops, the viewer stays open and offers **Reconnect**. It connects again at once if the server needs no password, and asks for the PIN or password otherwise. A failed attempt offers **Try again**.
- Double-tap the pan button and drag to move it. Its place is saved per device layout.
- In full screen or the Direct keyboard mode, Alt+Tab, the Windows key and similar shortcuts go to the guest. Android 17 or later needs no setup; older versions need the "ReteSpice system keys" accessibility service, which is off until you turn it on.

### Changed

- The menu is a compact panel beside the Floating Box with buttons as wide as their text. A tap outside closes it.
- On Samsung DeX the Floating Box on the top edge is taller, so its buttons stay below the title bar.

### Removed

- The Floating Box no longer moves to a pointer resting on the top edge. Click and drag it with a mouse, touchpad or pen like with a finger.

### Fixed

- Pressing a mouse button on a floating control could still send a click to the guest when the pointer had just been over the guest screen.

## [0.1.8] - 2026-12-24

### Added

- Save the password of a connection on the device and connect with a PIN of 6 to 19 digits. Each connection has its own PIN and a hardware-backed key. Available for TLS connections and for plaintext connections to private IP addresses, on Android 8.0 or later.
- Rest a mouse, touchpad or stylus pointer on the top edge of the screen and the Floating Box moves to it, on Samsung DeX and any other device. Its buttons stay below the system bar that Android shows to the pointer there. It returns to its own place after the pointer leaves.

### Changed

- The Floating Box touches the display edge, whatever the margins of the guest screen are, also beside a display cutout.

### Fixed

- Mouse clicks and movement on the Floating Box, the other floating controls and the full-screen menu no longer also reach the guest.

## [0.1.7] - 2026-12-23

### Added

- Reorder saved connections with ▲ and ▼. The order is saved in `retespice.ini` and comments and unknown lines are preserved.
- Optional video arrival reports (`stream_report`, off by default) let the SPICE server adapt MJPEG quality and rate to a slow link.

### Fixed

- Wake a guest whose display is asleep on connect, so the screen appears without a first click. ReteSpice taps Shift and nudges the pointer up to three times while the guest screen stays dark, and stops at your first input.
- Accept up to 64 simultaneous video streams, so areas beyond the 32nd stream no longer stay without video.

## [0.1.6] - 2026-12-22

### Added

- Switch between Auto and Direct Keys keyboard modes. Use the 한/영 quick key for Korean input and the guest agent for Unicode paste when permitted.

### Fixed

- Preserve MJPEG clipping and draw order across stream changes, and defer bitmap cleanup until decoding and rendering finish.
- Check JPEG dimensions and video memory limits, recover stalled video decoders, and respect cropped YUV output.

### Changed

- Coalesce pending MJPEG frames per stream, reuse video buffers, upload changed display regions and batch input writes. New settings use LZ compression by default.
- Session diagnostics show MJPEG submission latency and exclude failed Canvas posts from FPS.

## [0.1.5] - 2026-12-22

### Added

- Split the Floating Box into two direct-touch cells (`[≡ | ⌨]`, horizontal on top/bottom edges and vertical on left/right edges) so the soft keyboard can be toggled with one tap from anywhere without opening the full-screen menu.
- Added an opt-in **MonPeek-style local crosshair cursor (`+`)** (`Cursor: Remote` / `Cursor: Crosshair (+)` in the Viewer menu and `local_crosshair_cursor` in Global Settings / `retespice.ini`), rendered with a 3:1 black outline and color-coded center (red idle, green left, blue right, yellow middle; precedence `middle > right > left > idle`).
- Added triple-buffered zero-copy GPU `StreamOverlay` video presentation directly onto the `SurfaceHolder` canvas (eliminating full-screen CPU copies per frame), plus 3-tier `MediaCodecModern` fallback (flexible → plain format → alternate/software `c2.android.*`/`OMX.google.*` decoder) and server Display video capability/codec preference logging.
- Added `InsetsModern.isImeVisible(View)` (API 30+ / Android 11+) and a transparent non-focusable `0px PopupWindow` IME probe (API < 30) to support non-shrinking soft keyboards and floating/transparent keyboards cleanly.

### Changed

- Switched `ViewerActivity` to `windowSoftInputMode="stateHidden|adjustNothing"` so docked soft keyboards never shrink the guest viewport; instead, a centered Floating Pan button (`[✥]`) appears above the keyboard to drag-pan vertically.
- Kept the full guest screen visible and touchable alongside floating or transparent keyboards (removed the old IME touch-ignore guard).
- Raised `CursorState.MAX_CACHE_SLOTS` from `128` to `2048` and sent `DisplayBudget.pixmapCachePixels()` on `DISPLAY_INIT` for larger live desktop sessions.
- Enabled TCP `SO_KEEPALIVE` on `SpiceChannel` / `SpiceTls` sockets, added `MOUSE_MOTION_ACK` (`MOTION_ACK_LIMIT = 8`) pacing with `MotionCoalescer` (latest absolute position overwrite + relative delta summing), and rate-limited cursor/video decode error logs.

### Fixed

- Fixed the viewer staying black on connect until the first touch by implementing `SurfaceHolder.Callback2` (`surfaceRedrawNeeded`), guarding `renderFrameOnThread` against consuming dirty flags before `surfaceReady` or on transient `canvas == null` (32 ms bounded retry), adding resume/focus/150 ms safety redraws, replaying session state on `setListener`, and issuing a one-shot harmless wake nudge when `primaryDraws == 0 && !marked` after 450 ms.
- Fixed UI-thread/render-thread pan clamping race by clamping `panX`/`panY` on the UI thread in `setZoomAndPan`.
- Fixed `MSG_MAIN_MOUSE_MODE` parsing (4-byte and 8-byte wire layouts) with deduplicated `shouldRequestClientMouseOnce(...)` client-mouse requests to prevent long-session mouse/cursor log floods and disconnects.

## [0.1.4] - 2026-12-22

### Changed

- Moved `ViewerActivity` rendering onto a dedicated display-priority render thread (`retespice-render`) with partial `dirtyRect` `Bitmap.setPixels` uploads and API 26+ (Android 8.0+) GPU-accelerated `SurfaceHolder.lockHardwareCanvas()` (`SurfaceModern`, with automatic fallback to software `lockCanvas()`).
- Optimized `MediaCodecModern` H.264/VP9/VP8/HEVC decoding with bulk plane-array copies, 2×2 shared-UV BT.601 lookup-table YUV→ARGB conversion (eliminating per-pixel `DirectByteBuffer.get()` and 64-bit divisions), API 23+ `KEY_PRIORITY` / API 30+ `KEY_LOW_LATENCY` hints, input-starvation output draining, and latest-frame-only conversion with zero post-frame idle stall.
- Added zero-allocation reusable `inBitmap` MJPEG/JPEG decoding (`JpegModern`, API 11+ / Android 3.0+) and decoupled `STREAM_DATA` / `STREAM_DATA_SIZED` decoding from `DisplayState.lock` (`prepareStreamJob` → `decodeStreamJob` → `commitStreamFrame`) so video decoding never stalls rendering.
- Optimized `DisplayState` with reusable scratch buffers, a 1:1 `System.arraycopy` `blitClipped` fast path, an `Arrays.fill` solid-fill fast path, row-copy bottom-up frame flipping, cached immutable `QuicDecoder` `Family` tables, buffered `SpiceChannel` I/O (`64 KB` RX / `16 KB` TX, `512 KB` TCP RX buffer hint, non-stream display batching), and stall-free `OpusModern` audio packet draining.
- Added `Render: HW/SW (fps)` and per-codec stream counts (`MJPEG/H264/VP9/VP8/H265`) to Session Info / Stats.

### Fixed

- Fixed `MediaCodecModern.openDecoder()` fallback so a failed optional low-latency `configure()` properly releases and recreates the `MediaCodec` instance before configuring the standard fallback format.

## [0.1.3] - 2026-12-22

### Added

- Added an in-session `Guest Resolution...` dialog in the Viewer Menu with free W×H input (`320–7680 × 200–4320`), `⇄ Swap`, quick presets (including current viewport size), and a `Keep fixed` toggle, displaying a live `Resolution: WxH (Fixed)` status badge when locked.
- Added RubraSpice-compatible `force_resolution`, `forced_width`, and `forced_height` settings in Global Settings and `retespice.ini`, automatically applied via `vdagent` `MONITORS_CONFIG` on connect with up to 3 surface-size verification retries (and cleared when switching scale mode back to `Auto`).

## [0.1.2] - 2026-12-22

### Fixed

- Fixed `GLZ_RGB` / `ZLIB_GLZ_RGB` decoding for `LZ_TYPE_RGBA (9)` images to use GLZ match decoding for the trailing alpha plane (instead of plain LZ `ONE_BYTE`), resolving `LZ byte match out of bounds`, `truncated LZ byte len ext`, and cascading `GLZ ref image not in dictionary` errors on live SPICE servers.
- Fixed GLZ `pixelFlag == 1` (`longPix == 1`) wire byte order so `imageDist` is read before the high `pixelOfs` byte (`<< 17`), resolving `GLZ ref image unavailable` errors on cross-image long-offset matches.
- Updated `GlzDict` to evict entries older than `win_head_dist` before insertion, increased `GlzDict.MAX_SLOTS` to `16384`, and gave `DisplayBudget` 1.5x GLZ dictionary headroom (`6/12/24 MB` for `1M/2M/4M` window pixels).
- Aligned 1-bit palette-less `LZ_PLT` (`PLT1_BE`/`PLT1_LE`) mask fallback with `BitmapDecoder`.
- Added image-type reporting and log throttling to `SpiceSession` display decode errors, keeping per-command `CodecException` errors non-fatal.

## [0.1.1] - 2026-12-21

### Changed

- Switched default light/dark theme palette from `inanis` to the neutral `document` palette (`#FAFAF8` / `#1A4F8A` light, `#121314` / `#8AB4E8` dark).
- Updated app launcher icons to the `rete` series chili pepper (`#9B1B30`) plate with `RETE` wordmark and a hollow monitor + cursor glyph, plus API 26+ (Android 8.0+) adaptive icon and dedicated Android 13+ (API 33+) monochrome themed layer.
- Cleaned documentation to remove device-specific model references, paired Android versions alongside API levels throughout, and shortened the `Slim 28/44` margins preset label so portrait buttons never clip.
- Recaptured all documentation screenshots under the `document` palette.

## [0.1.0] - 2026-12-21

### Added

- Pure-Java SPICE v2.2 protocol core (`src/core/`, zero `android.*`) with Main, Display, Inputs, Cursor, `vdagent`, Audio Playback, Audio Record, and WebDAV channels, plus unified `MSG_LIST` unwrapping and `SET_ACK`/`ACK`/`PING`/`PONG` handling.
- Pure-Java image decoders: `BITMAP` (all 10 formats), `LZ_RGB`, `LZ_PLT`, `GLZ`, `ZLIB_GLZ_RGB`, `LZ4`, and `QUIC`, plus `BitmapFactory` JPEG/MJPEG and API 16+ (Android 4.1+) `MediaCodec` H.264/VP9/VP8/HEVC video stream decoding with 3-failure auto-drop back to MJPEG.
- Mobile-first and Samsung DeX UI built with `inanis` light/dark palette (system auto default with manual lock), Direct Touch and Touchpad modes, draggable edge-snapping Floating Box (`[≡]`), full-screen menu overlay (`Ctrl+Alt+M` / `Alt+F10`), RDP-style Floating Pan button (`[✥]`), Zoom Control Mode, Quick Keys bar, IME area exclusion, S Pen hover/side button, physical mouse (+ API 26+ / Android 8.0+ `requestPointerCapture`), and XT Set 1 hardware keyboard (including Hangul/Hanja keys).
- Independent, composable per-form-factor (`phone_portrait`, `phone_landscape`, `tablet`, `dex_external`) `autoInsets`, `immersive`, and `extraGuard` (`top/bottom/left/right` dp) margins with live preview shading and post-margin `MONITORS_CONFIG` auto-resize.
- `vdagent` support: debounced `MONITORS_CONFIG` auto-resize, manual `Redraw Guest Screen` (`-8px` bounce), clipboard sync policies with manual Paste -> Guest button, SAF file upload, and guest-to-host file receive (`off`/`ask`/`auto`, default `ask`).
- Audio playback (`AudioTrack` S16 PCM API 9+ / Android 2.3+, `MediaCodec` Opus API 21+ / Android 5.0+), optional `AudioRecord` microphone capture (API 23+ / Android 6.0+ runtime permission), and in-process HTTP/1.1 WebDAV server (`org.spice-space.webdav.0`) with read-only toggle.
- Line-preserving in-place `retespice.ini` persistence, RubraSpice `.ini` import/export, bilingual English/Korean strings (`values` and `values-ko`), and in-app Guest Setup Help (`?`).
- SDK CLI-only reproducible single-dex build (`aapt2`, two-pass `javac`, `api-check.py` for `minSdk 9` / Android 2.3, `d8`, `zipalign`, `apksigner`), plus pure-Java unit, loopback, HTTP/DAV, and soak test suites (`TestRunner`).

### Security

- Verified TLS 1.3/1.2 by default via read-only vendored `org.reteget.core.tls` (`vendor/reteget_tls/`), custom CA PEM support, SHA-256 certificate pinning with unknown/changed prompts, and explicit plaintext opt-in (no silent TLS downgrade).
- Pure-Java 1024-bit RSA-OAEP-SHA1 SPICE ticket encryption, TLS-only SASL `PLAIN`, immediate password wiping, and zero password/ticket persistence or logging.
- Strict `vdagent` filename sanitization (strips paths, control/Bidi chars, prefixes Windows reserved names) and canonical-root sandboxing in `WebDavServer.LocalFileBackend`.
- WireGuard exclusion policy: warns and ignores `wg_conf_sealed` on connect while preserving WireGuard INI entries untouched.
