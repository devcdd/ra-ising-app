package com.raisingapp

import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.naver.maps.geometry.LatLng
import com.naver.maps.map.CameraAnimation
import com.naver.maps.map.CameraPosition
import com.naver.maps.map.CameraUpdate
import com.naver.maps.map.MapView
import com.naver.maps.map.NaverMap
import com.naver.maps.map.NaverMapOptions
import com.naver.maps.map.NaverMapSdk
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.Locale

/** 탭 화면의 WebView 밑에 까는 네이버 지도(docs/bridge.md "네이티브 지도"). 탭마다 하나만 만들고 숨겨도 없애지 않는다. */
class NativeMap(private val page: TabPage, private val slot: FrameLayout) : DefaultLifecycleObserver {
    private val density = page.resources.displayMetrics.density
    private val markers = MapMarkers(density) { id -> emit("markerTap") { put("id", id) } }

    private var mapView: MapView? = null
    private var naverMap: NaverMap? = null
    private var ready = false
    private var shown = false
    private var interactive = false
    private var frame = RectF()
    private var blocks = emptyList<RectF>()
    private var location: LatLng? = null
    private var pendingCamera: CameraUpdate? = null
    private var logoMargin: JSONObject? = null
    private var lastMoveReason = CameraUpdate.REASON_DEVELOPER

    fun show(params: JSONObject, reply: Reply) {
        val failure = Auth.failure
        if (failure != null) {
            emitError(failure)
            return reply.ok(JSONObject().put("ready", false))
        }
        frame = rect(params.optJSONObject("frame"))?.takeIf { !it.isEmpty } ?: throw BridgeError.invalid("frame이 올바르지 않습니다")
        val rawBlocks = params.optJSONArray("blocks")
        blocks = (0 until (rawBlocks?.length() ?: 0)).mapNotNull { rect(rawBlocks?.optJSONObject(it)) }
        interactive = params.optBoolean("interactive", true)

        slot.layoutParams = FrameLayout.LayoutParams(frame.width().toInt(), frame.height().toInt()).apply {
            leftMargin = frame.left.toInt()
            topMargin = frame.top.toInt()
        }
        if (mapView == null && !create(params.optJSONObject("camera"))) return reply.ok(JSONObject().put("ready", false))
        params.optJSONObject("logoMargin")?.let { margin ->
            logoMargin = margin
            naverMap?.let(::applyLogoMargin)
        }

        shown = true
        slot.isVisible = true
        page.setMapBackdrop(true)
        val map = naverMap
        reply.ok(JSONObject().put("ready", ready).apply { if (ready && map != null) put("viewport", viewport(map)) })
    }

    fun hide() {
        if (!shown) return
        shown = false
        slot.isVisible = false
        page.setMapBackdrop(false)
    }

    fun setSprites(params: JSONObject) = markers.setSprites(params)

    fun setMarkers(params: JSONObject) = markers.setMarkers(params)

    fun select(params: JSONObject) = markers.select(params.string("id"))

    fun setLocation(params: JSONObject) {
        val lat = params.number("lat")
        val lng = params.number("lng")
        location = if (lat != null && lng != null) LatLng(lat, lng) else null
        naverMap?.let(::applyLocation)
    }

    fun moveCamera(params: JSONObject) {
        val lat = params.number("lat") ?: throw BridgeError.invalid("lat이 없습니다")
        val lng = params.number("lng") ?: throw BridgeError.invalid("lng가 없습니다")
        val zoom = params.number("zoom")
        val target = LatLng(lat, lng)
        var update = if (zoom != null) CameraUpdate.scrollAndZoomTo(target, zoom - WEB_ZOOM_OFFSET) else CameraUpdate.scrollTo(target)
        if (params.optBoolean("animated", true)) update = update.animate(CameraAnimation.Easing)
        naverMap?.moveCamera(update) ?: run { pendingCamera = update }
    }

    /** 이 자리(WebView 기준 px)를 누른 손짓을 지도가 받아야 하면 지도 뷰를 돌려준다. */
    fun touchTarget(x: Float, y: Float): View? {
        if (!shown || !interactive || !ready) return null
        if (!frame.contains(x, y) || blocks.any { it.contains(x, y) }) return null
        return mapView
    }

    fun onLowMemory() {
        mapView?.onLowMemory()
    }

    fun destroy() {
        hide()
        markers.clear()
        val view = mapView ?: return
        mapView = null
        naverMap = null
        val lifecycle = page.activity.lifecycle
        lifecycle.removeObserver(this)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view.onPause()
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) view.onStop()
        view.onDestroy()
        slot.removeView(view)
    }

    override fun onCreate(owner: LifecycleOwner) {
        mapView?.onCreate(null)
    }

    override fun onStart(owner: LifecycleOwner) {
        mapView?.onStart()
    }

    override fun onResume(owner: LifecycleOwner) {
        mapView?.onResume()
    }

    override fun onPause(owner: LifecycleOwner) {
        mapView?.onPause()
    }

    override fun onStop(owner: LifecycleOwner) {
        mapView?.onStop()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        mapView?.onDestroy()
        mapView = null
    }

    private fun create(camera: JSONObject?): Boolean {
        Auth.watch(this)
        val options = NaverMapOptions()
            .rotateGesturesEnabled(false)
            .tiltGesturesEnabled(false)
            .zoomControlEnabled(false)
            .scaleBarEnabled(false)
            .compassEnabled(false)
            .locationButtonEnabled(false)
            .indoorLevelPickerEnabled(false)
            .logoGravity(Gravity.BOTTOM or Gravity.START)
            // JavaScript 지도가 기기 언어와 상관없이 한국어라서 맞춘다.
            .locale(Locale.KOREA)
            // SurfaceView는 탭을 옮겨 올 때마다 표면을 새로 만들어 깜빡인다. WebView 밑에 깔기에도 TextureView가 안전하다.
            .useTextureView(true)
        val lat = camera?.number("lat")
        val lng = camera?.number("lng")
        if (lat != null && lng != null) {
            val zoom = camera.number("zoom")?.minus(WEB_ZOOM_OFFSET) ?: NaverMap.DEFAULT_CAMERA_POSITION.zoom
            options.camera(CameraPosition(LatLng(lat, lng), zoom))
        }

        val view = try {
            MapView(page.context, options)
        } catch (error: Throwable) {
            fail(error.message ?: error.toString())
            return false
        }
        slot.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        mapView = view
        // Activity가 이미 지나온 onCreate, onStart, onResume을 여기서 따라잡는다.
        page.activity.lifecycle.addObserver(this)
        view.getMapAsync(::onMapReady)
        return true
    }

    private fun onMapReady(map: NaverMap) {
        val view = mapView ?: return
        naverMap = map
        applyLogoMargin(map)
        applyLocation(map)
        markers.attach(map)
        pendingCamera?.let(map::moveCamera)
        pendingCamera = null

        map.addOnCameraChangeListener { reason, _ -> lastMoveReason = reason }
        map.addOnCameraIdleListener {
            if (!ready) return@addOnCameraIdleListener
            val byUser = lastMoveReason == CameraUpdate.REASON_GESTURE
            lastMoveReason = CameraUpdate.REASON_DEVELOPER
            emit("idle") { put("viewport", viewport(map)).put("byUser", byUser) }
        }
        map.setOnMapClickListener { _, _ -> emit("tap") }

        // 크기가 잡히기 전에는 bounds가 비어 있어서, 자리를 잡은 뒤에 준비됐다고 알린다.
        view.doOnLayout {
            if (Auth.failure != null) return@doOnLayout
            ready = true
            emit("ready") { put("viewport", viewport(map)) }
        }
    }

    private fun applyLogoMargin(map: NaverMap) {
        val left = ((logoMargin?.number("left") ?: 0.0) * density).toInt()
        val bottom = ((logoMargin?.number("bottom") ?: 0.0) * density).toInt()
        map.uiSettings.setLogoMargin(left, 0, 0, bottom)
    }

    private fun applyLocation(map: NaverMap) {
        val overlay = map.locationOverlay
        location?.let { overlay.position = it }
        overlay.isVisible = location != null
    }

    private fun viewport(map: NaverMap): JSONObject {
        val camera = map.cameraPosition
        val bounds = map.contentBounds
        return JSONObject()
            .put("center", point(camera.target))
            .put("zoom", camera.zoom + WEB_ZOOM_OFFSET)
            .put("bounds", JSONObject().put("northEast", point(bounds.northEast)).put("southWest", point(bounds.southWest)))
    }

    private fun point(latLng: LatLng) = JSONObject().put("latitude", latLng.latitude).put("longitude", latLng.longitude)

    /** CSS px로 온 칸을 WebView의 px로 바꾼다. */
    private fun rect(json: JSONObject?): RectF? {
        val x = json?.number("x") ?: return null
        val y = json.number("y") ?: return null
        val width = json.number("width") ?: return null
        val height = json.number("height") ?: return null
        return RectF((x * density).toFloat(), (y * density).toFloat(), ((x + width) * density).toFloat(), ((y + height) * density).toFloat())
    }

    private fun emit(event: String, fill: JSONObject.() -> Unit = {}) {
        page.emit("map.event", JSONObject().put("event", event).apply(fill))
    }

    private fun emitError(message: String) = emit("error") { put("message", message) }

    /** 웹이 JavaScript 지도로 돌아가게 알리고 자리를 비운다. */
    private fun fail(message: String) {
        ready = false
        hide()
        emitError(message)
    }

    /** 인증은 앱 전체에서 한 번 하고 실패도 한 곳으로만 온다. 그때 떠 있는 지도 모두에 알린다. */
    private object Auth {
        var failure: String? = null
            private set
        private var installed = false
        private val maps = ArrayList<WeakReference<NativeMap>>()

        fun watch(map: NativeMap) {
            maps += WeakReference(map)
            if (installed) return
            installed = true
            NaverMapSdk.getInstance(map.page.context).onAuthFailedListener = NaverMapSdk.OnAuthFailedListener { error ->
                Bridge.onMain {
                    val message = "네이버 지도 인증 실패(${error.errorCode}): ${error.message}"
                    failure = message
                    maps.mapNotNull { it.get() }.forEach { it.fail(message) }
                }
            }
        }
    }

    private companion object {
        /**
         * 네이버 지도 JavaScript API v3은 타일 한 변을 256px로, Android SDK는 512dp로 센다(Projection.getMetersPerDp).
         * 같은 축척이 SDK에서는 줌이 1 작아서, 웹과 주고받을 때 이만큼 옮긴다.
         */
        const val WEB_ZOOM_OFFSET = 1.0
    }
}
