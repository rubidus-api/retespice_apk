# Guest Agent, Audio, and WebDAV

## Guest Agent (`vdagent`)

Install and run `spice-vdagent` inside Linux guests (or **SPICE Guest Tools** on Windows guests) to enable automatic resize, clipboard synchronization, and file transfer.

### Auto-Resize and Redraw

- ReteSpice sends debounced `MONITORS_CONFIG` updates after subtracting effective insets and DeX guard margins.
- If a guest desktop looks stale after resume or rotation, tap **Redraw Guest Screen** in the menu to trigger a brief `-8px` bounce resize.

### Clipboard Synchronization

Choose your clipboard policy in **Settings** (`bidirectional`, `host_to_guest`, `guest_to_host`, or `off`). You can also send clipboard text manually at any time using **Paste -> Guest** in the viewer menu. Guest text over 1 MB is not copied; the app tells you when that happens.

### File Transfer

- **Host to Guest**: Use **Upload...** in the menu (uses Android SAF on supported versions). One file may be up to 16 MB.
- **Guest to Host**: Controlled by the **Incoming File Policy** in Global Settings: `off`, `ask` (default), or `auto`.
- **Safety**: Incoming filenames are sanitized strictly — path separators, traversal sequences, control characters, and Unicode Bidi overrides are stripped, and Windows reserved device names are prefixed safely.

## Audio Playback and Microphone

- **Playback**: Uses `AudioTrack` S16 PCM on API 9+ (Android 2.3+) and adds `MediaCodec` Opus decoding on API 21+ (Android 5.0+).
- **Record (optional)**: Uses `AudioRecord` microphone capture with runtime permission prompt on API 23+ (Android 6.0+).
- Both channels expose mute and gain controls without requiring external native libraries.

## Shared Folder (WebDAV)

1. Enable **WebDAV** in Global Settings (keep **Read-Only** enabled unless guest writes are required) and choose a local shared folder.
2. Reconnect your SPICE session.
3. Run `spice-webdavd` inside the guest (`org.spice-space.webdav.0`).

The built-in HTTP/1.1 WebDAV server confines all requests inside the configured root using canonical path sandboxing. Requests to move or copy something onto itself, over its parent folder or into itself are refused. If the app stops in the middle of a replacement, the old file is in the same folder under a name that starts with `.retespice-old-`.

## Image and Video Codecs

ReteSpice includes clean-room pure-Java decoders for:

- `BITMAP` (all 10 SPICE bitmap formats)
- `LZ_RGB`, `LZ_PLT`, `GLZ`, `ZLIB_GLZ_RGB`, `LZ4`, and `QUIC`
- JPEG/MJPEG via Android `BitmapFactory`
- Video streams (`H.264`, `VP9`, `VP8`, `HEVC`) via Android `MediaCodec` on API 16+ (Android 4.1+)

If a video stream reports 3 consecutive zero-frame failures, ReteSpice automatically drops back to MJPEG so the session stays usable. Server GStreamer capability verdicts are recorded in the session log.
