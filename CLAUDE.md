# micro_lens

USB 현미경 뷰어를 만드는 프로젝트. 현미경 영상을 실시간으로 보고, 카메라 조절 항목을 UI에서 바꾸고, 스냅샷을 저장한다.

## 저장소

- GitHub: https://github.com/sidsid84-kor/micro_viewer (공개, 브랜치 `main`)
- `.venv/`, `captures/`, `logs/`, `LOG.md`, 안드로이드 빌드 결과물과 `android/local.properties`는 올리지 않는다. 저장소에는 최종 형태만 올리고, 작업 기록은 로컬 `LOG.md`와 커밋 이력으로 남긴다.

## 환경

- Windows 11, Python 3.10, 가상환경은 `.venv`
- 패키지: `opencv-python`(영상 캡처), `PySide6`(UI), `comtypes`(DirectShow로 카메라 조절)
- 실행: `.venv\Scripts\python.exe main.py [--index 0] [--width 1920] [--height 1080] [--fps 30]`

## 코드 구조

흐름은 `camera.py`(캡처) → `main.py`의 `process_frame()` → `ui.py`(표시)다.

| 파일 | 역할 | 의존 |
|---|---|---|
| `camera.py` | 카메라 열기(`open_capture`), 조절 항목 조회·읽기·쓰기(`list_camera_controls`, `CameraControl`). 실패는 `CameraError`로 올린다. | OpenCV, comtypes. UI 의존 없음. |
| `ui.py` | 창과 위젯(`MainWindow`, `ControlRow`). 프레임 표시와 조절 항목 편집만 한다. 스트림은 소유하지 않고 `camera_toggled` 시그널만 낸다. | PySide6, `camera.py`의 타입 |
| `main.py` | 진입점. `CaptureWorker`(캡처 스레드), `Viewer`(스트림과 창 연결), `process_frame()`. | 위 둘 |

- 영상처리는 `main.py`의 `process_frame()`에 넣는다. BGR 프레임을 받아 BGR 또는 흑백(1채널) 이미지를 돌려주면 된다. 캡처 스레드에서 돌아서 UI를 막지 않는다.
- 스냅샷은 화면에 표시된 이미지, 즉 `process_frame()`을 거친 결과를 저장한다.
- 영상처리 코드가 커지면 `processing.py`로 빼고 `main.py`에서는 호출만 한다.

## 안드로이드 버전 (`android/`)

폰에 현미경을 꽂고 HDMI로 출력하는 APK. 진행 중이며, 설계 방향은 아직 확정 전이라 `LOG.md`에 있다.

- 대상 기기: Galaxy Note 9 (SM-N960N, Android 10). USB-C 허브(HDMI + USB + 충전)로 연결한다.
- 요구 사항: HDMI 연결 시 폰 스로틀링을 줄이기 위해 폰 화면은 끄거나 최소로 동작해야 한다.
- 빌드: `android/`에서 `JAVA_HOME`을 `C:\Users\sidsid84\Android\jdk-17.0.20.1+1`로 두고 `gradlew.bat assembleDebug`. SDK 위치는 `android/local.properties`에 있다.
- 결과물: `android/app/build/outputs/apk/debug/app-debug.apk`

### 개발폰 설정

개발폰은 개발 전용이라 설정을 자유롭게 바꿔도 된다. 대신 폰에 가한 변경은 전부 `android/tools/setup_dev_phone.ps1`에 넣어서, 다음 개발폰에도 같은 설정을 그대로 적용할 수 있게 한다. 폰 설정을 손으로만 바꾸고 끝내지 않는다.

새 폰에 적용하는 순서:

1. 폰에서 개발자 옵션을 켠다: 설정 → 휴대전화 정보 → 소프트웨어 정보 → 빌드번호 7번.
2. 설정 → 개발자 옵션 → USB 디버깅을 켠다.
3. 폰을 허브 없이 PC에 데이터 케이블로 직접 꽂고, "USB 디버깅 허용" 창에서 "항상 허용"을 고른다.
4. (Wi-Fi 디버깅을 쓸 경우) PC의 모바일 핫스팟을 켜고 폰을 거기에 연결한다.
5. `android/`에서 APK를 빌드한 뒤 `powershell -File tools\setup_dev_phone.ps1 -Install -Wifi`를 실행한다.

스크립트가 하는 일:

| 변경 | 이유 |
|---|---|
| Samsung DeX 비활성화 (`com.sec.android.desktopmode.uiservice`, `com.sec.android.app.desktoplauncher`) | DeX가 HDMI 화면을 차지하면 앱이 그 화면을 쓸 수 없다. |
| Play 스토어 비활성화 (`com.android.vending`) | 백그라운드 앱 업데이트가 CPU를 써서 발열을 올린다. |
| Galaxy Store 비활성화 (`com.sec.android.app.samsungapps`) | 위와 같다. |
| 앱에 카메라 권한 부여 | Android 10 이상은 카메라 권한이 있어야 USB 카메라 접근이 허용된다. |
| `-Install`: 디버그 APK 설치 | |
| `-Wifi`: Wi-Fi 디버깅으로 전환 | 현미경을 꽂으면 USB 포트가 점유돼 케이블로 디버깅할 수 없다. 폰을 재부팅하면 풀린다. |

- 비활성화는 삭제가 아니다. `-Undo`로 전부 되돌린다.
- 폰이 허브를 거쳐 있으면 PC에서 보이지 않는다. 설정과 첫 설치는 반드시 직접 연결로 한다.

## 하드웨어

- 장치: Teslong Camera, `VID_F007&PID_A999`, 펌웨어 리비전 `0802`
- 표준 UVC 카메라라 별도 드라이버가 필요 없다 (Windows 기본 `usbvideo`).
- USB 인터페이스는 영상용 하나뿐이다. 시리얼, HID 같은 디버그 통로는 없다.
- 초점은 수동이다. 본체 초점 링과 대상과의 거리로 맞춘다. 소프트웨어 초점·줌은 없다.
- 조명(LED)은 케이블의 다이얼로만 조절한다. 소프트웨어로는 끄거나 밝기를 바꿀 수 없다.

### 영상 포맷

| 포맷 | 1920x1080 | 1280x720 | 640x480 |
|---|---|---|---|
| MJPG | 30fps | 25fps | 25fps |
| YUY2 | 5fps | 10fps | 25fps |

### 조절 항목 (장치가 보고한 값)

| 항목 | 범위 | 기본값 | Auto |
|---|---|---|---|
| Brightness | -64 ~ 64 | 0 | 없음 |
| Contrast | 0 ~ 95 | 2 | 없음 |
| Hue | -2000 ~ 2000 | 0 | 없음 |
| Saturation | 0 ~ 100 | 80 | 없음 |
| Sharpness | 1 ~ 7 | 2 | 없음 |
| Gamma | 64 ~ 300 | 84 | 없음 |
| White Balance | 2800 ~ 6500 | 5100 | 있음 |
| Backlight Compensation | 0 ~ 128 | 0 | 없음 |
| Exposure | -10 ~ -4 | -6 | 있음 |

- 모든 항목의 step은 1이다.
- Exposure 값은 노출 시간(초)의 log2다. -6이면 1/64초.
- Gain, Focus, Zoom, Pan, Tilt, Iris는 지원하지 않는다.

### 제조사 전용 유닛 (쓰기 금지)

UVC 확장 유닛이 2개 있다.

- `{28F03370-6311-4A2E-BA2C-6890EB334016}`: 항목 3개. Sonix 계열 칩의 레지스터 접근용으로 알려진 ID.
- `{63610682-5070-49AB-B8CC-B3855E8D221D}`: 항목 20개. 일부 항목은 펌웨어 코드 영역이 그대로 읽힌다.

칩 메모리에 직접 접근하는 통로라 값을 쓰면 장치가 벽돌이 될 수 있다. 사용자가 명시적으로 요청하지 않는 한 이 유닛에 쓰기를 하지 않는다.

## UI (`ui.py`)

- 왼쪽: 실시간 영상. 창 크기에 맞춰 비율을 유지하며 스케일된다.
- 오른쪽 패널, 위에서부터:
  - `Camera: ON / OFF` 토글. OFF면 스트림을 멈추고 카메라를 놓아줘서 다른 프로그램이 쓸 수 있다. 스트림이 끊기면 자동으로 OFF가 된다.
  - 조절 항목 슬라이더. 항목마다 현재 값, `Default` 버튼이 있고, Auto를 지원하는 항목에는 `Auto` 체크박스가 붙는다.
  - `Reset all to default`
  - `Save snapshot`: `captures/capture_YYYYMMDD_HHMMSS.png`로 저장.
- 슬라이더는 하드코딩하지 않는다. 시작할 때 장치에 범위·step·기본값을 물어서 지원하는 항목만 만든다.
- 조절 항목은 DirectShow의 `IAMVideoProcAmp` / `IAMCameraControl`로 조회하고 읽고 쓴다 (OpenCV의 `cap.set`은 범위를 알려주지 않는다).

## 주의할 점

- 캡처 백엔드는 `cv2.CAP_DSHOW`를 쓴다. 조절 항목 조회도 같은 DirectShow 열거 순서를 써서 카메라 인덱스가 서로 맞는다.
- `CAP_PROP_FOURCC`(MJPG)는 해상도·fps 다음, 맨 마지막에 지정해야 한다. 먼저 지정하면 YUY2로 돌아가 1080p가 5fps가 된다.
- 카메라는 한 번에 한 프로그램만 열 수 있다. 다른 뷰어가 켜져 있으면 열리지 않는다.
- 카메라를 여는 데 3초쯤 걸린다.
- UI를 창 없이 검증할 때는 `QT_QPA_PLATFORM=offscreen`으로 실행한다.

## 규칙

- 코드, 주석, 파일명, 커밋 메시지는 영어. 문서와 설명은 한글.
- 이 파일(`CLAUDE.md`)에는 확정된 결정과 현재 상태만 적는다. 조사 과정, 시도한 것, 검증 결과, 남은 일은 `LOG.md`에 적는다.
- 작업을 하면 `LOG.md`에 날짜별로 항목을 추가한다. 결정이 확정되거나 바뀌면 그때 이 파일을 고친다.
