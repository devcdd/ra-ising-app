# 앱과 웹이 주고받는 메시지

iOS 앱(`apps/ios`)과 Android 앱(`apps/android`)이 웹(`raising-client`)과 주고받는 메시지의 규격이다. 두 앱은 이 문서를 똑같이 구현하고, 웹의 `src/shared/bridge/protocol.ts`가 같은 이름을 쓴다.

화면은 모두 웹이 그린다. 앱은 탭바, 화면이 옆으로 움직이는 것, 지도, 위치와 공유처럼 웹이 못 하는 일만 맡는다. 앱을 다시 내지 않고 웹 배포만으로 고칠 수 있게, 앱은 기능을 넓게 열어 두고 언제 쓸지는 웹이 정한다.

## 웹뷰 구성

- 탭마다 웹뷰를 하나씩 둔다. 탭 key는 `home`, `map`, `community`, `my`이고 첫 주소는 `/`, `/map`, `/community`, `/mypage`다.
- 웹뷰는 그 탭을 처음 고를 때 만든다. 한 번 만든 웹뷰는 탭을 옮겨도 다시 읽지 않아서 화면 스택과 스크롤이 남는다.
- 쿠키와 localStorage는 네 웹뷰가 같이 쓴다.
- 페이지는 두 손가락으로 확대되지 않는다. 시작 스크립트가 viewport에 `maximum-scale=1.0, user-scalable=no`를 더한다. 웹뷰가 페이지를 확대하면 웹뷰 밑에 깐 네이티브 지도와 웹 화면의 자리가 어긋난다.
- 웹뷰는 상태 표시줄 밑과 탭바 밑까지 화면 전체에 깔린다. 위아래 여백은 웹이 `SAFE_AREA_INSETS`로 받은 값으로 직접 잡는다.
- User-Agent 끝에 `RaisingApp/<버전> (ios)` 또는 `RaisingApp/<버전> (android)`가 붙는다. 웹은 `__RAISING_APP__`이 없을 때 이 값으로 앱인지 가린다.
  - iOS는 구글 로그인이 웹뷰를 막지 않게 Safari의 User-Agent를 그대로 쓴다: `Mozilla/5.0 (iPhone; CPU iPhone OS 15_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/15.0 Mobile/15E148 Safari/604.1 RaisingApp/<버전> (ios)`
  - Android는 웹뷰의 기본 User-Agent 뒤에 붙인다.
- 주소는 Debug 빌드에서 로컬 vite 서버, Release 빌드에서 `https://ra-ising.com`이다.

## 메시지가 오가는 길

웹에서 앱으로는 봉투(envelope)를 JSON 문자열로 보낸다.

| 플랫폼 | 웹이 부르는 것 |
| --- | --- |
| iOS | `window.webkit.messageHandlers.raising.postMessage(json)` |
| Android | `window.RaisingNative.postMessage(json)` |

두 앱 모두 `window.ReactNativeWebView.postMessage(json)`도 같은 곳으로 잇는다. React Native 앱 시절에 배포한 웹이 이 이름으로 보내기 때문이다.

앱에서 웹으로는 `window.__RAISING_BRIDGE__ && window.__RAISING_BRIDGE__.receive(<봉투>)`를 실행한다. 봉투는 JSON으로 직렬화해서 넣고, 문자열을 이어 붙여 만들지 않는다.

앱은 메인 프레임이면서 출처가 앱의 웹 주소와 같은 메시지만 받는다. 로그인하러 간 카카오나 구글 페이지, iframe이 보낸 메시지는 버린다.

### 봉투

```ts
// 웹 → 앱. 답을 기다린다
{ v: 1, kind: 'rpc.request', id: string, method: string, params?: object, ts: number }
// 앱 → 웹. id는 요청의 것을 그대로 돌려준다
{ v: 1, kind: 'rpc.response', id: string, ok: boolean, result?: unknown, error?: { code, message? }, ts: number }
// 양쪽 다 보낸다. 답이 없다
{ v: 1, kind: 'event', topic: string, payload?: unknown, ts: number }
```

오류 코드는 `E_UNSUPPORTED`, `E_PERMISSION_DENIED`, `E_TIMEOUT`, `E_CANCELLED`, `E_INVALID_PARAMS`, `E_NATIVE`다. 모르는 method는 `E_UNSUPPORTED`로 답한다.

웹은 답을 8초 기다린다. 권한 창이나 공유 창처럼 사람이 오래 걸릴 수 있는 method는 웹이 `E_TIMEOUT`을 실패로 보지 않는다.

### 위치 셰임

웹 코드가 `navigator.geolocation`을 직접 불러도 되게, 앱이 문서가 시작될 때 이 API를 바꿔 끼운다. 이 메시지는 봉투가 아니다.

| 웹 → 앱 | 앱 → 웹(JS 실행) |
| --- | --- |
| `{ type: 'GEO_GET_CURRENT', id, options }` | `__RAISING_GEO__.resolve(id, {latitude, longitude, accuracy})` 또는 `.reject(id, {code, message})` |
| `{ type: 'GEO_WATCH', id, options }` | `__RAISING_GEO__.update(id, {...})` 또는 `.fail(id, {code, message})` |
| `{ type: 'GEO_CLEAR_WATCH', id }` | 없음 |

`code`는 권한 거부 1, 위치 없음 2, 시간 초과 3이다. 문서 시작 때 넣는 스크립트는 `assets/bridge/bootstrap.js`에 있고 두 앱이 같은 파일을 넣는다.

## 첫인사: `window.__RAISING_APP__`

문서가 시작될 때(웹의 스크립트가 돌기 전에) 넣는다.

```ts
{
  platform: 'ios' | 'android',
  appVersion: string,        // 스토어에 보이는 버전
  build: string,             // 빌드 번호
  shell: 'native',           // React Native 앱에는 이 값이 없다
  bridgeProtocol: 1,
  insets: { top, bottom, left, right },   // 기기의 safe area(CSS px)
  tabBar: { native: true, height: number }, // 탭바 높이. 홈 인디케이터 자리는 뺀 값
  capabilities: string[],
  openURLSchemes: string[],
  tab: 'home' | 'map' | 'community' | 'my' | string,  // 이 웹뷰가 속한 탭
}
```

웹은 `capabilities`에 있는 method만 부른다. method가 아닌 기능도 이 목록에 이름으로 들어간다. 웹은 없는 기능을 예전 방식으로 대신한다.

## 웹이 보내는 이벤트

| topic | payload | 앱이 하는 일 |
| --- | --- | --- |
| `ROUTE_CHANGED` | `{ path, activeTab, isRootOfTab }` | 탭 선택과 탭바를 맞춘다. 아래 "탭바" 참고 |
| `SET_TAB_BAR` | `{ hidden }` | 그 탭을 화면 전체로 덮는 동안 탭바를 숨긴다 |
| `SWITCH_TAB` | `{ tab, path }` | 그 탭으로 옮기고 그 탭의 웹뷰에 `NAVIGATE`를 보낸다 |
| `SET_STATUS_BAR` | `{ style: 'dark-content' \| 'light-content', backgroundColor? }` | 상태 표시줄 글자색을 바꾼다 |
| `SET_SAFE_AREA_MODE` | 아무 값 | 아무 일도 하지 않는다. 예전 웹이 보낸다 |
| `back.state` | `{ canHandle }` | Android의 뒤로 가기를 웹에 넘길지 기억한다 |
| `nav.state` | `{ slideBack }` | iOS에서 왼쪽 끝 손짓을 받을지 정한다. `nav.swipeBack` 기능이 있을 때만 보낸다 |

## 앱이 보내는 이벤트

| topic | payload | 언제 |
| --- | --- | --- |
| `NAVIGATE` | `{ path }` | 탭을 다시 눌렀을 때(그 탭의 첫 주소), `SWITCH_TAB`, 딥링크 |
| `scroll.top` | 없음 | 탭 첫 화면에서 그 탭을 다시 눌렀을 때 |
| `SAFE_AREA_INSETS` | `{ insets: { top, bottom, left, right } }` | 여백이 바뀔 때와 문서를 다 읽었을 때. `left`와 `right`는 0이다 |
| `KEYBOARD` | `{ height, duration }` | 키보드가 올라오고 내려갈 때. `height`는 CSS px, `duration`은 ms |
| `app.lifecycle` | `{ state: 'active' \| 'inactive' \| 'background' }` | 앱 상태가 바뀔 때 |
| `tab.focus` | 없음 | 이 웹뷰의 탭이 보이게 됐을 때. 다른 탭에서 로그인한 것을 웹이 여기서 다시 읽는다 |
| `net.status` | `{ isConnected, type }` | 연결이 바뀔 때. `type`은 `wifi`, `cellular`, `none`, `other` |
| `android.backPress` | 없음 | Android에서 뒤로 가기를 눌렀고 `back.state`가 `canHandle`일 때 |
| `geo.watch.update` | `{ watchId, latitude, longitude }` | `geo.watch`로 건 위치가 바뀔 때 |
| `map.event` | 아래 "네이티브 지도" | 지도가 준비됐거나 움직였거나 마커를 눌렀을 때 |
| `notification.opened` | `{ id, path? }` | 기기 안 알림을 눌러 앱에 들어왔을 때 |

`SAFE_AREA_INSETS`의 `top`은 상태 표시줄 높이다. `bottom`은 그 웹뷰에서 탭바가 보일 때는 탭바가 가리는 높이(홈 인디케이터 포함)이고, 아닐 때는 홈 인디케이터 높이다. 탭바가 보이는지는 그 웹뷰가 마지막으로 보낸 `ROUTE_CHANGED`의 `activeTab`이 있고 `SET_TAB_BAR`가 `hidden`이 아닌지로 정한다.

## 탭바

탭바를 숨기는 규칙은 React Native 앱과 같다. 아래 셋 중 하나라도 맞으면 숨긴다.

1. 지금 탭의 웹뷰가 마지막으로 보낸 `ROUTE_CHANGED`의 `activeTab`이 `null`이다. 상세나 로그인처럼 탭에 속하지 않는 화면이다.
2. 지금 탭이 `map`이다. 지도는 늘 화면 전체를 쓴다.
3. 지금 탭의 웹뷰가 `SET_TAB_BAR`로 `hidden: true`를 보냈다. 이 값은 탭마다 따로 기억한다.

그 밖의 규칙이다.

- `ROUTE_CHANGED`는 지금 보이는 탭의 웹뷰가 보낸 것만 탭 선택에 쓴다. `activeTab`이 지금 탭과 다르면 그 탭으로 옮긴다.
- 지금 탭을 다시 누르면 웹에 넘긴다. 그 웹뷰의 마지막 `isRootOfTab`이 참이면 `scroll.top`을, 아니면 그 탭의 첫 주소로 `NAVIGATE`를 보낸다.
- 다른 탭으로 옮길 때는 햅틱(중간 세기)을 울리고 웹뷰를 다시 읽지 않는다.
- 옮겨 간 탭의 웹뷰가 다른 탭의 화면에 가 있으면(마지막 `activeTab`이 다른 탭이면) 그 탭의 첫 주소로 `NAVIGATE`를 보낸다.
- 아직 만들지 않은 탭으로 `NAVIGATE`를 보낼 때는 그 탭의 첫 주소를 먼저 읽고, 다 읽은 뒤 `NAVIGATE`를 보낸다. 웹의 리스너가 늦게 붙는 때를 대비해 0.25초 뒤 한 번 더 보낸다.
- 고른 탭의 색은 웹의 `--color-orange`와 같은 `#ff5e00`이다.

### 웹이 탭을 바꾸기: `tabs.set`

탭의 이름, 아이콘, 순서, 배지를 웹 배포만으로 바꿀 수 있다. 앱은 받은 값을 저장해 두고 다음 실행 때 웹이 뜨기 전부터 쓴다.

```ts
invoke('tabs.set', {
  tabs: [{
    key: string,            // 탭 key. 처음 보는 key면 path를 여는 웹뷰를 새로 만든다
    title: string,
    path: string,           // "/"로 시작하는 우리 주소
    icon?: { uri: string, width: number, height: number },  // PNG data URL. 알파만 쓰고 색은 앱이 칠한다
    badge?: number,         // 0이면 지운다
  }],
  tint?: string,            // 고른 탭의 색 "#rrggbb"
})
```

`tabs`가 비었거나, 5개를 넘거나, key가 겹치거나, `path`가 이상한 탭이 있으면 `E_INVALID_PARAMS`로 답하고 아무것도 바꾸지 않는다.

## RPC method

| method | params | result |
| --- | --- | --- |
| `system.getInfo` | 없음 | `{ platform, appVersion, build, systemVersion, bridgeProtocol, insets, capabilities, notificationPermission }` |
| `geo.getCurrent` | `{ enableHighAccuracy?, timeout?, maximumAge? }` | `{ latitude, longitude, accuracy }` |
| `geo.watch` | `{ enableHighAccuracy? }` | `{ watchId }`. 그 뒤로 `geo.watch.update`가 온다 |
| `geo.clearWatch` | `{ watchId }` | `{ ok }` |
| `net.getStatus` | 없음 | `{ isConnected, type }` |
| `haptic.impact` | `{ style: 'light' \| 'medium' \| 'heavy' \| 'soft' \| 'rigid' }` | `{ ok }` |
| `haptic.notification` | `{ type: 'success' \| 'warning' \| 'error' }` | `{ ok }` |
| `haptic.selection` | 없음 | `{ ok }` |
| `share.open` | `{ title?, text?, url?, imageUrl? }` | `{ ok, dismissed }` |
| `kakao.share` | `{ title, description?, imageUrl, url, buttonTitle? }` | `{ ok }` |
| `openURL` | `{ url }` | `{ ok }`. `javascript:`, `file:`, `data:`는 `E_INVALID_PARAMS` |
| `browser.open` | `{ url }` | `{ ok }`. 앱 안 브라우저(iOS는 SFSafariViewController, Android는 Custom Tabs)로 연다. http와 https만 |
| `clipboard.write` | `{ text }` | `{ ok }` |
| `clipboard.read` | 없음 | `{ text }` |
| `storage.get` | `{ key }` | `{ value }`. 없으면 `null` |
| `storage.set` | `{ key, value }` | `{ ok }` |
| `storage.remove` | `{ key }` | `{ ok }` |
| `permissions.query` | `{ name: 'location' \| 'notification' }` | `{ status: 'granted' \| 'denied' \| 'prompt' \| 'unavailable' }` |
| `permissions.request` | `{ name }` | 같음. 권한 창을 띄운다 |
| `app.openSettings` | `{ target?: 'app' \| 'notifications' }` | `{ ok }` |
| `app.requestReview` | 없음 | `{ ok }`. 스토어 평가 창을 띄운다. 횟수는 OS가 제한한다 |
| `app.setBadge` | `{ count }` | `{ ok }`. iOS의 앱 아이콘 숫자다. Android는 아무 일도 하지 않고 `{ ok }`로 답한다 |
| `theme.set` | `{ theme: 'system' \| 'light' \| 'dark' }` | `{ ok }`. 상태 표시줄과 탭바 색을 맞추고 저장한다 |
| `image.save` | `{ url }` | `{ ok }`. 사진 보관함에 저장한다 |
| `notification.schedule` | `{ id, title, body?, at, path?, repeats?: 'daily' \| 'weekly' \| 'monthly' \| 'yearly' }` | `{ ok }`. `at`은 ms epoch다. 같은 id면 바꾼다 |
| `notification.cancel` | `{ ids?: string[], all?: boolean }` | `{ ok }` |
| `notification.list` | 없음 | `{ ids: string[] }` |
| `tabs.set` | 위 "탭바" | `{ ok }` |
| `nav.slideIn`, `nav.slideBack` | 없음 | `{ moved }`. iOS만. 아래 "화면이 들어오고 나가는 움직임" |
| `map.show`, `map.hide`, `map.sprites`, `map.markers`, `map.select`, `map.location`, `map.camera` | 아래 "네이티브 지도" | |
| `sheet.handle` | 아래 "지도 시트 손잡이" | `{ ok }`. iOS만 |

method가 아닌 기능 이름이다.

| 이름 | 뜻 |
| --- | --- |
| `nav.swipeBack` | iOS에서 왼쪽 끝 손짓을 앱이 받는다. 웹은 `nav.state`로 켜고 끈다 |
| `events.tabFocus` | `tab.focus` 이벤트를 보낸다 |

푸시 알림(`push.requestPermission`, `push.getToken`)과 사진 고르기(`imagePicker.pick`, `camera.capture`)는 아직 없다. `capabilities`에 넣지 않는다.

## 주소를 여는 규칙

웹뷰의 메인 프레임이 다른 주소로 가려 할 때다.

- `http`, `https`는 어느 사이트든 그 웹뷰 안에서 연다. 카카오, 네이버, 구글, 애플 로그인이 다른 사이트에 다녀오기 때문이다.
- `about`, `blob`, `data`는 그대로 둔다.
- 그 밖의 스킴(`tel`, `mailto`, `kakaotalk`, `nmap` 등)은 OS에 넘긴다. Android는 `intent:` 주소를 풀어서 앱을 열고, 앱이 없으면 `browser_fallback_url`을 웹뷰에서 연다.
- `target="_blank"`와 `window.open`은 새 창을 만들지 않고 같은 웹뷰에서 연다.

### 딥링크

`raisingapp://oauth/<provider>?<query>`로 앱이 열리면 `my` 탭으로 옮기고 그 탭의 웹뷰에 `NAVIGATE`로 `/oauth/<provider>?<query>`를 보낸다. 카카오톡 앱에서 끝난 로그인이 이 주소로 돌아온다.

## 화면이 들어오고 나가는 움직임 (iOS)

WKWebView는 웹이 옮기는 화면을 60Hz로만 그린다. 그래서 화면이 옆으로 들어오고 나가는 움직임은 앱이 그리고, 웹은 움직이는 뷰 안이나 밑의 화면만 바꾼다. 방식은 `thread-of-destiny/docs/app-screen-slide.md`와 같고, 라이징은 탭마다 웹뷰가 따로 있어서 지금 보이는 탭의 웹뷰에 묻는다.

웹이 앱에 보내는 것이다.

| 메시지 | 언제 | 앱이 하는 일 |
| --- | --- | --- |
| `nav.state` 이벤트의 `slideBack` | 화면이 바뀔 때마다 | 왼쪽 끝 손짓을 받을지 정한다 |
| `nav.slideIn` | 새 화면을 쌓은 직후 | 앞 화면을 그림으로 뜨고 웹뷰를 밀어 넣는다. 맡았으면 `{ moved: true }` |
| `nav.slideBack` | 뒤로 가기 버튼을 눌렀을 때 | 지금 화면의 그림을 끝까지 뺀다. 맡았으면 `{ moved: true }` |

앱이 웹에서 부르는 함수다. 모두 Promise로 `boolean`을 돌려준다.

| 함수 | 웹이 하는 일 |
| --- | --- |
| `__RAISING_BRIDGE__.swipeBack('begin')` | 앞 화면을 지금 화면 밑에 깐다. 깔 수 없으면 `false` |
| `__RAISING_BRIDGE__.swipeBack('back')` | 뒤로 가고, 앞 화면을 그린 뒤 답한다 |
| `__RAISING_BRIDGE__.swipeBack('stay')` | 깔았던 앞 화면을 걷고 원래 화면을 그린 뒤 답한다 |
| `__RAISING_BRIDGE__.slideIn()` | 붙잡아 둔 앞 화면을 걷고 새 화면을 그린 뒤 답한다 |

- 앱은 부를 때마다 timeout을 둔다. `begin` 0.3초, `back` 1.2초, `stay` 0.6초, `slideIn` 0.4초다.
- 웹은 `nav.slideIn`의 답이 0.6초 안에 없으면 스스로 새 화면을 보인다.
- 문서가 새로 열리면 앱은 `slideBack`을 끈다. 웹이 다시 `nav.state`를 보낼 때까지는 부를 함수가 없다.
- 화면을 옮기는 동안 받은 탭바 변경은 움직임 없이 바로 반영한다.
- Android는 웹이 CSS로 움직인다. `nav.swipeBack`, `nav.slideIn`, `nav.slideBack`을 `capabilities`에 넣지 않는다.

## 네이티브 지도

지도 화면(`/map`)의 네이버 지도를 네이티브 SDK로 그린다. 매장 상세 안의 작은 지도는 스크롤과 같이 움직여야 해서 웹의 JavaScript 지도를 그대로 쓴다.

- 지도 뷰는 그 탭의 웹뷰 밑에 깔린다. 웹은 지도 칸과 문서 배경을 비워서 지도가 비쳐 보이게 한다.
- 검색창, 버튼, 하단 시트는 웹이 그린다. 웹은 그 자리들을 `blocks`로 알리고, 앱은 지도 칸 안에서 `blocks` 밖을 누른 터치만 지도로 넘긴다.
- 지도가 인증에 실패하거나 뜨지 못하면 `error`를 보내고, 웹은 JavaScript 지도로 돌아간다.
- 지도는 웹뷰마다 하나만 만들고, `map.hide` 뒤에도 없애지 않는다.
- 지도는 돌리거나 기울일 수 없다. 확대 버튼, 축척, 나침반, 현재 위치 버튼은 숨긴다.
- 좌표와 줌은 네이버 지도 JavaScript API v3과 같은 값을 쓴다. 네이티브 SDK는 타일 한 장이 512px이라 같은 범위를 1 작은 줌으로 그리므로, 앱이 받을 때 1을 빼고 돌려줄 때 1을 더한다.
- 지명은 기기 언어와 상관없이 한국어로 보인다. JavaScript 지도와 같게 맞춘 것이다.

### method

모든 길이와 좌표는 웹뷰 기준 CSS px이다.

```ts
// 지도를 보이고 자리와 터치를 맞춘다. 웹은 자리가 바뀔 때마다 다시 부른다.
invoke('map.show', {
  frame: { x, y, width, height },
  blocks: Array<{ x, y, width, height }>,
  interactive: boolean,                 // false면 모든 터치를 웹이 받는다
  camera?: { lat, lng, zoom },          // 지도를 처음 만들 때만 쓴다
  logoMargin?: { left?, bottom? },      // 네이버 로고를 왼쪽 아래에서 띄울 거리
}) // → { ready: boolean, viewport?: Viewport }

invoke('map.hide')                      // → { ok }

// 마커에 쓸 그림을 올린다. 같은 key를 다시 올리면 바꾼다.
invoke('map.sprites', {
  sprites: Array<{
    key: string,
    uri: string,                        // PNG data URL
    width: number, height: number,      // 지도에 그릴 크기
    anchorX: number, anchorY: number,   // 좌표에 맞출 자리. 0에서 1
    captionOffset?: number,             // 그림 아래 끝에서 이름표까지 거리. 음수면 위로
  }>,
}) // → { ok }

// 마커를 통째로 바꾼다. 앱은 id로 견줘서 바뀐 것만 고친다.
invoke('map.markers', {
  markers: Array<{
    id: string, lat: number, lng: number,
    icon: string,                       // sprite key
    selectedIcon?: string,              // 고른 마커일 때의 sprite key
    caption?: string,                   // 마커 밑 이름표
    zIndex?: number,
  }>,
  selectedId?: string | null,
  caption?: { size?: number, color?: string, haloColor?: string },
}) // → { ok }

invoke('map.select', { id: string | null })            // → { ok }
invoke('map.location', { lat?: number, lng?: number }) // 좌표가 없으면 현재 위치 표시를 지운다. → { ok }
invoke('map.camera', { lat, lng, zoom?, animated? })   // animated는 기본 true. → { ok }
```

고른 마커는 `selectedIcon`으로 그리고 다른 마커보다 위에 둔다.

### `map.event`

```ts
type Viewport = {
  center: { latitude, longitude },
  zoom: number,
  bounds: { northEast: { latitude, longitude }, southWest: { latitude, longitude } },
}

{ event: 'ready', viewport }             // 지도가 떴다
{ event: 'idle', viewport, byUser }      // 카메라가 멈췄다. byUser는 사람이 손으로 옮겼는지
{ event: 'markerTap', id }               // iOS는 이 이벤트를 보내기 전에 그 마커를 고른 그림으로 바꿔 둔다
{ event: 'tap' }                         // 마커가 아닌 곳을 눌렀다
{ event: 'error', message }
```

### 준비할 것

네이버 클라우드 플랫폼 콘솔의 Maps 애플리케이션에 iOS 번들 ID `ramenroad.ra-ising-app`과 Android 패키지 이름 `com.raisingapp`을 등록해야 한다. 키는 웹의 `VITE_NAVER_MAP_CLIENT_ID`와 같은 것을 쓴다.

## 지도 시트 손잡이 (iOS)

지도 화면의 하단 시트를 손잡이로 끄는 움직임은 iOS 앱이 그린다. WKWebView가 손가락을 따라 옮기는 웹 화면을 60Hz로만 그려서다.
앱은 끄는 동안 시트를 그림으로 떠서 120Hz로 옮기고, 웹은 시트를 숨겨 뒀다가 앱이 놓은 높이로 다시 그린다.

웹은 시트가 멈춰 있을 때마다 손잡이 자리를 알린다. 시트가 움직이는 중이거나 지도 화면이 다른 화면에 가려지면 `handle: null`을 보낸다.

```ts
invoke('sheet.handle', {
  handle: { x, y, width, height } | null,  // 손잡이 자리
  top: number, bottom: number,             // 시트의 위아래 끝
  radius: number,                          // 시트 윗모서리 반지름
  detents: number[],                       // 시트가 멈출 높이(px). 오름차순
}) // → { ok }
```

- 앱은 손잡이와 그 위 16pt 안에서 시작한 세로 끌기만 가로챈다. 다른 터치는 웹과 지도로 그대로 간다.
- 끄기 시작할 때 웹이 시트를 상한 높이로 펼치면 앱이 그 모습을 그림으로 뜬다. 그래서 위로 늘릴 때 드러나는 리스트도 그림에 담겨 있다. 펼치는 순간은 앱이 시트 위쪽 화면을 그림으로 덮어 가린다.
- 그림을 다 뜨기 전에 아래로 끌면 그 짧은 동안 펼친 시트가 비쳐 보일 수 있다. 상한 높이 그림 밑은 시트 바탕색으로 채운다.
- 가장 낮은 높이와 가장 높은 높이를 넘겨 끌면 저항이 걸린다. 손을 떼면 그 속도로 160ms 더 간 자리에서 가장 가까운 높이로 스프링을 타고 간다. 처음과 다른 높이에 멈추면 가벼운 햅틱을 울린다.

앱이 웹에서 부르는 함수다. 모두 Promise로 `boolean`을 돌려준다.

| 함수 | 웹이 하는 일 | timeout |
| --- | --- | --- |
| `__RAISING_BRIDGE__.sheetDrag('begin', { x, y, expand })` | 그 자리가 손잡이인지 본다. 모달 등이 덮고 있거나 시트가 움직이는 중이면 `false`. `expand`면 시트를 상한 높이로 펼쳐 두고, 없으면 바로 숨긴다 | 0.3초 |
| `__RAISING_BRIDGE__.sheetDrag('hide')` | 시트를 숨긴다. 앱은 펼친 모습을 뜬 뒤에 부른다 | 0.3초 |
| `__RAISING_BRIDGE__.sheetDrag('end', { height })` | 숨긴 채로 `height`에 가장 가까운 높이로 시트를 다시 그린다 | 0.6초 |
| `__RAISING_BRIDGE__.sheetDrag('show')` | 시트를 다시 보인다. 앱은 그 답을 받고 그림을 걷는다 | 0.4초 |

- 앱은 `begin`이 `false`이거나 늦어도 `show`를 부른다.
- 웹은 시트를 `opacity`로 숨긴다. `visibility`로 숨기면 다시 보일 때 WebKit이 시트를 처음부터 그려서 한 순간 하얗게 빈다.
- `expand`는 빌드 4 다음 앱부터 보낸다. 빌드 4 앱은 `begin`에서 바로 숨기는 옛 방식을 쓴다.
- 웹은 `end` 뒤 1.2초 안에 `show`가 오지 않으면 스스로 시트를 보인다.
- Android WebView는 웹이 그리는 움직임도 120Hz로 돌아서 웹이 직접 끈다. `sheet.handle`을 `capabilities`에 넣지 않는다.

## 플랫폼마다 다른 점

| 항목 | iOS | Android |
| --- | --- | --- |
| 화면 전환 | 앱이 그린다(`nav.*`) | 웹의 CSS 전환. `nav.*`는 `capabilities`에 없다 |
| 지도 시트 손잡이 끌기 | 앱이 그린다(`sheet.handle`) | 웹이 끈다. `sheet.handle`은 `capabilities`에 없다 |
| 뒤로 가기 | 왼쪽 끝 손짓. 웹이 `nav.state`로 허용한다 | 시스템 뒤로 가기 키. 웹이 `back.state`의 `canHandle`을 올린 동안만 `android.backPress`로 넘긴다 |
| `KEYBOARD`의 `duration` | 키보드 애니메이션 시간 | 항상 0. WebView 높이가 키보드만큼 바로 줄어든다 |
| `openURLSchemes` | iOS에서 여는 scheme 목록 | Android용 목록(`intent`, `market` 포함) |
| `SET_STATUS_BAR`의 `backgroundColor` | 쓰지 않는다 | 쓰지 않는다. 글자색만 바꾼다 |
| 지도 `logoMargin`을 뺀 `map.show` | 앞서 받은 값을 유지 | 앞서 받은 값을 유지 |

두 앱 모두 테마 기본값은 `light`다. `notification.opened`는 지금 보이는 탭의 웹뷰가 받는다. 웹 문서가 새로 시작되면 앱은 그 웹뷰의 `back.state`, `SET_TAB_BAR`, 위치 watch, 지도 표시를 처음 상태로 돌린다.
