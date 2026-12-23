# 시작하기

ReteSpice는 안드로이드 프레임워크만 사용해 순수 Java로 작성한 MIT 라이선스 단독 SPICE v2.2 클라이언트입니다. Gradle, AndroidX, GMS, NDK 없이 단일 dex APK로 배포됩니다.

## 호환성 단계

| 단계 | API 범위 | 비고 |
| --- | --- | --- |
| 노력 목표 하한 | API 9–15 (Android 2.3–4.0) | 순수 Java TLS 1.3/1.2, 소프트웨어 디코더 + `BitmapFactory`, `AudioTrack` PCM, `RGB_565` 티어 옵션 |
| 과도기 지원 | API 16–20 (Android 4.1–4.4) | `MediaCodec` H.264/VP8, 호버/스타일러스, `IMMERSIVE_STICKY`, SAF 파일 선택 추가 |
| 최소 보장 기준 | API 21–25 (Android 5.0–7.1) | 전체 기준선 (`ARGB_8888`, Opus, `WindowInsets`) |
| 최신 및 DeX | API 26–36 (Android 8.0–16, `targetSdk 28` / Android 9) | 포인터 캡처, 컷아웃, 삼성 DeX 여백 가드 및 keep-alive 힌트 |

## 설치

[GitHub Releases](https://github.com/rubidus-api/retespice_apk/releases) 페이지에서 `retespice-0.1.7.apk`를 내려받아(필요 시 `SHA256SUMS`로 체크섬 검증) 기기에 설치하세요. 별도의 라이브러리나 서비스가 필요하지 않습니다.

## 접속 화면

앱을 실행하면 플랫 `document` 팔레트가 적용된 **접속 목록** 화면이 열립니다. 기본 테마는 시스템 라이트/다크 설정을 자동 추종(`SYSTEM`)하며, **설정**에서 `LIGHT` 또는 `DARK`로 고정할 수 있습니다.

![다크 모드 ReteSpice 접속 목록 화면](../../../../docs/screenshots/connections-dark.png)

상단 헤더 버튼은 좁은 320dp 화면에서도 한 줄에 정렬됩니다.

- **`+`**: 새 SPICE 접속 프로필을 추가합니다.
- **`Settings` / `설정`**: 테마, 기본 압축, 클립보드 정책, `vdagent` 파일 전송, 수신 정책(`off` / `ask` / `auto`), 오디오, WebDAV를 설정합니다.
- **`Log` / `로그`**: 메모리 내 링 버퍼 로그를 확인합니다(비밀번호·티켓은 절대 기록되지 않음).
- **`?`**: 내장 게스트 설정 안내 창을 엽니다.

연결 카드의 **▲**, **▼** 버튼으로 목록 순서를 바꿀 수 있습니다. 순서는 `retespice.ini`에 저장되며, 섹션 전체가 바로 위 주석과 함께 이동합니다.

**Import .ini** / **Export .ini** 버튼으로 RubraSpice `.ini` 파일을 가져오거나 내보낼 수 있습니다.

## 기본 TLS 검증과 인증

보안이 기본값으로 활성화되어 있습니다.

1. **TLS 검증 (기본 ON)**: 순수 Java TLS 1.3/1.2 스택(`org.reteget.core.tls`)을 사용해 루트 인증서가 만료된 구형 기기에서도 최신 서버 인증서를 검증합니다. 프로필별로 사용자 지정 CA PEM 파일을 지정할 수 있습니다.
2. **SHA-256 인증서 피닝**: 처음 보거나 변경된 인증서는 접속 전 사용자에게 확인 프롬프트를 표시합니다.
3. **명시적 평문 옵트인**: 평문 TCP는 **Verify TLS**를 직접 해제한 경우에만 허용되며, TLS 실패 시 조용히 평문으로 강등하지 않습니다.
4. **인증**: 1024-bit `RSA-OAEP-SHA1` 티켓 비밀번호 인증과 TLS 전용 SASL `PLAIN`을 지원합니다. 비밀번호는 `retespice.ini`나 로그에 저장되지 않으며 핸드셰이크 후 메모리에서 즉시 소거됩니다.

![라이트 모드 ReteSpice 접속 목록 화면](../../../../docs/screenshots/connections-light.png)

## WireGuard 정책

안드로이드용 ReteSpice에서는 WireGuard 터널링 기능을 제외했습니다. `wg_conf_sealed`가 포함된 RubraSpice 프로필을 가져오거나 접속하면 다음처럼 동작합니다.

- 현재 Android 버전에서는 WireGuard를 지원하지 않는다는 경고 대화상자를 표시합니다.
- 접속 시 터널 설정을 무시합니다.
- 데스크톱으로 다시 내보낼 때 손실이 없도록 `retespice.ini` 안의 관련 WireGuard 키는 수정하거나 삭제하지 않고 그대로 보존합니다.
