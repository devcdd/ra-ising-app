package com.raisingapp

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.net.toUri
import androidx.core.view.isVisible
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.airbnb.lottie.LottieAnimationView
import org.json.JSONObject

/** 탭 하나의 화면. 지도 자리 위에 WebView를 얹고, 그 WebView가 보낸 화면 상태를 기억한다. */
@SuppressLint("ViewConstructor")
class TabPage(val activity: MainActivity, var tab: TabItem) : FrameLayout(activity) {
    val key: String get() = tab.key

    private val mapSlot: FrameLayout
    private val webSlot: FrameLayout
    private val loading: View
    private val loadingAnimation: LottieAnimationView
    private val error: View
    private val errorMessage: TextView

    var webView: RaisingWebView
        private set

    private var nativeMap: NativeMap? = null
    val map: NativeMap get() = nativeMap ?: NativeMap(this, mapSlot).also { nativeMap = it }

    /** 마지막 ROUTE_CHANGED의 activeTab. 아직 받지 못했으면 탭에 속한 화면으로 본다. */
    var activeTab: String? = tab.key
        private set
    var isRootOfTab = true
        private set
    var backCanHandle = false
        private set
    var statusBarStyle: String? = null
        private set
    private var tabBarHiddenByWeb = false

    val hidesTabBar: Boolean get() = activeTab == null || tabBarHiddenByWeb
    var hasError = false
        private set

    private var webReady = false
    private var loadFailed = false
    private var pendingPath: String? = null
    private val pendingEvents = ArrayList<JSONObject>()
    private var lastSafeArea: String? = null
    private var lastOwnUrl: String? = null
    private var bootstrap: ScriptHandler? = null

    init {
        LayoutInflater.from(context).inflate(R.layout.view_tab_page, this, true)
        mapSlot = findViewById(R.id.map_slot)
        webSlot = findViewById(R.id.web_slot)
        loading = findViewById(R.id.loading)
        loadingAnimation = findViewById(R.id.loading_animation)
        error = findViewById(R.id.error)
        errorMessage = findViewById(R.id.error_message)
        findViewById<View>(R.id.error_retry).setOnClickListener { retry() }
        webView = createWebView(AppConfig.url(tab.path))
    }

    fun emit(topic: String, payload: JSONObject? = null) = deliver(Bridge.event(topic, payload))

    /** 문서를 읽는 중이면 다 읽은 뒤에 보낸다. */
    fun emitWhenReady(topic: String, payload: JSONObject? = null) {
        if (webReady) emit(topic, payload) else pendingEvents += Bridge.event(topic, payload)
    }

    fun navigate(path: String) {
        if (webReady) emit("NAVIGATE", JSONObject().put("path", path)) else pendingPath = path
    }

    fun retap() {
        if (!webReady) return
        if (isRootOfTab) emit("scroll.top") else navigate(tab.path)
    }

    fun sendSafeArea(insets: JSONObject) {
        if (!webReady) return
        val text = insets.toString()
        if (text == lastSafeArea) return
        lastSafeArea = text
        emit("SAFE_AREA_INSETS", JSONObject().put("insets", insets))
    }

    fun runScript(script: String) {
        // 로그인하러 간 다른 사이트의 문서에는 앱의 값을 넘기지 않는다.
        if (AppConfig.isOwnPage(webView.url)) webView.evaluateJavascript(script, null)
    }

    /** 여백이 바뀌면 다음 문서부터 새 값이 들어가게 시작 스크립트를 다시 건다. */
    fun refreshBootstrap() {
        val installed = bootstrap ?: return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        installed.remove()
        installBootstrap(webView)
    }

    fun setMapBackdrop(shown: Boolean) {
        webView.setBackgroundColor(if (shown) Color.TRANSPARENT else Color.WHITE)
    }

    fun retryIfFailed() {
        if (hasError) retry()
    }

    fun onLowMemory() = nativeMap?.onLowMemory()

    fun destroy() {
        activity.geo.clearAll(this)
        nativeMap?.destroy()
        webSlot.removeAllViews()
        webView.destroy()
    }

    private fun deliver(envelope: JSONObject) = runScript(Bridge.receiveScript(envelope))

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(url: String): RaisingWebView {
        val view = RaisingWebView(context)
        view.touchTarget = { x, y -> nativeMap?.touchTarget(x, y) }
        view.overScrollMode = OVER_SCROLL_NEVER
        view.isVerticalScrollBarEnabled = false
        view.isHorizontalScrollBarEnabled = false
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            javaScriptCanOpenWindowsAutomatically = true
            allowFileAccess = false
            allowContentAccess = false
            // 기기 글자 크기 설정이 웹 레이아웃을 흩뜨리지 않게 고정한다.
            textZoom = 100
            userAgentString += AppConfig.userAgentSuffix
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(view, true)
        }
        installBootstrap(view)
        installMessagePort(view)
        view.webViewClient = Client()
        view.webChromeClient = Chrome()
        webSlot.addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        view.loadUrl(url)
        return view
    }

    private fun installBootstrap(view: WebView) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            bootstrap = WebViewCompat.addDocumentStartJavaScript(view, activity.bootstrapScript(this), setOf(AppConfig.origin))
        }
    }

    @SuppressLint("JavascriptInterface")
    private fun installMessagePort(view: WebView) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(view, PORT_NAME, setOf(AppConfig.origin)) { source, message, origin, isMainFrame, _ ->
                if (source === webView && isMainFrame && AppConfig.isOwnOrigin(origin)) message.data?.let(::onWebMessage)
            }
        } else {
            view.addJavascriptInterface(LegacyPort(view), PORT_NAME)
        }
    }

    /** addWebMessageListener가 없는 오래된 WebView용. 프레임을 가릴 수 없어서 문서의 출처만 확인한다. */
    private inner class LegacyPort(private val source: WebView) {
        @JavascriptInterface
        fun postMessage(json: String) {
            Bridge.onMain {
                if (source === webView && AppConfig.isOwnPage(source.url)) onWebMessage(json)
            }
        }
    }

    private fun onWebMessage(json: String) {
        val data = runCatching { JSONObject(json) }.getOrNull() ?: return
        val type = data.string("type")
        if (type == "GEO_GET_CURRENT" || type == "GEO_WATCH" || type == "GEO_CLEAR_WATCH") {
            val id = data.opt("id")?.toString() ?: return
            onGeoShim(type, id, data.optJSONObject("options") ?: JSONObject())
            return
        }
        when (data.string("kind")) {
            "rpc.request" -> {
                val id = data.opt("id")?.toString() ?: return
                val method = data.string("method") ?: return
                val source = webView
                val reply = Reply({ if (source === webView) deliver(it) }, id)
                activity.rpc.handle(this, method, data.optJSONObject("params") ?: JSONObject(), reply)
            }
            "event" -> onWebEvent(data.string("topic") ?: return, data.optJSONObject("payload") ?: JSONObject())
        }
    }

    private fun onWebEvent(topic: String, payload: JSONObject) {
        when (topic) {
            "ROUTE_CHANGED" -> {
                activeTab = payload.string("activeTab")
                isRootOfTab = payload.optBoolean("isRootOfTab")
                activity.onRouteChanged(this)
            }
            "SET_TAB_BAR" -> {
                tabBarHiddenByWeb = payload.optBoolean("hidden")
                activity.updateChrome()
            }
            "SWITCH_TAB" -> activity.navigateTab(payload.string("tab") ?: return, payload.string("path") ?: return)
            "SET_STATUS_BAR" -> {
                statusBarStyle = payload.string("style")
                activity.updateChrome()
            }
            "back.state" -> {
                backCanHandle = payload.optBoolean("canHandle")
                activity.updateChrome()
            }
        }
    }

    private fun onGeoShim(type: String, id: String, options: JSONObject) {
        val watchId = "shim:$id"
        when (type) {
            "GEO_GET_CURRENT" -> activity.geo.getCurrent(
                Geo.Options(options),
                { runScript(Bridge.geoScript("resolve", id, Geo.coords(it))) },
                { runScript(Bridge.geoScript("reject", id, it.toJson())) },
            )
            "GEO_WATCH" -> activity.geo.watch(
                this, watchId, Geo.Options(options),
                { runScript(Bridge.geoScript("update", id, Geo.coords(it))) },
                { runScript(Bridge.geoScript("fail", id, it.toJson())) },
            )
            "GEO_CLEAR_WATCH" -> activity.geo.clear(this, watchId)
        }
    }

    /** 새 문서는 앞 문서가 걸어 둔 것을 모른다. 웹이 다시 보낼 때까지 기본값으로 돌린다. */
    private fun resetDocumentState() {
        webReady = false
        backCanHandle = false
        tabBarHiddenByWeb = false
        lastSafeArea = null
        activity.geo.clearAll(this)
        nativeMap?.hide()
    }

    private fun onLoaded(url: String?) {
        loading.isVisible = false
        loadingAnimation.cancelAnimation()
        error.isVisible = false
        hasError = false
        webReady = AppConfig.isOwnPage(url)
        if (!webReady) return
        activity.updateChrome()
        pendingPath?.let { path ->
            pendingPath = null
            val payload = JSONObject().put("path", path)
            emit("NAVIGATE", payload)
            // 웹의 리스너가 늦게 붙는 때가 있어 한 번 더 보낸다. 같은 주소라 두 번 받아도 된다.
            Bridge.postDelayed(NAVIGATE_RESEND_MS) { if (webReady) emit("NAVIGATE", payload) }
        }
        pendingEvents.forEach(::deliver)
        pendingEvents.clear()
    }

    private fun onLoadFailed() {
        loadFailed = true
        webReady = false
        hasError = true
        loading.isVisible = false
        loadingAnimation.cancelAnimation()
        errorMessage.setText(if (activity.network.isConnected) R.string.load_error_page else R.string.load_error_offline)
        error.isVisible = true
    }

    private fun retry() {
        hasError = false
        error.isVisible = false
        showLoading()
        val current = webView.url
        if (current.isNullOrEmpty() || current == "about:blank") webView.loadUrl(AppConfig.url(tab.path)) else webView.reload()
    }

    private fun showLoading() {
        loading.isVisible = true
        loadingAnimation.playAnimation()
    }

    /** 렌더 프로세스가 죽은 WebView는 다시 쓸 수 없어서 새로 만든다. */
    private fun recreateWebView() {
        val dead = webView
        resetDocumentState()
        activeTab = tab.key
        isRootOfTab = true
        statusBarStyle = null
        webSlot.removeView(dead)
        dead.destroy()
        bootstrap = null
        showLoading()
        webView = createWebView(lastOwnUrl ?: AppConfig.url(tab.path))
        activity.updateChrome()
    }

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            UrlRules.shouldOverride(activity, view, request)

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            if (view !== webView) return
            loadFailed = false
            resetDocumentState()
            activity.updateChrome()
            // 문서 시작 스크립트를 못 쓰는 WebView에서만 여기서 넣는다. 페이지 스크립트보다 늦을 수 있다.
            if (bootstrap == null && AppConfig.isOwnPage(url)) view.evaluateJavascript(activity.bootstrapScript(this@TabPage), null)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            if (view === webView && !loadFailed) onLoaded(url)
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (view === webView && request.isForMainFrame) onLoadFailed()
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            // 로그인하러 간 다른 사이트가 낸 오류 화면은 가리지 않는다.
            if (view === webView && request.isForMainFrame && AppConfig.isOwnOrigin(request.url)) onLoadFailed()
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            if (view === webView && AppConfig.isOwnPage(url)) lastOwnUrl = url
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (view === webView) post { recreateWebView() }
            return true
        }
    }

    private inner class Chrome : WebChromeClient() {
        override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<android.net.Uri>>, params: FileChooserParams): Boolean =
            activity.openFileChooser(callback, params)

        // 우리 문서의 위치는 시작 스크립트가 앱으로 돌리므로, 여기까지 오는 것은 다른 사이트의 요청이다.
        override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
            callback.invoke(origin, false, false)
        }
    }

    private companion object {
        const val PORT_NAME = "RaisingNative"
        const val NAVIGATE_RESEND_MS = 250L
    }
}
