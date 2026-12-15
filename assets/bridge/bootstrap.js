// 문서가 시작될 때 웹의 스크립트보다 먼저 돈다. iOS와 Android가 같은 파일을 넣는다.
// 앱이 아래 표식을 __RAISING_APP__ 값(JSON)으로 바꿔서 넣는다. 규격은 docs/bridge.md에 있다.
(function () {
  try {
    window.__RAISING_APP__ = /*__APP_JSON__*/ null;
  } catch (e) {}
  if (window.__RAISING_BOOTSTRAPPED__) {
    return;
  }
  window.__RAISING_BOOTSTRAPPED__ = true;

  function post(json) {
    var handlers = window.webkit && window.webkit.messageHandlers;
    if (handlers && handlers.raising) {
      handlers.raising.postMessage(json);
    } else if (window.RaisingNative) {
      window.RaisingNative.postMessage(json);
    }
  }

  // React Native 앱 시절에 배포한 웹은 이 이름으로 보낸다.
  if (!window.ReactNativeWebView) {
    window.ReactNativeWebView = { postMessage: post };
  }

  var seq = 0;
  var oneShot = {};
  var watches = {};

  function toPosition(c) {
    return {
      coords: {
        latitude: c.latitude,
        longitude: c.longitude,
        accuracy: c.accuracy != null ? c.accuracy : 10,
        altitude: null,
        altitudeAccuracy: null,
        heading: null,
        speed: null,
      },
      timestamp: Date.now(),
    };
  }

  function toError(e) {
    e = e || {};
    return {
      code: e.code || 2,
      message: e.message || '위치 정보를 가져올 수 없습니다.',
      PERMISSION_DENIED: 1,
      POSITION_UNAVAILABLE: 2,
      TIMEOUT: 3,
    };
  }

  window.__RAISING_GEO__ = {
    resolve: function (id, c) {
      var cb = oneShot[id];
      delete oneShot[id];
      if (cb && cb.success) cb.success(toPosition(c));
    },
    reject: function (id, e) {
      var cb = oneShot[id];
      delete oneShot[id];
      if (cb && cb.error) cb.error(toError(e));
    },
    update: function (id, c) {
      var cb = watches[id];
      if (cb && cb.success) cb.success(toPosition(c));
    },
    fail: function (id, e) {
      var cb = watches[id];
      if (cb && cb.error) cb.error(toError(e));
    },
  };

  if (navigator.geolocation) {
    navigator.geolocation.getCurrentPosition = function (success, error, options) {
      var id = 'g' + ++seq;
      oneShot[id] = { success: success, error: error };
      post(JSON.stringify({ type: 'GEO_GET_CURRENT', id: id, options: options || {} }));
    };
    navigator.geolocation.watchPosition = function (success, error, options) {
      var id = 'w' + ++seq;
      watches[id] = { success: success, error: error };
      post(JSON.stringify({ type: 'GEO_WATCH', id: id, options: options || {} }));
      return id;
    };
    navigator.geolocation.clearWatch = function (id) {
      delete watches[id];
      post(JSON.stringify({ type: 'GEO_CLEAR_WATCH', id: id }));
    };
  }

  // 웹뷰가 두 손가락 손짓으로 페이지를 확대하면 웹뷰 밑에 깔린 네이티브 지도와 웹 화면의 자리가 어긋난다.
  function lockZoom() {
    var viewport = document.querySelector('meta[name="viewport"]');
    if (viewport && viewport.content.indexOf('user-scalable') < 0) {
      viewport.content += ', maximum-scale=1.0, user-scalable=no';
    }
  }
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', lockZoom);
  else lockZoom();
})();
