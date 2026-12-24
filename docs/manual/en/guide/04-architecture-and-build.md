# Architecture and Build

## Layout Overview

- **`src/core/java/org/retespice/core/`**: Pure-Java SPICE v2.2 core with zero `android.*` dependencies — protocol framing, RSA-OAEP-SHA1, TLS wrapper, codecs, display state/budget, XT scancodes, cursor state, `vdagent`, video negotiation, audio FSM, HTTP/1.1 WebDAV server, INI persistence, certificate pin store, and in-memory log ring.
- **`vendor/reteget_tls/`**: Read-only pure-Java TLS 1.3/1.2 implementation (`org.reteget.core.tls`) paired with bundled root certificates (`src/android/res/raw/trusted_roots.pem`).
- **`src/android/java-modern/`**: API 20–34 (Android 4.4W–14) helpers compiled in pass 1 against `android-34` (Android 14) (window insets, immersive mode, pointer capture, SAF, `MediaCodec`, clipboard, Opus, runtime permissions).
- **`src/android/java/`**: Floor-safe UI and engines compiled in pass 2 against `android-19` (Android 4.4) and checked against `minSdk 9` (Android 2.3) with `api-check.py`.
- **`tests/core/`**: Standalone JVM unit, codec, loopback SPICE, WebDAV, and soak test suite (`TestRunner`).

## Reproducible Zero-Gradle Build

ReteSpice requires only a JDK and Android SDK command-line tools (`aapt2`, `javac`, `d8`, `zipalign`, `apksigner`). All zip timestamps are pinned to UTC (`TZ=UTC`).

```sh
sh scripts/test.sh                 # Run 450 pure-Java unit, codec, loopback & soak tests
sh scripts/build.sh                # Two-pass javac, api-check (minSdk 9 / Android 2.3), single-dex debug APK
sh scripts/build.sh --unsigned     # Deterministic unsigned APK for reproducibility verification
```

Release builds require `RETESPICE_KEYSTORE`, `RETESPICE_KEY_ALIAS`, and `RETESPICE_KEYSTORE_PASS` with JDK 21:

```sh
JAVA_HOME=/path/to/jdk-21 \
RETESPICE_KEYSTORE=/path/to/retespice.keystore \
RETESPICE_KEY_ALIAS=retespice \
RETESPICE_KEYSTORE_PASS="$(cat /path/to/pass)" \
sh scripts/build.sh --release
```

## Configuration File (`retespice.ini`)

Profiles and global settings are stored in app-private internal storage as `retespice.ini`. When you save a change, ReteSpice updates only modified keys in place while preserving comments, blank lines, unknown keys (including WireGuard keys imported from RubraSpice), and line endings. This file never contains passwords or authentication tickets. A password you choose to save is kept encrypted in a separate folder that is left out of backups.

Example profile entry:

```ini
[workstation]
host=spice.example.internal
port=5900
tls=1
```

## License

ReteSpice is released under the **MIT License**. See [LICENSE](https://github.com/rubidus-api/retespice_apk/blob/main/LICENSE).
