package com.raisingapp

import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.Insets
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import com.google.android.material.bottomnavigation.BottomNavigationView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/** 탭바와 탭별 화면을 들고, 어느 탭이 보이는지와 탭바를 숨길지를 정한다(docs/bridge.md "웹뷰 구성", "탭바"). */
class MainActivity : AppCompatActivity() {
    lateinit var permissions: Permissions
        private set
    lateinit var geo: Geo
        private set
    lateinit var network: NetworkMonitor
        private set
    lateinit var rpc: RpcHandlers
        private set

    private lateinit var tabsStore: TabsStore
    private lateinit var config: TabsConfig
    private lateinit var tabBar: TabBar
    private lateinit var tabBarView: BottomNavigationView
    private lateinit var pagesView: FrameLayout
    private lateinit var bootstrapTemplate: String

    private val pages = LinkedHashMap<String, TabPage>()
    private lateinit var currentKey: String
    private val currentPage: TabPage? get() = pages[currentKey]

    private var bars = Insets.NONE
    private var keyboardHeight = 0

    /** 여백을 처음 받아야 첫 문서에 넣을 값이 생겨서, 그 전에는 화면을 만들지 않는다. */
    private var started = false
    private var launchIntent: Intent? = null
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null

    private val fileChooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        val picked = data?.clipData?.let { clip -> Array(clip.itemCount) { clip.getItemAt(it).uri } }
            ?: WebChromeClient.FileChooserParams.parseResult(result.resultCode, data)
        fileChooserCallback?.onReceiveValue(picked)
        fileChooserCallback = null
    }

    /** 웹이 뒤로 갈 화면이 있다고 한 동안에만 켠다. 꺼져 있으면 시스템이 앱을 뒤로 보낸다. */
    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            currentPage?.emit("android.backPress")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        pagesView = findViewById(R.id.pages)
        tabBarView = findViewById(R.id.tab_bar)
        bootstrapTemplate = assets.open("bootstrap.js").bufferedReader().use { it.readText() }
        check(APP_JSON_MARKER in bootstrapTemplate) { "bootstrap.js에 $APP_JSON_MARKER 표식이 없습니다" }

        permissions = Permissions(this)
        geo = Geo(this)
        network = NetworkMonitor(this) { status ->
            emitAll("net.status", status)
            if (status.optBoolean("isConnected")) pages.values.forEach(TabPage::retryIfFailed)
        }
        rpc = RpcHandlers(this)
        tabsStore = TabsStore(this)
        config = tabsStore.load()
        currentKey = config.tabs.first().key
        tabBar = TabBar(tabBarView, ::onTabTapped) { key -> pages[key]?.retap() }
        tabBar.render(config, currentKey)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { _, insets ->
            onInsets(insets)
            // WebView가 여백을 직접 받으면 env(safe-area-inset-*)와 키보드 높이를 스스로 한 번 더 뺀다.
            WindowInsetsCompat.CONSUMED
        }
        tabBarView.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (started && bottom - top != oldBottom - oldTop) updateChrome()
        }
        onBackPressedDispatcher.addCallback(this, backCallback)
        network.start()

        if (savedInstanceState == null) {
            launchIntent = intent
            if (!permissions.isGranted(Permissions.LOCATION)) permissions.request(Permissions.LOCATION) {}
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (started) handleIntent(intent) else launchIntent = intent
    }

    override fun onStart() {
        super.onStart()
        geo.onStart()
    }

    override fun onResume() {
        super.onResume()
        emitAll("app.lifecycle", JSONObject().put("state", "active"))
        pages.values.forEach(TabPage::retryIfFailed)
    }

    override fun onPause() {
        emitAll("app.lifecycle", JSONObject().put("state", "inactive"))
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onStop() {
        emitAll("app.lifecycle", JSONObject().put("state", "background"))
        geo.onStop()
        super.onStop()
    }

    override fun onDestroy() {
        network.stop()
        pages.values.forEach(TabPage::destroy)
        pages.clear()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        pages.values.forEach(TabPage::onLowMemory)
    }

    /** theme.set으로 밝기가 바뀌면 Activity를 다시 만들지 않고 여기로 온다. 다시 만들면 WebView의 화면 스택이 사라진다. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        tabBar.applyColors()
        updateChrome()
    }

    fun onRouteChanged(page: TabPage) {
        val target = page.activeTab
        if (page.key == currentKey && target != null && target != currentKey && config.find(target) != null) {
            selectTab(target)
        } else {
            updateChrome()
        }
    }

    /** 그 탭으로 옮기고 그 탭의 WebView를 path로 보낸다. SWITCH_TAB과 딥링크가 쓴다. */
    fun navigateTab(key: String, path: String) {
        if (config.find(key) == null || !AppConfig.isPath(path)) return
        selectTab(key, fixRoute = false)
        pages[key]?.navigate(path)
    }

    fun openDeepLink(uri: Uri): Boolean {
        val match = OAUTH_DEEP_LINK.find(uri.toString()) ?: return false
        val key = if (config.find("my") != null) "my" else currentKey
        navigateTab(key, "/oauth/${match.groupValues[1]}${match.groupValues[2]}")
        return true
    }

    fun applyTabs(params: JSONObject) {
        config = tabsStore.save(params)
        pages.keys.filter { config.find(it) == null }.forEach { key ->
            pages.remove(key)?.let { page ->
                pagesView.removeView(page)
                page.destroy()
            }
        }
        pages.values.forEach { page -> config.find(page.key)?.let { page.tab = it } }
        if (config.find(currentKey) == null) currentKey = config.tabs.first().key
        tabBar.render(config, currentKey)
        selectTab(currentKey)
    }

    fun openFileChooser(callback: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams): Boolean {
        fileChooserCallback?.onReceiveValue(null)
        fileChooserCallback = callback
        val intent = params.createIntent()
        if (params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        return runCatching { fileChooser.launch(intent) }.onFailure {
            fileChooserCallback = null
        }.isSuccess
    }

    fun bootstrapScript(page: TabPage): String {
        val app = JSONObject()
            .put("platform", "android")
            .put("appVersion", AppConfig.version)
            .put("build", AppConfig.build)
            .put("shell", "native")
            .put("bridgeProtocol", Bridge.PROTOCOL)
            .put("insets", deviceInsets())
            .put("tabBar", JSONObject().put("native", true).put("height", dp(tabBarContentHeight())))
            .put("capabilities", JSONArray(rpc.capabilities))
            .put("openURLSchemes", JSONArray(AppConfig.openUrlSchemes))
            .put("tab", page.key)
        return bootstrapTemplate.replace(APP_JSON_MARKER, Bridge.js(app))
    }

    fun deviceInsets(): JSONObject = JSONObject()
        .put("top", dp(bars.top)).put("bottom", dp(bars.bottom)).put("left", dp(bars.left)).put("right", dp(bars.right))

    /** 탭바, 뒤로 가기, 상태 표시줄, 웹에 알려 줄 여백을 지금 상태에 맞춘다. */
    fun updateChrome() {
        if (!started) return
        val page = currentPage
        val hidden = keyboardHeight > 0 || currentKey == MAP_TAB || page?.hidesTabBar == true
        // GONE으로 두면 높이를 다시 재지 않아서, 여백 계산에 쓸 높이가 남게 INVISIBLE로 숨긴다.
        tabBarView.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        backCallback.isEnabled = page?.backCanHandle == true
        applySystemBars(page?.statusBarStyle)
        pages.values.forEach { it.sendSafeArea(safeArea(it)) }
    }

    private fun onTabTapped(key: String) {
        Haptics.impact(tabBarView, "medium")
        selectTab(key)
    }

    private fun selectTab(key: String, fixRoute: Boolean = true) {
        val tab = config.find(key) ?: return
        val moved = key != currentKey
        currentKey = key
        val existing = pages[key]
        val page = existing ?: TabPage(this, tab).also {
            pages[key] = it
            pagesView.addView(it, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        pages.values.forEach { it.isVisible = it === page }
        tabBar.select(key)
        if (existing != null && moved) {
            page.emit("tab.focus")
            // 이 탭의 WebView가 다른 탭의 화면에 가 있으면 제 탭의 첫 화면으로 돌려보낸다.
            val shown = page.activeTab
            if (fixRoute && shown != null && shown != key) page.navigate(tab.path)
        }
        updateChrome()
    }

    private fun onInsets(insets: WindowInsetsCompat) {
        val newBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        val newKeyboard = if (insets.isVisible(WindowInsetsCompat.Type.ime())) ime.bottom else 0

        val barsChanged = newBars != bars
        bars = newBars
        tabBarView.updatePadding(bottom = bars.bottom)

        if (newKeyboard != keyboardHeight) {
            keyboardHeight = newKeyboard
            // edge-to-edge에서는 adjustResize가 창을 줄여 주지 않아서 키보드 높이만큼 직접 줄인다.
            pagesView.updatePadding(bottom = keyboardHeight)
            emitAll("KEYBOARD", JSONObject().put("height", dp(keyboardHeight)).put("duration", 0))
        }

        if (!started) {
            // 탭바 높이가 잡힌 뒤에 첫 화면을 만든다.
            tabBarView.post(::start)
        } else {
            if (barsChanged) pages.values.forEach(TabPage::refreshBootstrap)
            updateChrome()
        }
    }

    private fun start() {
        if (started || isDestroyed) return
        started = true
        selectTab(currentKey)
        launchIntent?.let(::handleIntent)
        launchIntent = null
    }

    private fun handleIntent(intent: Intent) {
        if (intent.action == Notifications.ACTION_OPENED) {
            val id = intent.getStringExtra(Notifications.EXTRA_ID) ?: return
            val payload = JSONObject().put("id", id).putOpt("path", intent.getStringExtra(Notifications.EXTRA_PATH))
            currentPage?.emitWhenReady("notification.opened", payload)
            return
        }
        intent.data?.let(::openDeepLink)
    }

    private fun emitAll(topic: String, payload: JSONObject) {
        pages.values.forEach { it.emit(topic, payload) }
    }

    /** SAFE_AREA_INSETS로 보낼 값. bottom은 그 WebView에서 탭바가 보일 때만 탭바가 가리는 높이다. */
    private fun safeArea(page: TabPage): JSONObject {
        val bottom = if (page.hidesTabBar) bars.bottom else tabBarContentHeight() + bars.bottom
        return JSONObject().put("top", dp(bars.top)).put("bottom", dp(bottom)).put("left", 0).put("right", 0)
    }

    /** 시스템 내비게이션 바 자리를 뺀 탭바 높이(px). */
    private fun tabBarContentHeight(): Int =
        if (tabBarView.height > 0) tabBarView.height - tabBarView.paddingBottom else resources.getDimensionPixelSize(R.dimen.tab_bar_height)

    private fun applySystemBars(statusBarStyle: String?) {
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = when (statusBarStyle) {
            "dark-content" -> true
            "light-content" -> false
            else -> !night
        }
        controller.isAppearanceLightNavigationBars = !night
    }

    private fun dp(px: Int): Double = (px / resources.displayMetrics.density * 100).roundToInt() / 100.0

    private companion object {
        const val MAP_TAB = "map"
        const val APP_JSON_MARKER = "/*__APP_JSON__*/ null"
        val OAUTH_DEEP_LINK = Regex("^raisingapp://oauth/([^/?#]+)(\\?[^#]*)?", RegexOption.IGNORE_CASE)
    }
}
