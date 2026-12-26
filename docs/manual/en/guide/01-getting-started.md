# Getting Started

ReteSpice is a standalone, MIT-licensed SPICE v2.2 client for Android written in pure Java against the Android framework alone. It ships as a single-dex APK with zero Gradle, AndroidX, GMS, or NDK dependencies.

## Compatibility Tiers

| Tier | API Range | Notes |
| --- | --- | --- |
| Best-effort floor | API 9–15 (Android 2.3–4.0) | Pure-Java TLS 1.3/1.2, software decoders + `BitmapFactory`, `AudioTrack` PCM, `RGB_565` tier option |
| Transitional | API 16–20 (Android 4.1–4.4) | Adds `MediaCodec` H.264/VP8, hover/stylus events, `IMMERSIVE_STICKY`, and SAF document picker |
| Primary minimum baseline | API 21–25 (Android 5.0–7.1) | Full baseline (`ARGB_8888`, Opus, `WindowInsets`) |
| Modern & DeX | API 26–36 (Android 8.0–16, `targetSdk 34` / Android 14) | Pointer capture, display cutouts, Samsung DeX guard margins, and keep-alive hints |

## Installing

Download `retespice-0.2.4.apk` from the [GitHub Releases](https://github.com/rubidus-api/retespice_apk/releases) page, verify its checksum against `SHA256SUMS` if desired, and install it on your device. No separate libraries or services are required.

## Connections Screen

When ReteSpice launches, it opens the **Connections** screen styled with the flat `document` palette. By default the theme follows the system light/dark setting (`SYSTEM`), and you can lock it to `LIGHT` or `DARK` in **Settings**.

![ReteSpice Connections screen in dark mode](../../../../docs/screenshots/connections-dark.png)

Header buttons fit on a single row even on narrow 320dp screens:

- **`+`**: Add a new SPICE connection profile.
- **`Settings`**: Configure theme, default compression (`auto_glz`: the server picks the method for each picture), clipboard policy, `vdagent` file transfer, incoming file policy (`off` / `ask` / `auto`), audio, and WebDAV.
- **`Log`**: View the in-memory ring buffer log (credentials and tickets are never logged).
- **`?`**: Open the built-in Guest Setup Help reference.

Use **▲** and **▼** on a connection to change its place in the list. The order is saved in `retespice.ini`: the whole section moves together with the comment lines right above it.

You can also import and export profiles via **Import .ini** and **Export .ini** using the RubraSpice `.ini` format. If an import would change saved connections or leave some out, the app shows them and asks first.

## Verified TLS and Authentication

Security is enabled by default:

1. **Verify TLS (ON by default)**: Uses the pure-Java TLS 1.3/1.2 stack (`org.reteget.core.tls`) so even older Android devices with expired system roots verify modern certificates properly. You can attach a custom CA PEM file per profile.
2. **SHA-256 Certificate Pinning**: Unknown or changed server certificates prompt for explicit confirmation before connecting.
3. **Explicit Plaintext Opt-In**: Plaintext TCP requires unchecking **Verify TLS** explicitly. ReteSpice never silently downgrades a failed TLS connection to plaintext.
4. **Authentication**: Supports standard SPICE ticket password encryption (1024-bit `RSA-OAEP-SHA1`) and TLS-only SASL `PLAIN`. Passwords are never saved to `retespice.ini` or written to logs, and temporary buffers are wiped after handshake.

### Saving a Password with a PIN

You can enter a short PIN instead of the server password. This needs Android 8.0 or later, a screen lock, and a device that protects keys in hardware.

1. Save the connection, tap **Connect**, type the password and check **Save password on this device with a PIN**.
2. Choose a PIN of 6 to 19 digits and repeat it. Each connection has its own PIN.
3. The password is saved once the connection succeeds. From then on, ReteSpice asks for the PIN every time.

The PIN screen also has **Change PIN**, **Delete saved password** and **Type password**.

- Saving works for TLS connections, and for plaintext connections to a private IP address such as `192.168.x.x` or `10.x.x.x`. Plaintext cannot verify the server: on another network, a device with the same address could receive the password.
- **There is no recovery.** If you forget the PIN, delete the saved password and save it again. The password on the server does not change.
- After five wrong PINs you must wait 30 seconds, and longer after each further one, up to 15 minutes.
- The saved password is removed when you delete the connection or change its host, port or TLS setting. If the server certificate changes, the password is not sent; type it and save it again.
- Saved passwords are not part of `retespice.ini`, exports or backups, and do not move to a new device.

![ReteSpice Connections screen in light mode](../../../../docs/screenshots/connections-light.png)

## WireGuard Policy

WireGuard tunneling is intentionally excluded from ReteSpice on Android. If you import or connect to a RubraSpice profile containing `wg_conf_sealed`:

- ReteSpice displays a warning dialog stating that WireGuard is not supported in this Android version.
- The tunnel configuration is ignored during connection.
- All WireGuard keys remain untouched in `retespice.ini` so your file stays lossless when exported back to desktop.
