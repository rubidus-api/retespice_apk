**한국어** | [English](README.md) · [Pages](https://rubidus-api.github.io/retespice_apk/ko/) · [Releases](https://github.com/rubidus-api/retespice_apk/releases) · [APK v0.2.4](https://github.com/rubidus-api/retespice_apk/releases/download/v0.2.4/retespice-0.2.4.apk) · [매뉴얼](https://rubidus-api.github.io/retespice_apk/ko/manual/) · [PDF(ko)](https://github.com/rubidus-api/retespice_apk/releases/download/v0.2.4/retespice-manual-0.2.4-ko.pdf) · [PDF(en)](https://github.com/rubidus-api/retespice_apk/releases/download/v0.2.4/retespice-manual-0.2.4-en.pdf)

# ReteSpice

RubraSpice를 참고하여 만든 MIT 라이선스의 경량 순수 Java Android SPICE 클라이언트입니다(WireGuard 기능 제외).

## 스크린샷

| 실시간 뷰어 | 메뉴 | 접속 목록 (다크) | DeX 여백 미리보기 |
| :---: | :---: | :---: | :---: |
| ![실시간 SPICE 뷰어](docs/screenshots/viewer-live.png) | ![메뉴 패널](docs/screenshots/viewer-menu.png) | ![다크 모드 접속 목록](docs/screenshots/connections-dark.png) | ![DeX 여백 미리보기](docs/screenshots/margins-dex-preview.png) |

## 상태

ReteSpice `v0.2.4`는 Android 5.0 이상에서 원격 화면을 OpenGL ES로 그려, 작은 변화는 바뀐 부분만 GPU로 보냅니다. 영상 프레임마다 하는 일을 줄이고, 원격 화면을 보는 동안 Wi-Fi를 깨워 두며, 서버가 그림 압축 방식을 고르게 하여 스크롤할 때 데이터를 덜 받습니다. 클릭과 휠은 포인터가 있는 자리에서 동작하고, 메모리가 모자라 영상 프레임이 안 들어가도 세션이 끊기지 않습니다. 접속하는 중에 취소할 수 있고, 가져오기는 저장된 접속을 바꾸거나 TLS를 끄기 전에 묻습니다.

## 주요 기능

- **순수 Java SPICE v2.2 코어 (`src/core/`, `android.*` 없음)**: Main, Display, Inputs, Cursor, `vdagent`, Audio Playback, Audio Record, WebDAV 7개 채널 지원, 통합 `MSG_LIST` 처리, 서피스 검증, `SET_ACK`/`ACK`/`PING`/`PONG` 프레이밍.
- **보안 우선 전송**: 순수 Java TLS(`org.reteget.core.tls`, 읽기 전용 벤더)를 통한 TLS 1.3/1.2 기본 검증, 사용자 지정 CA PEM 로드, SHA-256 인증서 피닝(미확인/변경 시 프롬프트), 명시적 평문 옵트인(조용한 폴백 없음), 1024-bit RSA-OAEP-SHA1 티켓 암호화, TLS 전용 SASL `PLAIN`, 비밀번호 로그 기록 없음, 하드웨어 키와 PIN으로 보호하는 선택형 암호 저장(Android 8.0 이상).
- **이미지 및 비디오 코덱**: 순수 Java `BITMAP`(10종 포맷), `LZ_RGB`, `LZ_PLT`, `GLZ`, `ZLIB_GLZ_RGB`, `LZ4`, `QUIC`; `BitmapFactory` JPEG/MJPEG; Android `MediaCodec` H.264/VP9/VP8/HEVC(API 16+ / Android 4.1+, 기능 탐색, `MULTI_CODEC`, GStreamer 판정 로그, 0프레임 3회 오류 시 MJPEG 자동 폴백).
- **모바일·삼성 DeX UX**: `document` 라이트/다크 테마(시스템 자동 추종 + 수동 고정 옵션), 전체 화면 직접 터치 / 터치패드(상대 커서) 선택, 터치패드 모드에서도 항상 직접 터치로 동작하는 드래그 스냅 플로팅 박스(`[≡]`), 메뉴 패널(`Ctrl+Alt+M` / `Alt+F10`), RDP 스타일 플로팅 이동 버튼(`[✥]`), 메뉴 진입 확대 조절 모드, 퀵키 바, 소프트 키보드(IME) 영역 입력 제외, S Pen 호버/사이드 버튼, 물리 마우스(API 26+ / Android 8.0+ 포인터 캡처), XT Set 1 하드웨어 키보드(한영/한자 포함).
- **독립 DeX·폼팩터 여백 가드**: `phone_portrait`, `phone_landscape`, `tablet`, `dex_external` 별로 `autoInsets`, `immersive`, `extraGuard`(상/하/좌/우 dp)를 독립적으로 조합하고 실시간 미리보기 음영 및 여백 차감 후 `MONITORS_CONFIG` 자동 리사이즈 수행.
- **게스트 에이전트 (`vdagent`)**: 디바운스 `MONITORS_CONFIG` 자동 리사이즈, 수동 `화면 다시 그리기`(`-8px` 바운스), 양방향 클립보드(`bidirectional` / `host_to_guest` / `guest_to_host` / `off`) + 수동 붙여넣기 버튼, SAF 파일 업로드, 게스트→호스트 수신(`off` / `ask` / `auto`, 기본 `ask`, Bidi/경로탈출/예약어 파일명 정제).
- **오디오 및 공유 폴더**: `AudioTrack` S16 PCM 재생(API 9+ / Android 2.3+) 및 `MediaCodec` Opus 디코딩(API 21+ / Android 5.0+), 선택적 `AudioRecord` 마이크 캡처(API 23+ / Android 6.0+ 런타임 권한); 인프로세스 HTTP/1.1 WebDAV 서버(`spice-webdavd`, `org.spice-space.webdav.0`, canonical 루트 샌드박스 및 읽기 전용 토글).
- **설정 호환 및 WireGuard 정책**: 줄 단위 보존 인플레이스 `retespice.ini` 저장 및 RubraSpice `.ini` 가져오기/내보내기. WireGuard는 제외되며 `wg_conf_sealed`가 있는 프로필 접속 시 미지원 경고 후 터널을 무시하고 설정 파일의 관련 키는 그대로 보존합니다.
- **다국어 리소스**: 영어 기본 및 한국어(`values-ko`).

## Android 호환성

| 단계 | API 범위 | 비고 |
|---|---|---|
| 노력 목표 하한 | API 9–15 (Android 2.3–4.0) | 기본 TLS, 소프트웨어 코덱 + `BitmapFactory`, `AudioTrack` PCM, `RGB_565` 티어 옵션 |
| 과도기 지원 | API 16–20 (Android 4.1–4.4) | `MediaCodec` H.264/VP8, 호버/스타일러스, `IMMERSIVE_STICKY`, SAF 파일 선택 |
| 최소 보장 기준 | API 21–25 (Android 5.0–7.1) | 전체 기준선 (`ARGB_8888`, Opus, `WindowInsets`) 보장 |
| 최신 및 DeX | API 26–36 (Android 8.0–16, `targetSdk 34` / Android 14) | 포인터 캡처, 컷아웃, 삼성 DeX 여백 가드 및 keep-alive 힌트 |

## 빌드 및 테스트

JDK 및 Android SDK CLI 도구만으로 빌드합니다(Gradle, AndroidX, GMS, NDK 없음, 단일 dex).

```sh
sh scripts/test.sh                 # 순수 Java 단위·코덱·루프백·소크 테스트
sh scripts/build.sh                # 2-pass javac, api-check (minSdk 9 / Android 2.3), 단일 dex 디버그 APK
sh scripts/build.sh --unsigned     # 재현성 검증용 미서명 APK 빌드
sh scripts/emulator.sh <avd-name> dist/retespice-0.2.4-debug.apk
```

## 게스트 설정 안내

- **자동 해상도, 클립보드, 파일 전송**: Linux 게스트에서 `spice-vdagent`, Windows 게스트에서 SPICE Guest Tools를 실행하세요.
- **공유 폴더 (WebDAV)**: 전역 설정에서 WebDAV를 켜고 재연결한 뒤 게스트에서 `spice-webdavd`를 실행하세요(`org.spice-space.webdav.0`).
- 앱 내 연결 목록 헤더 또는 세션 메뉴의 **`?` (게스트 설정 안내)** 버튼에서 요약 가이드를 확인할 수 있습니다.

## 라이선스

MIT. [LICENSE](LICENSE)를 참조하세요.
