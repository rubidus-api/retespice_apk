# 게스트 에이전트, 오디오, WebDAV

## 게스트 에이전트 (`vdagent`)

자동 해상도 변경, 클립보드 동기화, 파일 전송을 쓰려면 Linux 게스트에 `spice-vdagent`를, Windows 게스트에 **SPICE Guest Tools**를 설치해 실행하세요.

### 자동 리사이즈와 화면 다시 그리기

- 유효 인셋과 DeX 가드 여백을 차감한 크기로 디바운스된 `MONITORS_CONFIG` 요청을 보냅니다.
- 화면 회전이나 복귀 후 게스트 화면이 깨져 보이면 메뉴에서 **Redraw Guest Screen / 화면 다시 그리기**를 눌러 짧은 `-8px` 바운스 리사이즈를 실행하세요.

### 클립보드 동기화

**Settings / 설정**에서 `bidirectional`, `host_to_guest`, `guest_to_host`, `off` 중 정책을 선택할 수 있습니다. 뷰어 메뉴의 **Paste -> Guest** 버튼으로 언제든 수동 전송도 가능합니다. 게스트 글이 1 MB를 넘으면 가져오지 않고 안내를 표시합니다.

### 파일 전송

- **호스트 → 게스트**: 메뉴의 파일 전송 버튼을 사용합니다(지원 버전에서 Android SAF 사용). 파일 하나는 16 MB까지입니다.
- **게스트 → 호스트**: 전역 설정의 수신 정책(`off`, `ask`(기본), `auto`)을 따릅니다.
- **보안 정제**: 수신 파일명에서 경로 구분자, 상위 디렉터리 탐색(`..`), 제어 문자, 유니코드 Bidi 제어 문자를 제거하고 Windows 예약 장치 이름은 안전하게 접두어를 붙입니다.

## 오디오 재생과 마이크

- **재생**: API 9+ (Android 2.3+) `AudioTrack` S16 PCM을 기본 지원하며 API 21+ (Android 5.0+)에서는 `MediaCodec` Opus 디코딩을 지원합니다.
- **녹음(선택)**: API 23+ (Android 6.0+) 런타임 권한 요청과 함께 `AudioRecord` 마이크 입력을 지원합니다.
- 별도의 네이티브 라이브러리 없이 음소거와 볼륨 조절이 가능합니다.

## 공유 폴더 (WebDAV)

1. 전역 설정에서 **WebDAV**를 켜고(쓰기가 꼭 필요하지 않으면 **Read-Only** 유지) 로컬 공유 폴더를 지정합니다.
2. SPICE 세션을 다시 연결합니다.
3. 게스트 내부에서 `spice-webdavd`를 실행합니다(`org.spice-space.webdav.0`).

내장 HTTP/1.1 WebDAV 서버는 canonical 경로 샌드박스로 지정된 루트 밖 접근을 차단합니다. 파일이나 폴더를 자기 자신, 상위 폴더, 자기 안으로 옮기거나 복사하는 요청은 거절합니다. 바꾸는 도중에 앱이 꺼지면 이전 파일은 같은 폴더에 `.retespice-old-`로 시작하는 이름으로 남아 있습니다.

## 이미지 및 비디오 코덱

ReteSpice는 다음 클린룸 순수 Java 디코더를 내장합니다.

- `BITMAP` (10종 포맷 전부)
- `LZ_RGB`, `LZ_PLT`, `GLZ`, `ZLIB_GLZ_RGB`, `LZ4`, `QUIC`
- Android `BitmapFactory` 기반 JPEG/MJPEG
- API 16+ (Android 4.1+) Android `MediaCodec` 기반 비디오 스트림(`H.264`, `VP9`, `VP8`, `HEVC`)

비디오 스트림에서 0프레임 오류가 3회 연속 발생하면 자동으로 MJPEG로 폴백해 세션이 끊기지 않도록 유지하며, 서버 GStreamer 판정 결과는 세션 로그에 기록됩니다.
