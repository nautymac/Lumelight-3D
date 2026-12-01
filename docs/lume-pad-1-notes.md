# Lume Pad 1 (LPD-10W) 조사 노트

조사일 2026-12-01. 목표는 **LP1에서 "Moonlight3D와 같은 범위"로 돌아가는 빌드** — 스트리밍 + 손가락 3개
토글 + half-SBS 3D, 그 이상은 없음(2D→3D 변환·튠 바·틸트 보정 전부 제외). 기기 없이 조사했고,
실기 확인이 필요한 항목은 6절에 모아 두었다.

---

> **상태 (2026-12-01): 구현 완료, 실기 검증 대기.** `leiaLumepad1` 플레이버로 들어갔다(8절). 이
> 저장소에는 LP1 실기가 없어 위빙 정렬·백라이트 거동·성능은 확인하지 못했다 — 기기를 가진 쪽에서
> 7절·8-3절 순서로 확인하면 된다.
>
> 배포: pre-release [`v1.3.3-lumepad1.1`](https://github.com/nautymac/Lumelight-3D/releases/tag/v1.3.3-lumepad1.1)
> (APK + 한/영 사용법). OneDrive 패키지는 `Lumelight-3D_github_release/lumepad1/`.

## 1. 결론

**(기기가 있다면) 가능하다.** CNSDK 경로는 LP1에서 쓸 수 없지만, LP1 시대 부품이 **Leia의 공개 maven 저장소에 인증 없이
남아 있다.** 기기에서 APK를 뜯어낼 필요가 없다(LP2에서 CNSDK 0.8.20을 LeiaTube에서 뽑았던 것과 다르다).

| | Lume Pad 1 | Lume Pad 2 |
|---|---|---|
| 뷰 | 4×4 = 16뷰, **얼굴추적 없음**(고정) | 8뷰 + 90fps 얼굴추적 조향 |
| 위빙 | 고정 패턴 — 앱 셰이더 또는 SDK의 QuadView | CNSDK 전담(머리를 따라가야 함) |
| 백라이트 | `com.leia.android.lights` 프레임워크 라이브러리 | `com.leialoft.display.config` 시스템 앱 |
| SDK 입수 | **공개 maven** (아래 2절) | 기기 추출 또는 라이선스 |

## 2. 왜 CNSDK/Moonlight3D를 그대로 못 쓰는가

- `cnsdk-backup/0.6.200/jniLibs/arm64-v8a/libleiaSDK.so` 문자열에 `com.leialoft.display.config.service.ConfigServiceReadWrite`,
  `...BacklightControlService`, `com.leia.headtrackingservice` — 전부 LP2 세대 시스템 앱이고 LP1엔 없다.
- LP1은 얼굴추적 자체가 없어 `startFaceTracking`/조향이 걸릴 대상이 없다.
- 0.6.200에 `[AndroidDevice] Using the default display config` 폴백이 있지만 그 기본값은 LP2 광학(8뷰)이다.
- LeiaInc/Moonlight3D 쪽에 LP1 경로가 있었던 적이 없다 — `leia-main`/`leia-dev`/`leia-dev-v12` 전체 이력에서
  Leia 관련 커밋은 2023-05-26 "Add optional CNSDK Integration" 이후 네 개뿐이고, README도 "Lume Pad 2 and
  Nubia Pad 3D"로만 적혀 있다.
- 공식 Moonlight3D APK를 LP1에 깔면 **2D Moonlight로 동작**한다(`createSDK` 실패 → 토스트).

## 3. 공개로 입수되는 LP1 부품 — `https://leiainc.jfrog.io/leiainc/gradle-release`

인증이 필요한 `gradle-dev`(Moonlight3D가 쓰는 쪽)와 달리 **`gradle-release`는 인증 없이 열린다**(2026-12-01 확인).

```
com/leia/        leiasdk/ 4.5.3   display/ depthview/ photoformat/ purchase/
com/leiainc/     androidsdk-core/ 1.8.1   androidsdk-photoformat/ 5.3.7
                 camera/ layoutdetection/ leiacamera/ leiaplayerlib/ 0.0.13  vrplayer/ widgets/
```

### 3-1. `com.leia:leiasdk:4.5.3` — 3D 백라이트 전환 (필수)

AAR 55KB, `classes.jar` 하나뿐이고 네이티브 없음 — **기기 프레임워크 라이브러리의 얇은 래퍼**다.

```xml
<!-- AAR 매니페스트가 병합해 주는 것 -->
<uses-library android:name="com.leia.android.lights" android:required="false" />
```

```java
// com.leia.android.lights
LeiaSDK.getDisplayManager(Context)            // Leia 기기가 아니면 null → 기기 판별도 공짜
LeiaDisplayManager
  requestBacklightMode(BacklightMode)         // MODE_2D / MODE_3D
  setBacklightMode(BacklightMode)
  getBacklightMode()
  registerBacklightModeListener(BacklightModeListener)
  getDisplayConfig()
  getPlatformVersion()

DisplayConfig   // 런타임에 기기에서 읽는 값 — 하드코딩할 필요가 없다
  getPanelResolution()  getViewResolution()  getNumViews()      // XyPair
  getDotPitchInMm()     getAlignmentOffset() getSystemDisparity()
  getDisplaySizeInMm()  getViewSharpeningCoefficients() / getViewSharpeningKernel()
```

구현체가 `LeiaDisplayManagerV2Impl` ~ `V5Impl`로 나뉘어 있어 플랫폼 버전별 분기는 SDK가 처리한다.
`ForegroundTester`가 들어 있는 걸 보면 포그라운드 앱만 모드를 바꿀 수 있는 구조로 보인다(실기 확인 필요).

### 3-2. `com.leiainc:androidsdk-core:1.8.1` — 공식 위빙 (선택)

AAR 70KB, 네이티브 라이브러리 없음. 위빙 셰이더가 리소스로 그냥 들어 있다.

```
res/raw/fragment_universal_integer.glsl   ← 인터레이서(uNumViews, uInterlaceMatrix/Vector,
                                             uViewOffset, uViewSkip, uTexVsize, samplerExternalOES)
res/raw/fragment_pass2_act.glsl           ← ACT(크로스토크 보정) 2패스
com/leiainc/androidsdk/core/QuadView      ← FrameLayout, 위빙 담당
  getInputSurfaceTexture(SurfaceTextureReadyCallback, ViewLayout)   // ViewLayout = VIEW_2x2 | VIEW_2x4
  setScaleType(ScaleType) / setBitmap(...) / setQuadBitmap(...)
```

`QuadView.getInputSurfaceTexture(...)` → 받은 SurfaceTexture에 디코더를 물리는 모양이 Moonlight3D의
`InputViewsAsset.createEmptySurfaceForVideo(...)`와 똑같다. 다만 **입력이 half-SBS(2뷰)가 아니라 쿼드
(2×2 = 4뷰)** 다. 공식 샘플([LeiaInc/MediaSdkSamples](https://github.com/LeiaInc/MediaSdkSamples)
`sample-play-sbs-video`)은 그 사이에 `SbsVideoSurfaceRenderer`(`com.leiainc.androidsdk.sbs.video`)를 끼워
SBS를 쿼드로 바꿔 넣는다:

```
QuadView.getInputSurfaceTexture(cb) → SbsVideoSurfaceRenderer(ctx, Surface(quadST), TextureShape.LANDSCAPE)
                                    → 콜백으로 받은 SurfaceTexture에 디코더(ExoPlayer/MediaCodec) 연결
```

**`androidmediasdk`(= `SbsVideoSurfaceRenderer`가 든 쪽)는 공개 저장소에 없다.** 샘플이 쓰던
`com.leiainc:androidmediasdk:0.0.2`는 jcenter 전용이었고 미러 8곳(Maven Central, aliyun public/jcenter,
jitpack, 화웨이 2, 텐센트 2) 전부 404다. LeiaInc의 2024년 샘플도 "Copy Leia Libraries into each project
/libs folder"라고만 적혀 있다. → **SBS→쿼드 변환 한 패스는 직접 써야 한다**(셰이더 열 줄 수준).

### 3-3. 모듈 지도 (아카이브된 LP1 공식 문서 기준)

`docs.leialoft.com/developer/android-media-sdk/advanced/customize-dependencies`(Wayback 2022-05-26)가
LP1 Media SDK를 모듈별로 나열한다. 공개 여부는 2026-12-01 직접 확인:

| 모듈 | 들어 있는 것 | 공개 입수 |
|---|---|---|
| `com.leiainc:androidmediasdk` (번들) | 전체 | ❌ jcenter 전용(미러 8곳 404) |
| `com.leiainc:androidsdk-core` | QuadView, AntiAliasingTextView, 인터레이스·ACT 셰이더 | ✅ jfrog `gradle-release` (1.8.1) |
| `com.leiainc:androidsdk-photoformat` | MultiviewImage(LIF) 디코더·인코더 | ✅ jfrog (5.3.7) |
| `com.leiainc:androidsdk-sbs` | MultiviewSynthesizer, 시차 추정 | ❌ |
| `com.leiainc:androidsdk-sbs-video` | **SbsVideoSurfaceRenderer** (SBS→쿼드) | ❌ |
| `com.leiainc:androidsdk-display` | `com.leiainc.androidsdk.display.LeiaDisplayManager` | ❌ (문서는 core에 있다고 적었지만 core 1.7.22·1.8.1 둘 다 `core` 패키지뿐) |
| `com.leia:leiasdk` | `com.leia.android.lights` 백라이트 래퍼 | ✅ jfrog (4.5.3) |

→ **빠지는 건 SBS→쿼드 변환 한 패스뿐**이고, 그건 셰이더 열몇 줄이다(공개 `leiaplayerlib`의
`res/raw/stereopair_to_2x1.glsl`이 같은 류 — 주석에 `targetAspectRatio = 1.6; // LP1, LP2`).

### 3-4. "기기에 있는 걸 자동으로 쓴다"는 어디까지 되는가

LP2에서 CNSDK 본체를 기기 시스템 앱에서 불러오는 것과 같은 구조를 LP1에서도 **대부분** 쓴다:

- **백라이트 — 이미 기기 것이다.** `com.leia:leiasdk` AAR은 55KB짜리 컴파일용 껍데기이고, 실제 구현은
  기기의 공유 라이브러리 `com.leia.android.lights`(`<uses-library android:required="false"/>`)다. AAR을
  안 넣고 리플렉션(`Class.forName("com.leia.android.lights.LeiaSDK")`)으로 불러도 된다 — 즉 이 부분은
  앱에 아무것도 안 들고 가도 된다.
- **보정값 — 기기에서 읽는다.** `DisplayConfig`로 패널 해상도·뷰 수·정렬 오프셋·시스템 시차·샤프닝
  커널을 런타임 조회. 하드코딩할 것이 없다.
- **위빙 코드 — 앱에 있어야 한다.** LP1에는 LP2의 인터레이싱 서비스 같은 게 없다(그래서 LP1 시대
  SDK는 셰이더를 AAR 안에 넣어 배포했다). 앱이 들고 가는 수밖에 없고, 그 셰이더는 공개
  `androidsdk-core`에 들어 있다. 기기에 설치된 Leia 앱 APK에서 `DexClassLoader`로 클래스를 꺼내 쓰는
  것도 이론상 가능하지만, 공개본이 있으니 할 이유가 없다.
- **기기 판별도 공짜.** `LeiaSDK.getDisplayManager(ctx)`가 null이면 LP1이 아니다. vvb처럼
  "LP1이면 legacy, CNSDK가 뜨면 LP2" 런타임 분기를 넣으면 **한 APK로 LP1·LP2·RedMagic을 다 덮을 수
  있다**(지금 Lumelight는 플레이버로 나눠 둔 상태).

### 3-5. Wayback 조사 결과 (2026-12-01)

- Internet Archive가 부분 장애 상태였다(질의 일부만 응답). 그래도 확인된 것:
- **LP1 공식 문서는 아카이브에 온전히 남아 있다** — `docs.leialoft.com/developer/android-media-sdk/`
  아래 `getting-started`, `display-sbs-images-in-4v`, `play-sbs-videos-in-4v`, `controlling-the-backlight`,
  `multiview-image-and-decoding-pipeline`, `advanced/customize-dependencies` 등(2021-05 ~ 2022-06 스냅샷).
  Android SDK(네이티브) 쪽 `rendering-for-leia`, `updating-the-gl-pipeline`도 목차에 있다.
- **바이너리는 없다.** `dl.bintray.com/leiainc/<모듈>/...`는 서명 붙은 `maven-metadata.xml` 스냅샷만
  크롤됐다(2021-05-01). AAR 파일 자체가 아카이브된 흔적은 없다 → 아카이브로 `androidsdk-sbs-video`를
  받을 길은 사실상 없다.
- 기기 없이 바이너리를 구하는 현실적인 대안은 **APK 미러(APKMirror/APKPure)에서 LP1용 Leia 앱을 받아
  안의 dex·so를 꺼내는 것**이다(LP2 CNSDK를 LeiaTube에서 뽑은 것과 같은 방식). 다만 빠진 모듈이
  셰이더 한 장 수준이라 지금은 할 이유가 적다.

## 4. 검증된 선행사례 — `SupernaviX/vvb` (Virtual Boy 에뮬레이터, Leia 앱스토어 출시작)

LP1과 LP2를 한 앱에서 지원하는 공개 코드다. 우리가 하려는 일의 정확한 선례.

- `app/build.gradle`: `leia` 플레이버(`minSdkVersion 30`), 저장소 `leiainc.jfrog.io/leiainc/gradle-release`,
  의존성 `implementation 'com.leia:leiasdk:4.5.3'` + CNSDK는 `leia-cnsdk/sdk-faceTrackingService-0.7.28.aar` 모듈
- `leia/LeiaAdapter.kt`: 메타데이터로 구현을 골라 `CNSDKLeiaAdapter`(LP2) 또는 `LegacyLeiaAdapter`(LP1)
- `leia/LegacyLeiaAdapter.kt`: LP1은 **백라이트 전환뿐** — `requestBacklightMode(MODE_3D/MODE_2D)` +
  `registerBacklightModeListener`. `getDisplayManager`가 null이면 Leia 기기가 아님
- **위빙은 앱이 직접 한다** — `src/video/renderers/leia.rs`의 프래그먼트 셰이더가 전부다:

```glsl
float view_id = mod(floor(gl_FragCoord.x), 4.0);
if (view_id < 0.5)      { color = texture2D(u_Textures[0], v_TexCoord); }  // 왼눈
else if (view_id < 1.5) { color = texture2D(u_Textures[0], v_TexCoord); }  // 왼눈
else if (view_id < 2.5) { color = texture2D(u_Textures[1], v_TexCoord); }  // 오른눈
else                    { color = texture2D(u_Textures[1], v_TexCoord); }  // 오른눈
```

즉 **화면 x좌표 4픽셀 주기, 2픽셀씩 왼/오른눈.** 보정값(pitch·slant·phase)이 없다 — LP1이 비추적이고
뷰 배치가 축에 정렬돼 있어서다. 참고로 `jakedowns/LeiaLoft_NativeAndroid_SDK`에는 LP1 네이티브 SDK
(`LeiaNativeSDK/lib/*/libleiasdk.so`)와 JNI 샘플이 공개로 올라와 있다(백라이트 제어용, 우리는 Java AAR로 충분).

## 5. 두 가지 구현 경로

| | A. 공식 QuadView | B. 자체 셰이더(vvb 방식) |
|---|---|---|
| 위빙 | `androidsdk-core`의 QuadView + 공식 인터레이서·ACT | 우리 셰이더 한 장(mod 4) |
| 추가 작업 | SBS→2×2 쿼드 변환 패스 자작(비공개 SDK 대체) | 없음 |
| 품질 | ACT(크로스토크 보정) 포함 | 보정 없음 |
| Lumelight 재사용 | 새 뷰 계층 | `glass` 플레이버 구조 그대로(`Stereo3DRenderer`·`GlassLens`·`ownsInterlacing()=false`) |

**권장: B로 먼저 화면을 띄우고**(위험·코드량 최소, 선례 있음), 크로스토크가 거슬리면 A의 ACT 패스만 가져온다.

## 6. Lumelight에 붙이는 방법 (범위를 Moonlight3D 수준으로 고정)

- 새 플레이버 `leiaLumepad1` (`panel` 차원). `LEIA_BUILD=true`, `ownsInterlacing()=false`
- 매니페스트에 `<uses-library android:name="com.leia.android.lights" android:required="false"/>`
- `PanelDriver` 세 번째 구현: `getDisplayManager` → null이면 비Leia, 3D 켤 때 `MODE_3D`, 끌 때/`onPause`에 `MODE_2D`
- **빼는 것**: 2D→3D(MiDaS·LeiaMediaSDK), 3D 튠 바, 틸트 보정·눈높이 각도·거리 스트레치(전부 얼굴추적 전제라
  LP1에서 성립하지 않는다), 밝기 강제(LP1 거동 미확인 → 기본 off)
- 해상도는 하드코딩하지 말고 `DisplayConfig.getViewResolution()`·`getNumViews()`로 결정
- `minSdk`: vvb의 leia 플레이버가 30

## 7. 기기 없이는 못 하는 것 (LP1 연결되면 바로 할 일)

```bash
adb shell getprop | grep -iE "model|leia|device"        # LPD-10W 확인
adb shell pm list packages | grep -iE "leia"            # 시스템 앱·서비스 목록
adb shell pm list libraries | grep -i leia              # com.leia.android.lights 존재 확인
adb shell dumpsys display | grep -i leia                # 패널 설정
adb logcat -v time Leia:V LeiaSDK:V "*:S"               # 백라이트 전환 로그
```

확인해야 할 것: ① 왼/오른 열 순서와 `getAlignmentOffset()` 반영 여부 ② `DisplayConfig` 실측값
③ 3D 모드에서 밝기 거동 ④ SD845 + Android 11에서 1080p60 스트리밍 성능 ⑤ 백라이트 모드가 포그라운드
전용인지 ⑥ 3D에서 눈당 유효 해상도(권장 스트림 해상도 산정).

## 8. 구현 (2026-12-01)

범위는 **Moonlight3D가 하는 것만**이다 — 스트리밍, 손가락 3개 1초 3D 전환, half-SBS. 2D→3D 변환,
3D 튠 바, 틸트 보정·눈높이·거리 보정은 전부 얼굴추적을 전제하므로 들어가지 않았다.

### 8-1. 들어간 파일

```
app/src/leiaLumepad1/java/com/limelight/utils/PanelDriver.java    3D 백라이트 + 패널 정보
app/src/leiaLumepad1/java/com/limelight/utils/LumePad1View.java   위빙 뷰(GLSurfaceView)
app/src/leiaLumepad1/AndroidManifest.xml                          uses-library 한 줄
app/src/leiaLumepad1/res/values/arrays.xml                        옵션 축소(3D 원본 = SBS 하나)
app/src/leiaLumepad1/res/values{,-ko}/strings.xml                 이 패널에 맞는 문구
app/build.gradle                                                  플레이버 + com.leia:leiasdk:4.5.3
build.gradle                                                      Leia 공개 maven 추가
```

공유 코드(`app/src/main`)는 **한 줄도 고치지 않았다.** `StreamContainer`에 이미 "패널이 뷰를 주고
스트림은 그 패널의 서피스로 들어간다"는 경로(`ownsInterlacing()` → `createStreamView()` →
`onPanelSurfaceReady()`)가 있어서 CNSDK 자리에 그대로 들어간다.

### 8-2. 설계 결정

- **`ownsInterlacing()`는 `LeiaSDK.getDisplayManager()`가 null이 아닐 때만 true.** LP1이 아닌 기기에
  이 APK를 깔면 그냥 평범한 Lumelight로 돌아간다(설치·실행은 되고 3D만 없다).
- **위빙 주기는 기기에서 읽는다.** `DisplayConfig.getNumViews().x`(LP1 = 4), 실패하면 4로 둔다.
  패널 해상도·눈당 해상도·도트 피치·정렬 오프셋·시스템 시차도 전부 로그에 찍는다 — 실기에서 제일 먼저
  읽을 값들이다.
- **열 패턴**: 주기 4, 앞 2열 왼눈 / 뒤 2열 오른눈. vvb의 `mod(floor(gl_FragCoord.x), 4.0)`과 같다.
- **좌표는 전부 패널 픽셀.** 창이 패널 안쪽에서 시작하면 뷰 픽셀로 짜면 패턴이 창 오프셋만큼 밀린다.
  `getLocationOnScreen`으로 매 레이아웃마다 위치를 따라간다(glass 쪽 `GlassLens.follow`와 같은 이유).
- **회전**: 패널의 네이티브 해상도(`getPanelResolution()`)와 현재 메트릭을 비교해, 창이 패널에 대해
  90도 돌아가 있으면 열 방향을 창의 y축으로 돌린다. 양 변이 4로 나눠지므로 방향·부호가 틀려도 결과는
  "어느 2열이 왼눈인가"의 차이뿐이고, 그건 아래 두 설정으로 잡는다.
- **조정 손잡이는 기존 설정 두 개를 그대로 쓴다** — 열 정렬(0~3)과 좌우 눈 바꾸기. 스트림 코드가 이미
  `Stereo3DRenderer.interlaceViewOffset`/`interlaceSwapEyes`에 넣어 주므로 뷰가 그걸 읽는다. 그래서
  **재빌드 없이** 기기에서 맞는 조합을 찾을 수 있다. (이 설정들이 보이도록 플레이버는
  `LEIA_BUILD=false`로 뒀다 — 그 플래그는 "패널이 얼굴추적으로 알아서 정렬한다"는 뜻이라 LP1에는 맞지
  않는다.)
- **half-SBS 기하**: 눈당 반쪽을 그림 상자 전체로 늘린다(LP2에서 가른 타일에 `FILL`을 줘야 했던 것과
  같은 이유). 상자는 프레임 비율대로 패널 중앙에 레터박스.
- **3D 끄면** 프레임을 그대로 보여 준다(LP2에서 타일 1×1일 때와 같다).
- **백라이트 수명주기**: 3D 원하고 + SBS 콘텐츠고 + 앱이 앞에 있고 + resume 상태일 때만 `MODE_3D`,
  그 밖에는 `MODE_2D`. 스트림을 나갈 때(`shutdown()`) 반드시 2D로 되돌린다 — 3D로 남겨 두면 다음 앱이
  쪼개진 화면을 물려받는다.
- **밝기**: LP2는 3D에서 창 밝기를 최대로 고정해야 하는데 LP1이 같은지 모른다. `FORCE_MAX_BRIGHTNESS`를
  false로 두고 드라이버가 그 플래그만 따르게 했다(켜면 창 속성으로만 올리므로 알아서 복구된다).
- **EGL 컨텍스트 보존**: 컨텍스트를 잃으면 SurfaceTexture가 새로 생기고 디코더는 옛것을 가리켜 복귀 후
  검은 화면이 된다 → `setPreserveEGLContextOnPause(true)`.

### 8-3. 기기 받은 사람이 확인할 순서

1. `leiaLumepad1` 빌드 설치 (`./gradlew :app:assembleNonRoot_gameLeiaLumepad1Debug`).
2. `adb logcat -v time PanelDriver:V LumePad1View:V "*:S"` — 시작 직후 `Leia platform version`과
   `Panel: views ... per eye ...` 줄이 떠야 한다. 안 뜨면 `getDisplayManager()`가 null이고 3D 경로가
   아예 안 잡힌 것이다.
3. 설정 → 3D 출력 = 나안 3D, 3D 원본 = Side by Side. PC는 SBS로 보낸다.
4. 스트림에서 손가락 3개 1초 → `Backlight 3D` 로그 확인(백라이트가 실제로 바뀌는지).
5. **열 정렬 0→3을 차례로** 바꿔 본다. 하나에서 깊이가 딱 맞는다. 겹쳐 보이면 다 틀린 것이고,
   깊이가 반대면 **좌우 눈 바꾸기**를 켠다.
6. 그래도 안 맞으면: ① 세로/가로를 바꿔 보고(회전 판정) ② 로그의 `view at x,y ... on panel WxH`로
   창 오프셋이 제대로 잡혔는지 ③ `PanelDriver.USE_ALIGNMENT_OFFSET`을 켜서 패널이 보고한 정렬
   오프셋과 비교.
7. 해상도: 로그의 `per eye`(=`getViewResolution()`) 값에 맞춰 스트림 해상도를 정한다. 그보다 크게
   보내면 패널이 못 보여 주는 픽셀에 대역폭을 쓰는 셈이다.
8. 성능(SD845): 1080p60이 버티는지, 프레임 드랍이 있으면 720p60 또는 1080p30.
9. 3D에서 화면이 어두우면 `FORCE_MAX_BRIGHTNESS`를 true로 바꿔 다시 빌드(한 줄).

## 9. 참고

- 공개 maven: `https://leiainc.jfrog.io/leiainc/gradle-release` (`com.leia:leiasdk:4.5.3`, `com.leiainc:androidsdk-core:1.8.1`)
- [SupernaviX/vvb](https://github.com/SupernaviX/vvb) — LP1+LP2 동시 지원 선례
- [LeiaInc/MediaSdkSamples](https://github.com/LeiaInc/MediaSdkSamples) — QuadView·SBS 비디오 샘플
- [jakedowns/LeiaLoft_NativeAndroid_SDK](https://github.com/jakedowns/LeiaLoft_NativeAndroid_SDK) — LP1 네이티브 SDK 공개 사본
- LP2 쪽 비교는 `docs/lume-pad-2-cnsdk-notes.md`
