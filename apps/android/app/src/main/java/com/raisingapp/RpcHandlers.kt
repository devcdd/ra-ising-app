package com.raisingapp

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.core.content.edit
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import com.google.android.play.core.review.ReviewManagerFactory
import org.json.JSONArray
import org.json.JSONObject

private typealias RpcHandler = (page: TabPage, params: JSONObject, reply: Reply) -> Unit

/** docs/bridge.md "RPC method" 표의 구현. 여기 등록한 이름이 그대로 capabilities가 된다. */
class RpcHandlers(private val activity: MainActivity) {
    private val handlers = LinkedHashMap<String, RpcHandler>()
    private val storage = activity.getSharedPreferences("raising.storage", Context.MODE_PRIVATE)
    private val share = ShareHandlers(activity)

    val capabilities: List<String> get() = handlers.keys.toList() + "events.tabFocus"

    init {
        registerSystem()
        registerGeo()
        registerDevice()
        registerOpeners()
        registerStorage()
        registerApp()
        registerMap()
    }

    fun handle(page: TabPage, method: String, params: JSONObject, reply: Reply) {
        val handler = handlers[method] ?: return reply.fail(BridgeError.UNSUPPORTED, "지원하지 않는 method: $method")
        try {
            handler(page, params, reply)
        } catch (error: Throwable) {
            reply.fail(error)
        }
    }

    fun systemInfo(): JSONObject = JSONObject()
        .put("platform", "android")
        .put("appVersion", AppConfig.version)
        .put("build", AppConfig.build)
        .put("systemVersion", Build.VERSION.RELEASE)
        .put("bridgeProtocol", Bridge.PROTOCOL)
        .put("insets", activity.deviceInsets())
        .put("capabilities", JSONArray(capabilities))
        .put("notificationPermission", activity.permissions.status("notification"))

    private fun on(method: String, handler: RpcHandler) {
        handlers[method] = handler
    }

    /** 바로 끝나는 method. 돌려준 값이 result가 되고, 값이 없으면 { ok: true }로 답한다. */
    private fun answer(method: String, block: (page: TabPage, params: JSONObject) -> Any?) = on(method) { page, params, reply ->
        when (val result = block(page, params)) {
            null, Unit -> reply.ok()
            else -> reply.ok(result)
        }
    }

    private fun registerSystem() {
        answer("system.getInfo") { _, _ -> systemInfo() }
        answer("net.getStatus") { _, _ -> activity.network.status() }
        answer("permissions.query") { _, params -> JSONObject().put("status", activity.permissions.status(params.string("name"))) }
        on("permissions.request") { _, params, reply ->
            activity.permissions.request(params.string("name")) { status -> reply.ok(JSONObject().put("status", status)) }
        }
    }

    private fun registerGeo() {
        on("geo.getCurrent") { _, params, reply ->
            activity.geo.getCurrent(Geo.Options(params), { reply.ok(Geo.coords(it)) }, { failure ->
                val code = when (failure.code) {
                    Geo.PERMISSION_DENIED -> BridgeError.PERMISSION_DENIED
                    Geo.TIMEOUT -> BridgeError.TIMEOUT
                    else -> BridgeError.NATIVE
                }
                reply.fail(code, failure.message)
            })
        }
        on("geo.watch") { page, params, reply ->
            val watchId = reply.id
            activity.geo.watch(page, watchId, Geo.Options(params), { location ->
                page.emit(
                    "geo.watch.update",
                    JSONObject().put("watchId", watchId).put("latitude", location.latitude).put("longitude", location.longitude),
                )
            }, {})
            reply.ok(JSONObject().put("watchId", watchId))
        }
        answer("geo.clearWatch") { page, params -> activity.geo.clear(page, params.opt("watchId")?.toString().orEmpty()) }
    }

    private fun registerDevice() {
        answer("haptic.impact") { page, params -> Haptics.impact(page, params.string("style")) }
        answer("haptic.notification") { page, params -> Haptics.notification(page, params.string("type")) }
        answer("haptic.selection") { page, _ -> Haptics.selection(page) }

        answer("clipboard.write") { _, params ->
            activity.getSystemService<ClipboardManager>()?.setPrimaryClip(ClipData.newPlainText(null, params.string("text").orEmpty()))
        }
        answer("clipboard.read") { _, _ ->
            val clip = activity.getSystemService<ClipboardManager>()?.primaryClip
            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(activity)?.toString().orEmpty()
            JSONObject().put("text", text)
        }
    }

    private fun registerOpeners() {
        on("share.open") { _, params, reply -> share.open(params, reply) }
        on("kakao.share") { _, params, reply -> share.kakao(params, reply) }
        on("image.save") { _, params, reply -> share.saveImage(params, reply) }

        answer("openURL") { _, params ->
            val url = params.string("url").orEmpty()
            val scheme = url.toUri().scheme?.lowercase()
            if (scheme == null || scheme in BLOCKED_SCHEMES) throw BridgeError.invalid("허용되지 않은 URL: $url")
            val opened = when (scheme) {
                "intent" -> {
                    UrlRules.openIntentUrl(activity, url)?.let { UrlRules.openExternal(activity, it.toUri()) }
                    true
                }
                "app-settings" -> UrlRules.openSettings(activity, null)
                else -> UrlRules.openExternal(activity, url.toUri())
            }
            if (!opened) throw BridgeError(BridgeError.NATIVE, "openURL 실패: 열 수 있는 앱이 없습니다")
        }
        answer("browser.open") { _, params ->
            val uri = params.string("url").orEmpty().toUri()
            if (uri.scheme?.lowercase() !in setOf("http", "https")) throw BridgeError.invalid("http, https 주소만 열 수 있습니다")
            if (!UrlRules.openInAppBrowser(activity, uri)) throw BridgeError(BridgeError.NATIVE, "브라우저를 열 수 없습니다")
        }
    }

    private fun registerStorage() {
        answer("storage.get") { _, params ->
            JSONObject().put("value", storage.getString(key(params), null) ?: JSONObject.NULL)
        }
        answer("storage.set") { _, params ->
            val value = params.opt("value")?.takeIf { it != JSONObject.NULL }?.toString().orEmpty()
            storage.edit { putString(key(params), value) }
        }
        answer("storage.remove") { _, params -> storage.edit { remove(key(params)) } }
    }

    private fun registerApp() {
        answer("app.openSettings") { _, params ->
            if (!UrlRules.openSettings(activity, params.string("target"))) throw BridgeError(BridgeError.NATIVE, "설정을 열 수 없습니다")
        }
        on("app.requestReview") { _, _, reply ->
            val manager = ReviewManagerFactory.create(activity)
            manager.requestReviewFlow().addOnCompleteListener { request ->
                if (!request.isSuccessful) return@addOnCompleteListener reply.fail(BridgeError.NATIVE, request.exception?.message)
                manager.launchReviewFlow(activity, request.result).addOnCompleteListener { reply.ok() }
            }
        }
        // 앱 아이콘 숫자는 iOS에만 있다.
        answer("app.setBadge") { _, _ -> }
        answer("theme.set") { _, params ->
            val theme = params.string("theme")?.takeIf(ThemeStore::isValid) ?: throw BridgeError.invalid("theme이 올바르지 않습니다")
            ThemeStore.set(activity, theme)
        }
        answer("notification.schedule") { _, params -> Notifications.schedule(activity, params) }
        answer("notification.cancel") { _, params -> Notifications.cancel(activity, params) }
        answer("notification.list") { _, _ -> JSONObject().put("ids", JSONArray(Notifications.list(activity))) }
        answer("tabs.set") { _, params -> activity.applyTabs(params) }
    }

    private fun registerMap() {
        on("map.show") { page, params, reply -> page.map.show(params, reply) }
        answer("map.hide") { page, _ -> page.map.hide() }
        answer("map.sprites") { page, params -> page.map.setSprites(params) }
        answer("map.markers") { page, params -> page.map.setMarkers(params) }
        answer("map.select") { page, params -> page.map.select(params) }
        answer("map.location") { page, params -> page.map.setLocation(params) }
        answer("map.camera") { page, params -> page.map.moveCamera(params) }
    }

    private fun key(params: JSONObject): String =
        params.string("key")?.takeIf { it.isNotEmpty() } ?: throw BridgeError.invalid("key가 없습니다")

    private companion object {
        val BLOCKED_SCHEMES = setOf("javascript", "file", "data", "content")
    }
}
