# 구조와 빌드

## 디렉터리 구조

- **`src/core/java/org/retespice/core/`**: `android.*` 의존성이 전혀 없는 순수 Java SPICE v2.2 코어 — 프로토콜 프레이밍, RSA-OAEP-SHA1, TLS 래퍼, 코덱, 디스플레이 상태·예산, XT 스캔코드, 커서 상태, `vdagent`, 비디오 협상, 오디오 상태 머신, HTTP/1.1 WebDAV 서버, INI 저장, 인증서 핀 저장소, 메모리 링 로그.
- **`vendor/reteget_tls/`**: 읽기 전용 순수 Java TLS 1.3/1.2 구현(`org.reteget.core.tls`)과 내장 루트 인증서(`src/android/res/raw/trusted_roots.pem`).
- **`src/android/java-modern/`**: `android-34` (Android 14) 기준 1패스 컴파일되는 API 20–34 (Android 4.4W–14) 헬퍼(인셋, immersive, 포인터 캡처, SAF, `MediaCodec`, 클립보드, Opus, 런타임 권한).
- **`src/android/java/`**: `android-19` (Android 4.4) 기준 2패스 컴파일 후 `api-check.py`로 `minSdk 9` (Android 2.3) 안전성을 검증하는 UI 및 엔진.
- **`tests/core/`**: 독립 JVM 단위·코덱·루프백 SPICE·WebDAV·소크 테스트(`TestRunner`).

## 재현 가능한 Zero-Gradle 빌드

JDK와 Android SDK CLI 도구(`aapt2`, `javac`, `d8`, `zipalign`, `apksigner`)만으로 빌드하며, 모든 zip 타임스탬프는 UTC(`TZ=UTC`)로 고정됩니다.

```sh
sh scripts/test.sh                 # 순수 Java 단위·코덱·루프백·소크 테스트 450개 실행
sh scripts/build.sh                # 2-pass javac, api-check (minSdk 9 / Android 2.3), 단일 dex 디버그 APK
sh scripts/build.sh --unsigned     # 재현성 검증용 미서명 결정적 APK 빌드
```

릴리스 빌드는 JDK 21과 `RETESPICE_KEYSTORE`, `RETESPICE_KEY_ALIAS`, `RETESPICE_KEYSTORE_PASS` 환경 변수가 필요합니다.

```sh
JAVA_HOME=/path/to/jdk-21 \
RETESPICE_KEYSTORE=/path/to/retespice.keystore \
RETESPICE_KEY_ALIAS=retespice \
RETESPICE_KEYSTORE_PASS="$(cat /path/to/pass)" \
sh scripts/build.sh --release
```

## 설정 파일 (`retespice.ini`)

프로필과 전역 설정은 앱 내부 저장소의 `retespice.ini`에 저장됩니다. 저장 시 변경된 키만 제자리에서 수정하므로 주석, 빈 줄, 알 수 없는 키(RubraSpice에서 가져온 WireGuard 키 포함), 줄바꿈 형식이 그대로 보존됩니다. 이 파일에는 비밀번호와 인증 티켓이 들어가지 않습니다. 사용자가 저장하기로 한 암호는 백업에서 제외되는 별도 폴더에 암호화해 보관합니다.

```ini
[workstation]
host=spice.example.internal
port=5900
tls=1
```

## 라이선스

ReteSpice는 **MIT 라이선스**로 배포됩니다. [LICENSE](https://github.com/rubidus-api/retespice_apk/blob/main/LICENSE)를 참조하세요.
