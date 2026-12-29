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
| `processing.py` | 영상처리. 지그 부싱 검출(`detect_bushings`, 영상용 `BushingTracker`)과 오버레이(`draw_bushings`). | OpenCV. UI 의존 없음. |
| `main.py` | 진입점. `CaptureWorker`(캡처 스레드), `Viewer`(스트림과 창 연결), `process_frame()`. | 위 셋 |

- 영상처리 코드는 `processing.py`에 두고, `main.py`의 `process_frame()`에서는 호출만 한다. `process_frame()`은 BGR 프레임을 받아 BGR 또는 흑백(1채널) 이미지를 돌려주면 된다. 캡처 스레드에서 돌아서 UI를 막지 않는다.
- 보기 모드는 두 가지다. `Processed`(기본)는 검출 결과를 영상 위에 그리고, `Raw`는 카메라 영상을 그대로 보여준다. PC는 버튼으로, 안드로이드는 폰 화면을 빠르게 두 번 터치하거나 조절 패널의 버튼으로 바꾼다.
- 스냅샷은 화면에 표시된 이미지를 저장한다. `Processed` 모드에서는 원 오버레이가 그려진 채로, `Raw` 모드에서는 원본이 저장된다.

## 검사 대상과 원 검출

- 검사 대상은 적층용 지그다. 지그의 홀 안에 페라이트(사용자 표현 "페러뭐시기", 정확한 명칭 미확인)를 7층으로 쌓고, 층 사이에 에폭시 접착제를 넣은 뒤 소결로에서 경화시킨다.
- 위에서 보면 흰 플라스틱 3분할 링이 금속 부싱을 물고 있다. 화면에 그리는 원은 둘이다.

| 이름 | 무엇 | 화면 색 | 비고 |
|---|---|---|---|
| `face` | 평평한 금속 면의 바깥 가장자리 | 파랑(굵게) | **ROI.** 이 원 안쪽이 관심 영역이다. 반드시 찾아야 한다. |
| `ring` | 흰 플라스틱 링의 바깥 윤곽 | 흰색(가늘게) | 보조. 보일 때만 그린다. 링이 부싱보다 높이 있어서 중심이 face와 조금 어긋난다(먼 화면에서 13px쯤). |

- 가운데 관통 홀(bore)과 그 둘레의 턱(boss)은 화면에 그리지 않는다. 검출기 안에서 face가 부싱인지 확인하는 데만 쓴다. 치수 기준이 아니다.
- 치수(사용자 확인): **face(파란 원) 지름 5mm, ring(흰 원) 지름 8mm.** 페라이트도 지름 5mm이고 face에 정확히 맞는다. 상수는 `FACE_DIAMETER_MM`, `RING_DIAMETER_MM`.
- 찾는 방법: face 가장자리(밝음→어두움)를 찾되, 그것만으로는 부싱이라고 보지 않는다. face와 플라스틱 사이의 어두운 틈이 끝나는 가장자리(face 반지름의 1.13배)나 bore·boss 가장자리(face의 1/2.36배, 1.36/2.36배)가 제자리에 함께 있어야 한다. 비율은 캡처에서 측정한 값이고 `processing.py` / `BushingDetector.kt`의 상수다.
- ring은 face를 찾은 뒤에 찾는다. face 반지름의 1.4~2.4배 사이에서 밝음→어두움 가장자리를 모아 원을 맞춘다. 윤곽에 홈이 셋 있어서 방향의 40%만 맞아도 인정한다.
- **부싱으로 보고하는 조건**(사용자 결정). 셋 다 맞아야 하고, 하나라도 어긋나면 아무것도 그리지 않는다.
  - face와 ring이 둘 다 잡힌다. 하나만 잡히면 버린다.
  - 두 원의 중심 거리가 face 반지름의 0.2배 이하다(`MAX_CENTER_OFFSET`). 바로 위에서 보면 0.10~0.17, 비스듬히 보면 0.24 이상으로 측정됐다.
  - ring이 화면 안에 다 들어온다. 가장자리에 잘리면 버린다.
- 후보 위치는 구멍에 기대지 않는다. 축소한 영상의 가장자리 픽셀들이 "원의 중심이 있을 만한 곳"에 투표하고, 표가 몰린 곳을 후보로 쓴다.
- mm 환산은 부싱마다 한다(촬영 거리에 따라 배율이 달라서). ROI 안의 배율은 face 지름 = 5mm로 계산한다. 링은 face보다 높이(렌즈에 가까이) 있어서 배율이 다르므로, 링 윗면의 배율은 ring 지름 = 8mm로 따로 계산한다. 화면 표에 둘 다 um/px로 나온다(먼 화면에서 face 18.4, ring 15.2).
- 한 화면에 부싱이 여러 개 찍힐 수 있다. 전부 찾아 왼쪽부터 번호를 붙인다.
- 영상이 이어질 때는 이전 프레임에서 찾은 자리만 다시 확인하고, 화면 전체 탐색은 가끔만 한다(PC 15프레임마다, 폰 20회마다. 놓치면 즉시 전체 탐색). 화면에 부싱이 하나도 없는 동안에는 전체 탐색을 드물게 한다(PC 5프레임마다, 폰 1초마다).
- 화면 표의 글씨는 설명하는 원과 같은 색이다(ROI 부분 파랑, ring 부분 흰색).
- 알려진 한계: 링이 화면에 다 들어오지 않는 근접 촬영에서는 잡지 않는다(위 조건 때문에. `captures/capture_*.png` 5장이 그렇다). 후보 위치가 실제 중심에서 4~5px 넘게 벗어나면 놓친다. bore가 가려진 경우는 구멍을 칠해서 지운 합성 영상으로만 확인했고 실제 페라이트로는 확인하지 않았다.
## 안드로이드 버전 (`android/`)

폰에 현미경을 꽂고 HDMI로 출력하는 APK. 진행 중이며, 설계 방향은 아직 확정 전이라 `LOG.md`에 있다.

- 대상 기기: Galaxy Note 9 (SM-N960N, Android 10). USB-C 허브(HDMI + USB + 충전)로 연결한다.
- 요구 사항: HDMI 연결 시 폰 스로틀링을 줄이기 위해 폰 화면은 끄거나 최소로 동작해야 한다.
- 빌드: `android/`에서 `JAVA_HOME`을 `C:\Users\sidsid84\Android\jdk-17.0.20.1+1`로 두고 `gradlew.bat assembleDebug`. SDK 위치는 `android/local.properties`에 있다.
- 결과물: `android/app/build/outputs/apk/debug/app-debug.apk`
- 설치: Wi-Fi 디버깅 상태에서 `adb -s 192.168.137.157:5555 install -r <apk>` 후 `adb shell am start -n com.microlens.viewer/.MainActivity`. 설치하면 앱이 재시작된다.

### 안드로이드 코드 구조

| 파일 | 역할 |
|---|---|
| `Camera.kt` | 장치 연결, 스트림, 조절 항목. 영상은 라이브러리가 화면에 직접 그린다. `frameListener`를 걸면 프레임(YUY2)도 받는다. |
| `BushingDetector.kt` | 부싱 검출. `processing.py`와 같은 방법을 OpenCV 없이 Kotlin으로 옮긴 것. 안드로이드 의존이 없다. |
| `FrameProcessor.kt` | 검출을 별도 스레드에서 초당 최대 4회(부싱이 없는 동안은 1회) 돌리고 결과를 메인 스레드로 넘긴다. 로그 태그 `MicroLensProcessing`에 소요 시간과 결과를 2초마다 남긴다. |
| `OverlayView.kt` | 영상 위에 겹쳐 놓는 투명 뷰. ROI 원, 링 윤곽, 번호, 치수 표를 그린다. |
| `ExternalScreen.kt` / `ViewerUi.kt` | HDMI 화면 / 폰 화면. 둘 다 영상 뷰 위에 `OverlayView`를 올린다. 폰 화면은 한 번 터치하면 조절 패널, 빠르게 두 번 터치하면 검출 켜기/끄기다. |
| `ControlPanel.kt` | 조절 항목 슬라이더와 `View: Processed / Raw` 버튼. |
| `MainActivity.kt` | 진입점. 위의 것들을 연결한다. |

- 폰에서는 영상을 건드리지 않는다. 영상은 원래대로 30fps로 화면에 가고, 검출 결과만 그 위에 그린다. `Raw` 모드에서는 프레임을 아예 받지 않아 추가 부하가 없다.
- 폰의 검출기는 발열을 줄이려고 절반 해상도에서 계산하고, 추적할 때는 부싱 둘레만 읽는다. 그 외 방법은 PC와 같다.
- 검출은 CPU로 한다. GPU로 옮기지 않는다: 검출 스레드가 코어 하나의 13%쯤이라 옮겨도 줄일 것이 거의 없고, 앱 CPU의 대부분은 영상 출력과 카메라 수신(라이브러리)이 쓴다.
- 프레임 형식은 YUY2로 받는다. NV21로 받으면 라이브러리가 매 프레임을 한 번 더 변환해서 코어 절반쯤을 더 쓴다.
- 검출기 시험: `android/`에서 `gradlew.bat testDebugUnitTest`. PC의 JVM에서 `captures/`의 영상으로 돌린다(없으면 건너뜀). `capture_*.png`는 PC 뷰어의 근접 스냅샷, `sample_far*.png`·`sample_wide.png`는 폰 HDMI 화면에서 받은 시험용 영상이다. 다른 이미지를 넣어보려면 `-Pimages=경로1;경로2`. 결과 출력은 `app/build/test-results/testDebugUnitTest/*.xml`에 있다.
- 검출 방법을 바꿀 때는 `processing.py`와 `BushingDetector.kt`를 같이 바꾼다.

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
