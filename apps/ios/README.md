# 라이징 iOS 앱

Swift와 UIKit으로 만든 앱이다. 탭마다 `WKWebView`를 하나씩 두고 웹(`raising-client`)을 띄운다. 웹과 주고받는 메시지는 [docs/bridge.md](../../docs/bridge.md)를 따른다.

## 열기

```sh
open apps/ios/Raising.xcodeproj
```

Xcode 16 이상이 필요하다. 의존성은 Swift Package Manager가 처음 열 때 받는다(네이버 지도, 카카오 SDK, Lottie). CocoaPods는 쓰지 않는다.

`Raising` 폴더는 폴더 동기화 그룹이라 파일을 넣거나 지우면 프로젝트에 바로 반영된다. `assets/bridge/bootstrap.js`와 `assets/loading/loading.json`은 Android 앱과 같이 쓰는 파일이라 저장소 루트의 `assets`에서 복사해 온다.

## 웹 주소

| 빌드 | 주소 | 정하는 곳 |
| --- | --- | --- |
| Debug | `http://localhost:5173` | `Config/Debug.xcconfig`의 `RAISING_BASE_URL` |
| Release | `https://ra-ising.com` | `Config/Release.xcconfig`의 `RAISING_BASE_URL` |

Debug 빌드는 `raising-client`에서 `pnpm dev`를 띄워 두어야 화면이 나온다. 실제 기기에서 로컬 웹을 보려면 주소를 Mac의 IP로 바꾼다. 한 번만 바꿔 빌드할 때는 `xcodebuild … RAISING_BASE_URL=https://ra-ising.com`처럼 넘긴다.

xcconfig에서는 `//`가 주석이라 주소를 `http:/$()/localhost:5173`처럼 쓴다. `Info.plist`도 전처리를 거쳐서 값이나 주석에 `//`를 쓰면 뒤가 잘린다.

Debug 빌드만 http 주소를 연다. 로컬 웹(http)에서 뜬 네이버 JavaScript 지도가 http로 받는 파일이 있어서 `NSAllowsArbitraryLoadsInWebContent`도 Debug에만 켜 두었다.

## 키와 버전

`Config/Shared.xcconfig`에 있다.

| 값 | 설명 |
| --- | --- |
| `MARKETING_VERSION`, `CURRENT_PROJECT_VERSION` | 앱 버전과 빌드 번호 |
| `KAKAO_NATIVE_APP_KEY` | 카카오 공유에 쓰는 네이티브 앱 키. URL scheme `kakao<키>`도 이 값으로 만든다 |
| `NAVER_MAP_CLIENT_ID` | 네이버 지도 키. 웹의 `VITE_NAVER_MAP_CLIENT_ID`와 같은 값이다 |

네이버 지도는 네이버 클라우드 플랫폼 콘솔의 Maps 애플리케이션에 iOS Bundle ID `ramenroad.ra-ising-app`을 등록해야 뜬다. 등록하지 않으면 인증에 실패하고, 앱이 웹에 `map.event`의 `error`를 보내서 웹이 JavaScript 지도로 바꾼다.

## 파일

| 파일 | 맡은 일 |
| --- | --- |
| `AppDelegate.swift` | 앱과 씬의 시작, 딥링크, 앱이 앞뒤로 오갈 때의 이벤트 |
| `ScreenSlide.swift` | 웹 화면이 옆으로 밀리는 전환과 왼쪽 끝 손짓 |
| `ShellTabBar.swift` | 탭바, 탭바를 숨기는 규칙, 탭 전환 |
| `TabPage.swift` | 탭 하나의 웹뷰. 메시지 수신, 로딩과 실패 화면, 주소 여는 규칙 |
| `Rpc.swift` | 웹이 부르는 method 처리 |
| `Bridge.swift` | 봉투 형식, 기능 이름 목록, 오류 코드 |
| `NativeMap.swift` | 웹뷰 밑에 까는 네이버 지도 |
| `Geo.swift`, `Services.swift` | 위치, 햅틱, 네트워크 상태, 테마, 로컬 알림 |
| `TabsStore.swift` | 웹이 `tabs.set`으로 바꾼 탭 구성 저장 |
| `AppConfig.swift` | 주소, 버전, 키, 색 |

웹에 새 기능을 열 때는 `Rpc.swift`에 method를 더하고 `Bridge.swift`의 `capabilities`에 이름을 넣는다. 웹은 그 이름이 있을 때만 부른다.

## 시뮬레이터에서 손대지 않고 확인하기

Debug 빌드는 실행 인자로 시작 탭과 한 번 돌릴 JavaScript를 받는다.

```sh
xcrun simctl launch booted ramenroad.ra-ising-app \
  -RaisingDebugTab map \
  -RaisingDebugScript "!function(){ document.title = 'checked' }()"
```

스크립트가 `(`나 `{`로 시작하면 실행 인자가 plist로 읽혀서 전달되지 않는다. `!function(){…}()`처럼 쓴다.

왼쪽 끝 손짓과 120Hz 전환은 시뮬레이터로 확인할 수 없어서 실제 기기에서 본다.
