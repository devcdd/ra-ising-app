# 라이징 Android

탭마다 WebView를 하나씩 두고 웹(`raising-client`)을 띄우는 Kotlin 앱이다. 웹과 주고받는 규칙은 저장소 루트의 `docs/bridge.md`에 있다.

## 여는 법

Android Studio에서 `apps/android` 폴더를 연다. JDK 17과 Android SDK 36이 필요하다.
`local.properties`는 Android Studio가 만들어 준다. 명령줄만 쓸 때는 직접 만든다.

```properties
sdk.dir=/Users/<이름>/Library/Android/sdk
```

시작 스크립트(`assets/bridge/bootstrap.js`)와 로딩 애니메이션(`assets/loading/loading.json`)은 저장소 루트에 있고, 빌드할 때 Gradle이 앱 assets로 복사한다.

## 빌드

```sh
./gradlew :app:assembleDebug     # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:installDebug      # 연결된 기기나 에뮬레이터에 설치
./gradlew :app:lintDebug
./gradlew :app:bundleRelease     # 서명 키를 넣은 뒤에 쓴다
```

## 웹 주소 바꾸기

`gradle.properties`의 두 값이 빌드 종류별 웹 주소다.

| 속성 | 기본값 | 쓰는 빌드 |
|---|---|---|
| `RAISING_WEB_URL_DEBUG` | `http://10.0.2.2:5173` | debug |
| `RAISING_WEB_URL_RELEASE` | `https://ra-ising.com` | release |

`10.0.2.2`는 에뮬레이터에서 본 개발 PC다. 실기기에서 vite 서버를 보려면 PC의 IP를 넘긴다.

```sh
./gradlew :app:installDebug -PRAISING_WEB_URL_DEBUG=http://192.168.0.10:5173
```

http 평문은 debug 빌드에서만 열린다(`app/src/debug/res/xml/network_security_config.xml`).

## 키

`gradle.properties`에 있고, 둘 다 앱에 그대로 들어가는 공개 값이다.

- `KAKAO_NATIVE_APP_KEY`: 카카오 네이티브 앱 키. `BuildConfig`와 manifest의 `kakao{키}://kakaolink` scheme에 들어간다.
- `NAVER_MAP_CLIENT_ID`: 네이버 지도 키. manifest의 `com.naver.maps.map.NCP_KEY_ID`로 들어간다.

버전은 같은 파일의 `RAISING_VERSION_NAME`과 `RAISING_VERSION_CODE`에서 읽는다.

## 스토어에 내기 전 할 일

- 릴리스 서명 키가 저장소에 없다. 키를 만들거나 받아서 `~/.gradle/gradle.properties`에 아래 네 값을 넣는다. 값이 없으면 release 빌드는 서명 없이 나온다.
  ```properties
  RAISING_RELEASE_STORE_FILE=/절대/경로/release.keystore
  RAISING_RELEASE_STORE_PASSWORD=...
  RAISING_RELEASE_KEY_ALIAS=...
  RAISING_RELEASE_KEY_PASSWORD=...
  ```
- `RAISING_VERSION_CODE`를 올린다. 스토어에 이미 올라간 값보다 커야 한다.
- 네이버 클라우드 콘솔의 지도 애플리케이션에 Android 패키지 `com.raisingapp`을 등록한다. 등록 전에는 지도 인증이 401로 실패해서 네이티브 지도가 뜨지 않는다.
- 카카오 개발자 콘솔에 Android 플랫폼으로 패키지 `com.raisingapp`과 릴리스 키 해시를 등록한다. debug 빌드로 카카오 공유를 확인하려면 `app/debug.keystore`의 키 해시도 등록한다.
- Play Console의 데이터 보안 항목에 위치, 알림, 사진 저장 권한을 쓰는 이유를 적는다.
- 인앱 평가 창(`app.requestReview`)은 Play 스토어로 설치한 빌드에서만 뜬다. 내부 테스트 트랙에서 확인한다.
