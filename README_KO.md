# DroidPodCallTTS — 전화 발신 + 한국어 TTS 자동 낭독 앱 (Android 12 · 갤럭시 A31)

> **대상 기기**: 삼성 갤럭시 A31 (`SM-A315N`, Android 12 / API 31, `arm64-v8a`)
> **패키지명**: `com.eal.droidpodcalltts`
> **빌드**: Kotlin · `minSdk 26` · `targetSdk 34` · `compileSdk 34` · AGP 8.5.2 · Gradle 8.7 · JDK 17
>
> ⚠️ 이 ZIP에는 **컴파일된 APK 파일이 들어 있지 않습니다.**
> GitHub 저장소에 올리면 **GitHub Actions가 자동으로 디버그 APK(`app-debug.apk`)를 빌드**해 Artifact로 내려받을 수 있게 해 주는 **완성된 안드로이드 프로젝트**입니다. (2번 항목 참고)

---

## 1. 이 앱은 무엇을 하고, 무엇을 못 하나 (꼭 먼저 읽어 주세요)

### 1-1. 실제 동작 흐름

```
DroidPod(phone.openUrl "calltts://call?...")
        │  (또는 앱 화면에서 직접 입력 / 다른 앱에서 텍스트 공유)
        ▼
MainActivity ── 값 파싱(번호·텍스트·반복·대기·모드·속도) ──▶ 화면 표시 ──▶ 자동 시작
        ▼
CallTtsService (포그라운드 서비스, 타입 mediaPlayback)
        │ ① 한국어 TTS(TextToSpeech, Locale.KOREAN) 초기화
        │ ② 통화 상태 감지기 등록 (API 31+ TelephonyCallback / 이전 버전 PhoneStateListener)
        │ ③ ACTION_CALL + tel:번호 로 전화 발신
        │ ④ 통화 연결(OFFHOOK) 감지 → [오디오 경로 조정] → delay초 대기
        │ ⑤ TTS 낭독 (repeat회, 1회↔2회 사이 1.2초 휴식)
        │ ⑥ 완료 → 통화 종료 시도(일반 앱은 대부분 제한됨) → 서비스 종료
        ▼
앱 화면 상태 칸/로그 칸에 "발신 중 → 통화 연결 감지 → TTS 재생 중 → 완료/오류" 표시
```

### 1-2. Android 12 보안 한계 — 왜 "직접 주입"이 안 되나

**Android 10 이상(이 기기는 Android 12)의 보안 정책상, 일반 앱(비루팅·서드파티 앱)은 셀룰러 통화의 송신 음성 채널(상대방에게 가는 소리, 업링크)에 TTS 오디오를 직접 주입할 수 없습니다.**

- 통화 오디오 캡처/주입에 필요한 `AudioSource.VOICE_UPLINK`, `VOICE_DOWNLINK`, `VOICE_CALL` 등은 시스템(플랫폼 서명) 앱이나 기본 전화 앱만 사용할 수 있습니다.
- `AudioManager.setParameters()` 계열의 숨은 라우팅 트릭도 Android 10 이후 일반 앱에서는 막혀 있습니다.
- 루팅, 커스텀 ROM, 제조사 시스템 서명, 또는 기본 통화 앱(다이얼러)으로 등록하지 않는 한 이 제한은 풀리지 않습니다.
- 그래서 **"앱 안에서 TTS를 틀면 상대방이 바로 듣는다"는 방식은 이 앱(과 어떤 일반 앱)으로도 불가능**합니다.

### 1-3. 그래서 이 앱이 제공하는 두 가지 우회 모드

| 모드 | 원리 | 장점 | 한계 |
|---|---|---|---|
| **① 스피커폰 테스트 모드** (`mode=speaker`) | 통화 중 스피커폰을 켜고, 스피커로 나온 TTS 소리를 폰 마이크가 다시 줍게 함 | **케이블 없이 바로 테스트 가능** | 갤럭시의 노이즈 캔슬링·주변 소음 때문에 상대방에게 들리는 **음질이 떨어지거나 끊길 수 있음** |
| **② 3.5mm 케이블 모드** (`mode=cable`) | 3.5mm TRRS 오디오 루프백 케이블로 폰의 이어폰 출력을 폰의 마이크 입력으로 되돌려 보냄 | **깨끗한 음질** (전기적 직결) | 루프백 케이블(별도 구매) 필요, 되울림(에코) 완화를 위해 통화 볼륨을 낮게 자동 조정 |

이 앱은 한국어 TTS로 **텍스트를 읽어 줄 뿐**, 상대방의 말을 알아듣거나 대화하는 기능은 하지 않습니다.

### 1-4. 동작상의 제약 (정직하게)

- **통화 강제 종료**: 낭독이 끝나면 `TelecomManager.endCall()`을 시도하지만, Android 12에서 일반 앱은 통화를 강제로 끊을 권한이 없어 **대부분 `SecurityException`이 나고 무시**합니다. 이때 로그에 "통화 앱에서 직접 종료해 주세요"가 남습니다.
- **USIM 필요**: 실제 발신은 통화 앱이 하므로 **유심(USIM)이 인식된 상태**여야 합니다. 유심이 없거나 비행기 모드이면 "긴급 전화만 가능합니다"가 뜨고 `OFFHOOK`이 오지 않아 30초 뒤 오류로 종료됩니다.
- **연결 감지 실패 시**: `READ_PHONE_STATE` 권한이 없으면 상태를 감지하지 못해 대기 시간 후 바로 낭독을 시작합니다(권장: 권한 허용).
- **볼륨**: 스피커폰 모드는 미디어·통화 볼륨을 최대로, 케이블 모드는 미디어 볼륨 최대·통화 볼륨 낮게 자동 조정하고 서비스 종료 시 원래대로 되돌립니다. 일부 기기에서 자동 조절이 거부되면 로그에 안내가 나오니 볼륨 버튼으로 직접 맞춰 주세요.
- **화면/배터리**: 통화·낭독 중 화면이 꺼져도 유지되도록 부분 wake lock을 잡지만(최대 10분), 삼성 배터리 최적화가 서비스를 끊지 않도록 3번 항목의 **배터리 최적화 예외**를 꼭 설정해 주세요.
- **서버·네트워크 없음**: 모든 처리는 폰 안에서만 이루어집니다. TTS는 폰에 설치된 TTS 엔진(삼성 텍스트 음성 변환 등)의 한국어 음성을 사용합니다.
- **Android 14 호환**: 포그라운드 서비스 타입은 `mediaPlayback`으로 선언했습니다(`phoneCall` 타입은 Android 14+에서 기본 전화 앱/`MANAGE_OWN_CALLS`가 있어야 시작 가능해서 일반 앱에 안전한 `mediaPlayback`을 선택).

---

## 2. GitHub에 올려 2분 만에 APK 파일 받는 순서

> 준비물: GitHub 계정, 인터넷 브라우저. (Android Studio, Java, Gradle 설치 필요 없음 — 빌드는 GitHub Actions 서버가 합니다.)

### 단계 1 — ZIP 풀기

`DroidPodCallTTS_Android12.zip`의 압축을 풀면 `DroidPodCallTTS` 폴더가 나옵니다. 그 안에는 아래 같은 파일들이 들어 있습니다.

```
DroidPodCallTTS/
├── .github/workflows/build-apk.yml   ← GitHub Actions 빌드 설정 (꼭 필요!)
├── build.gradle                      ← 최상위 Gradle 설정 (AGP 8.5.2, Kotlin 1.9.24)
├── settings.gradle
├── gradle.properties
├── .gitignore
├── README_KO.md                      ← 이 문서
└── app/
    ├── build.gradle                  ← 앱 모듈 (namespace com.eal.droidpodcalltts)
    ├── proguard-rules.pro
    └── src/main/
        ├── AndroidManifest.xml       ← 권한·딥링크(calltts://)·서비스 선언
        ├── java/com/eal/droidpodcalltts/
        │   ├── CallParams.kt         ← 딥링크 파싱·값 보정
        │   ├── MainActivity.kt       ← 화면 UI·권한·미리 듣기·딥링크/공유 진입점
        │   └── CallTtsService.kt     ← 발신·통화 감지·오디오 라우팅·TTS 낭독 서비스
        └── res/
            ├── layout/activity_main.xml
            ├── values/strings.xml, colors.xml, themes.xml
            ├── drawable/bg_input.xml, ic_launcher_foreground.xml, ic_stat_call.xml
            └── mipmap-anydpi-v26/ic_launcher.xml, ic_launcher_round.xml
```

### 단계 2 — GitHub에 새 저장소 만들기

1. 브라우저에서 `https://github.com` 로그인 → 오른쪽 위 **`+` → New repository**.
2. **Repository name**: `DroidPodCallTTS`
3. 공개 범위는 **Private**(권장, 회사 내부용) 또는 Public 아무거나 좋습니다.
   - Private 저장소도 무료 계정에서 GitHub Actions 월 2,000분이 제공되므로 빌드(1~3분)에는 충분합니다.
4. **Create repository** 클릭.

### 단계 3 — 파일 올리기

1. 새 저장소 화면의 **"uploading an existing file"** 링크를 누릅니다. (또는 **Add file → Upload files**)
2. 압축을 푼 `DroidPodCallTTS` 폴더를 열고 **폴더 안의 내용물 전부**(`.github` 폴더, `app` 폴더, `build.gradle`, `settings.gradle`, `gradle.properties`, `.gitignore`, `README_KO.md`)를 선택해 업로드 영역으로 **드래그 앤 드롭**합니다.
   - ⚠️ `DroidPodCallTTS` 폴더 **자체**를 끌어다 놓으면 저장소 안에 `DroidPodCallTTS/build.gradle`처럼 한 겹 더 들어가 빌드가 실패합니다. **폴더를 열고 그 "안의 내용물"을** 올리세요.
   - ⚠️ **`.github`는 점으로 시작하는 숨김 폴더**입니다. Windows 탐색기에서는 그대로 보입니다. **Mac**이라면 Finder에서 `Cmd + Shift + .` 로 숨김 파일을 표시한 뒤 `.github`가 함께 선택되게 하세요.
3. 아래 **Commit changes** 버튼을 누릅니다(메시지는 아무거나, 예: `first upload`).

> **업로드 후 확인 (중요)**: 저장소 첫 화면에 `build.gradle`, `settings.gradle`, `app` 폴더, **`.github/workflows/build-apk.yml`** 이 보이면 정상입니다.
> `.github` 폴더가 안 보이면(브라우저가 숨김 폴더를 건너뛴 경우):
> 저장소에서 **Add file → Create new file** → 파일 이름 칸에 `.github/workflows/build-apk.yml` 을 그대로 입력(슬래시가 자동으로 폴더를 만듭니다) → 원본 `build-apk.yml` 내용을 붙여넣고 **Commit changes**.

### 단계 4 — 빌드 결과(APK) 내려받기

1. 저장소 위쪽 **Actions** 탭을 누릅니다.
2. 왼쪽 목록에서 **Build Debug APK** 워크플로를 클릭 → 맨 위 실행 항목(노란 점 → 초록 체크)을 클릭합니다.
   - 업로드 직후 빌드가 자동으로 시작됩니다(보통 **1~4분**). 초록 체크가 될 때까지 새로고침하세요.
   - 자동으로 안 돌았으면: Actions → **Build Debug APK** → **Run workflow** → 초록 **Run workflow** 버튼.
3. 초록 체크가 되면 실행 화면 아래쪽 **Artifacts** 영역의 **`DroidPodCallTTS-debug-apk`** 를 클릭해 ZIP을 내려받습니다.
4. ZIP을 풀면 **`app-debug.apk`** 가 나옵니다. (서명은 안드로이드 기본 디버그 키로 자동 서명되어 바로 설치 가능합니다.)

> 빌드가 빨간 X로 실패하면 실행 화면의 "Build debug APK" 단계 로그를 그대로 보내 주세요. 대표 원인은 ① `.github` 누락 ② 파일이 한 겹 더 들어간 업로드(저장소 루트에 `build.gradle`이 없음)입니다.

### (참고) 빌드 설정 요약 — `.github/workflows/build-apk.yml`

- `ubuntu-latest`, `actions/checkout@v4`
- `actions/setup-java@v4` (Temurin JDK 17)
- `android-actions/setup-android@v3` + `sdkmanager` 로 `platforms;android-34`, `build-tools;34.0.0`
- `gradle/actions/setup-gradle@v4` 에서 **Gradle 8.7** 설치 (이 프로젝트에는 `gradle-wrapper.jar`가 없으므로 `gradlew` 대신 `gradle` 명령을 사용)
- `gradle --no-daemon assembleDebug` → `app/build/outputs/apk/debug/app-debug.apk`
- `actions/upload-artifact@v4` 로 Artifact 업로드 (이름 `DroidPodCallTTS-debug-apk`, 보관 30일)

---

## 3. 갤럭시 A31(Android 12) 설치 및 권한 설정 방법

### 3-1. APK를 폰으로 옮기기

- 내려받은 `app-debug.apk`를 카카오톡 "나에게 보내기"·구글 드라이브·USB 케이블 등으로 폰에 전송합니다.

### 3-2. 설치 (출처를 알 수 없는 앱 허용)

1. 폰의 **내 파일** 앱에서 `app-debug.apk`를 탭합니다.
2. "보안을 위해 출처를 알 수 없는 앱의 설치는 차단되어 있습니다" 창이 뜨면 → **설정** → **이 출처 허용(내 파일)** 스위치를 켭니다.
   - 직접 경로: **설정 → 애플리케이션 → ⋮(오른쪽 위 점 3개) → 특수 액세스 → 출처를 알 수 없는 앱 설치** → 사용하는 파일 앱(내 파일 등)을 **허용**.
3. 뒤로 돌아와 **설치** → **열기**.
4. 설치 후에는 보안을 위해 **출처를 알 수 없는 앱 설치 허용을 다시 꺼 두는 것을 권장**합니다.

### 3-3. 첫 실행 — 권한 허용

앱을 열고 **`권한 요청`** 버튼(또는 첫 실행 시 자동 안내)을 누르면 아래 권한을 차례로 묻습니다. **모두 허용**해 주세요.

| 권한 | 용도 |
|---|---|
| 전화 (`CALL_PHONE`) | 전화 걸기 (`ACTION_CALL`) |
| 전화 상태 읽기 (`READ_PHONE_STATE`) | 통화 연결(OFFHOOK)/종료(IDLE) 감지 |
| 통화 종료 (`ANSWER_PHONE_CALLS`) | 낭독 후 통화 종료 시도 (일반 앱은 제한될 수 있음) |
| 알림 (`POST_NOTIFICATIONS`) | Android 13+용. Android 12는 자동 허용 |
| 오디오 설정 변경 (`MODIFY_AUDIO_SETTINGS`) | 스피커폰·볼륨 조정 (설치 시 자동 허용, 묻지 않음) |

거부했으면: **설정 → 애플리케이션 → DroidPod 전화 TTS → 권한**에서 직접 켤 수 있습니다.

### 3-4. TTS 한국어 엔진 확인 (필수)

1. **설정 → 일반 → 텍스트 읽어주기(TTS)** (기기에 따라 **유틸리티 → 텍스트 음성 변환**)
2. **기본 엔진**: **삼성 텍스트 음성 변환** (또는 설치된 Google TTS) 선택
3. 엔진 오른쪽 **톱니바퀴** → **언어** → **한국어**가 설치/선택되어 있는지 확인 → 없으면 **음성 데이터 설치**로 내려받기.
4. 왼쪽 아래 **"예제 재생"**으로 소리가 나는지 확인.
5. 앱으로 돌아와 **`미리 듣기`** 버튼 → 한국어 음성이 들리면 준비 완료.

### 3-5. 배터리 최적화 예외 (권장)

통화·낭독 중에 시스템이 서비스를 끊지 않도록:

**설정 → 배터리 및 디바이스 케어 → 배터리 → 백그라운드 사용 제한 → 잠자지 않는 앱(절전 예외 앱)** → **추가** → **DroidPod 전화 TTS** 선택.

### 3-6. 간단 동작 확인

1. 스피커폰 테스트 모드, 1회, 대기 4초, 속도 1.0으로 두고
2. 전화번호에 **본인 다른 번호 또는 가까운 지인 번호**(통화 가능한 번호)를 넣고,
3. 텍스트에 "안녕하세요. 테스트입니다." 입력 → **전화 걸고 TTS 낭독**.
4. 통화가 연결되면 로그에 "통화 연결 감지(OFFHOOK)"가 찍히고, 4초 뒤 TTS가 스피커로 나옵니다.

---

## 4. DroidPod에서 호출하기

### 4-1. 딥링크 형식

```
calltts://call?number=<번호>&text=<URL 인코딩된 텍스트>&repeat=<1|2>&delay=<초>&mode=<speaker|cable>&rate=<0.8~1.3>
```

| 파라미터 | 필수 | 설명 | 기본값 |
|---|---|---|---|
| `number` | ✅ | 전화번호 (하이픈·공백·괄호는 자동 제거) | — |
| `text` | ✅ | 읽어 줄 텍스트 (URL 인코딩 필수) | — |
| `repeat` | | 반복 횟수 `1` 또는 `2` | `2` |
| `delay` | | 통화 연결 후 대기 초 `0~30` (소수 가능, 예: `4.5`) | `4` |
| `mode` | | `speaker`(스피커폰) 또는 `cable`(3.5mm 케이블) | `speaker` |
| `rate` | | 말하기 속도 `0.8~1.3` | `1.0` |
| `auto` | | `0`이면 화면에 값만 채우고 자동 발신하지 않음 | `1`(자동 발신) |

보조 별칭: `to`·`phone`(number), `message`·`body`(text), `count`(repeat), `delaySec`(delay), `speed`(rate)도 인식합니다.

**예시 (텍스트 "안녕하세요" URL 인코딩 = `%EC%95%88%EB%85%95%ED%95%98%EC%84%B8%EC%9A%94`)**

```
calltts://call?number=01012345678&text=%EC%95%88%EB%85%95%ED%95%98%EC%84%B8%EC%9A%94&repeat=2&delay=4&mode=speaker&rate=1.0
```

딥링크로 들어오면 앱이 **값을 화면에 채우고 곧바로 발신·낭독 시퀀스를 시작**합니다.
(처음 한 번은 권한 허용 창이 뜨므로 사용자가 "허용"을 눌러야 하고, 그 뒤부터는 자동으로 진행됩니다.)

### 4-2. DroidPod 스크립트(`phone.openUrl`) 실제 예제

DroidPod의 `phone.openUrl`은 기본이 HTTP(S) 전용이므로 **반드시 `allow_deep_link: true`** 옵션이 필요합니다. `wait_package`로 우리 앱(`com.eal.droidpodcalltts`)이 포그라운드에 올라오는지 확인시킬 수 있습니다.

**예제 A — 스피커폰 모드, 2회 반복, 4초 대기**

```js
// DroidPod run (target: "phone") — ES5.1+ 동기 스크립트
var number = "01012345678";
var message = "안녕하세요. (주)이알 AX본부입니다. 오늘 오후 3시에 간부회의가 있습니다. 자리 부탁드립니다.";
var url = "calltts://call?number=" + encodeURIComponent(number)
        + "&text=" + encodeURIComponent(message)
        + "&repeat=2&delay=4&mode=speaker&rate=1.0";

return phone.openUrl(url, {
  allow_deep_link: true,
  wait_package: "com.eal.droidpodcalltts"
});
```

**예제 B — 3.5mm 케이블 모드, 1회, 5초 대기, 1.2배속**

```js
var number = "01012345678";
var message = "안녕하세요. (주)이알 AX본부 홍기태 팀장입니다. 회의 자료 확인 부탁드립니다.";
var url = "calltts://call?number=" + encodeURIComponent(number)
        + "&text=" + encodeURIComponent(message)
        + "&repeat=1&delay=5&mode=cable&rate=1.2";

return phone.openUrl(url, { allow_deep_link: true, wait_package: "com.eal.droidpodcalltts" });
```

**예제 C — 값만 채워 두고 사용자가 화면에서 실행하게 하기 (`auto=0`)**

```js
var url = "calltts://call?number=01012345678&text=" + encodeURIComponent("안녕하세요")
        + "&auto=0";
return phone.openUrl(url, { allow_deep_link: true });
```

> 💡 텍스트가 길면 URL 길이가 길어집니다. 수백 자 이상은 텍스트를 줄이거나 나눠서 보내세요. (실용상 1,000자 이내 권장)
> 💡 호출 전에 폰이 잠겨 있으면 먼저 깨워 두세요(`phone.globalAction("wake")`). 통화 화면이 시스템에 의해 전면에 뜨면서 앱 서비스는 백그라운드에서 계속 진행됩니다.

### 4-3. 텍스트 공유(ACTION_SEND)로 보내는 방법

다른 앱에서 텍스트를 공유(공유 시트 → **DroidPod 전화 TTS**)하면 아래 형식을 해석합니다.

- `01012345678|안녕하세요. 테스트입니다.` → 번호와 본문 분리
- `01012345678` 줄바꿈 `안녕하세요. 테스트입니다.` → 번호와 본문 분리
- 공유한 글 전체가 `calltts://call?...` 링크 → 딥링크와 동일하게 처리(자동 시작)

번호 없이 텍스트만 공유하면 본문 칸에만 넣고, 번호를 입력한 뒤 실행 버튼을 누르게 안내합니다.

### 4-4. (개발용) adb로 딥링크 테스트

```bash
adb shell am start -a android.intent.action.VIEW \
  -d "calltts://call?number=01012345678&text=%EC%95%88%EB%85%95%ED%95%98%EC%84%B8%EC%9A%94&repeat=2&delay=4&mode=speaker&rate=1.0"
```

---

## 5. 3.5mm TRRS 오디오 루프백 연결 팁

### 5-1. 필요한 것

- **3.5mm TRRS(4극) 루프백 케이블/어댑터** — 폰의 이어폰 출력(L/R)을 폰의 마이크 입력(MIC)으로 되돌리는 케이블.
  - 예: "3.5mm 4극 TRRS 루프백 케이블", "3.5mm 헤드폰-마이크 루프백 어댑터 + 3.5mm 메스-메스 케이블" 조합.
  - **3극(TRS) 케이블은 마이크 선이 없어 동작하지 않습니다.** 반드시 **4극(TRRS, CTIA)** 이어야 합니다.
- 갤럭시 A31은 3.5mm 이어폰 단자가 있어 그대로 꽂아 씁니다.

### 5-2. 연결 전 확인 (1분 테스트)

1. 루프백 케이블을 꽂습니다. 상단 알림에 "헤드셋 연결됨"이 뜨는지 확인.
2. 음악 앱으로 노래를 재생하면서 **음성 녹음기 앱**으로 녹음 → 녹음된 소리에 노래가 들리면 **루프백 성공**입니다.
   - 소리가 안 녹음되면: ① 3극 케이블인지 확인 ② 폰이 마이크를 인식하도록 마이크 임피던스가 있는 루프백인지 확인 ③ 단자를 끝까지 꽂았는지 확인.
3. 확인 후 앱의 발화 모드를 **`3.5mm 케이블 모드`** 로 두고 사용합니다(또는 딥링크 `mode=cable`).

### 5-3. 사용 팁

- **통화 전에 케이블을 꽂아 두세요.** 통화 중에 꽂으면 라우팅이 늦게 바뀔 수 있습니다.
- 케이블 모드에서 앱은 **미디어 볼륨(상대에게 나가는 TTS 음량)을 최대로**, **통화 볼륨(상대 목소리가 스피커/이어폰으로 나오는 음량)을 낮게** 자동 조정합니다. 상대의 목소리가 루프백을 타고 상대에게 되돌아가는 되울림(에코)을 줄이기 위해서입니다.
  - 그래도 에코가 크면 통화 중 볼륨 버튼으로 **통화 음량**을 더 낮추세요. (미디어 음량이 아니라 통화 음량입니다.)
- 앱 종료 시 볼륨·라우팅은 원래 상태로 되돌립니다.
- 낭독이 끝나면 통화 종료를 시도하지만 대부분 막히므로, **통화 앱 화면에서 빨간 버튼으로 직접 끊어 주세요.**
- 케이블 모드에서도 상대방의 말은 이어폰 단자로 나오므로, 낭독 중에 상대가 말을 걸면 TTS 소리와 섞여 들어갈 수 있습니다. 필요하면 `delay`를 조금 늘려 상대가 "여보세요"를 말한 뒤 낭독이 시작되도록 하세요.

---

## 6. 문제 해결 (FAQ)

| 증상 | 원인/해결 |
|---|---|
| 로그에 "한국어 TTS 데이터가 없습니다" | 설정 → 일반 → 텍스트 읽어주기(TTS) → 엔진 톱니바퀴 → 언어 → 한국어 설치 |
| "통화 연결을 30초 안에 감지하지 못했습니다" | 유심(USIM) 인식 여부 확인, 비행기 모드 해제, `READ_PHONE_STATE` 권한 허용 확인. 통화 앱 화면이 뜨는지도 확인 |
| 전화가 걸리지 않고 "긴급 전화만 가능합니다" | 유심 미인식 또는 통화 제한 상태 — 유심을 확인하세요 |
| 상대가 아무 소리도 못 듣는다 | 스피커폰 모드에서 볼륨이 너무 작거나 스피커폰이 안 켜진 경우. 통화 화면에서 **스피커** 버튼을 직접 눌러 보세요. 또는 케이블 모드로 전환 |
| 소리가 끊기거나 작게 들린다 | 스피커폰 모드의 한계(노이즈 캔슬링)입니다. 3.5mm 케이블 모드를 쓰세요 |
| 앱이 조용히 사라진다(통화 중) | 배터리 최적화 예외(3-5) 설정 |
| GitHub Actions 빌드 실패 | `.github/workflows/build-apk.yml` 존재 여부와 저장소 루트에 `build.gradle`이 있는지 확인 |
| 낭독 후 통화가 안 끊긴다 | 정상 동작입니다(일반 앱 권한 제한). 통화 앱에서 직접 종료하세요 |

---

## 7. 검증 상태

- 이 프로젝트는 이 작업 환경에 Android SDK/Java/Gradle이 없어 **실제 APK 컴파일은 수행하지 않았습니다.**
- 대신 모든 XML(레이아웃·매니페스트·리소스), Gradle 스크립트, GitHub Actions YAML, Kotlin 소스의 구문·기호·API 사용을 정적으로 검증했습니다.
- 실제 빌드와 설치 검증은 **GitHub Actions(2번 항목)** 에서 자동으로 이루어집니다.
