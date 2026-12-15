package com.raisingapp

import android.graphics.Color
import android.graphics.PointF
import com.naver.maps.geometry.LatLng
import com.naver.maps.map.NaverMap
import com.naver.maps.map.overlay.Marker
import com.naver.maps.map.overlay.OverlayImage
import org.json.JSONArray
import org.json.JSONObject

/** 웹이 통째로 보내는 마커 목록을 지도 위의 Marker와 맞춘다. id로 견줘서 바뀐 것만 고친다. */
class MapMarkers(private val density: Float, private val onTap: (id: String) -> Unit) {
    private class Sprite(val image: OverlayImage, val width: Int, val height: Int, val anchor: PointF, val captionOffset: Int)

    private data class Spec(
        val id: String,
        val lat: Double,
        val lng: Double,
        val icon: String,
        val selectedIcon: String?,
        val caption: String?,
        val zIndex: Int,
    )

    private data class CaptionStyle(val size: Float?, val color: Int?, val haloColor: Int?)

    /** 마커에 마지막으로 그린 상태. 이 값이 같으면 다시 그리지 않는다. */
    private data class Drawn(val spec: Spec, val selected: Boolean, val revision: Int)

    private class Entry(val marker: Marker, var drawn: Drawn? = null)

    private var map: NaverMap? = null
    private val sprites = HashMap<String, Sprite>()
    private val entries = HashMap<String, Entry>()
    private var specs = emptyList<Spec>()
    private var selectedId: String? = null
    private var captionStyle = CaptionStyle(null, null, null)

    /** 그림이나 이름표 모양이 바뀌면 올려서, 좌표가 그대로인 마커도 다시 그리게 한다. */
    private var revision = 0

    fun attach(map: NaverMap) {
        this.map = map
        sync()
    }

    fun setSprites(params: JSONObject) {
        val array = params.optJSONArray("sprites") ?: throw BridgeError.invalid("sprites가 없습니다")
        for (raw in array.objects()) {
            val key = raw.string("key") ?: throw BridgeError.invalid("sprite의 key가 없습니다")
            val bitmap = DataUrl.bitmap(raw.string("uri")) ?: throw BridgeError.invalid("sprite $key 의 uri를 읽을 수 없습니다")
            val width = raw.number("width") ?: bitmap.width.toDouble()
            val height = raw.number("height") ?: bitmap.height.toDouble()
            sprites[key] = Sprite(
                image = OverlayImage.fromBitmap(bitmap),
                width = (width * density).toInt(),
                height = (height * density).toInt(),
                anchor = PointF((raw.number("anchorX") ?: 0.5).toFloat(), (raw.number("anchorY") ?: 1.0).toFloat()),
                captionOffset = ((raw.number("captionOffset") ?: 0.0) * density).toInt(),
            )
        }
        revision += 1
        sync()
    }

    fun setMarkers(params: JSONObject) {
        val array = params.optJSONArray("markers") ?: throw BridgeError.invalid("markers가 없습니다")
        specs = array.objects().map { raw ->
            Spec(
                id = raw.string("id") ?: throw BridgeError.invalid("marker의 id가 없습니다"),
                lat = raw.number("lat") ?: throw BridgeError.invalid("marker의 lat이 없습니다"),
                lng = raw.number("lng") ?: throw BridgeError.invalid("marker의 lng가 없습니다"),
                icon = raw.string("icon") ?: throw BridgeError.invalid("marker의 icon이 없습니다"),
                selectedIcon = raw.string("selectedIcon"),
                caption = raw.string("caption"),
                zIndex = raw.number("zIndex")?.toInt() ?: 0,
            )
        }
        if (params.has("selectedId")) selectedId = params.string("selectedId")
        params.optJSONObject("caption")?.let { raw ->
            val style = CaptionStyle(raw.number("size")?.toFloat(), cssColor(raw.string("color")), cssColor(raw.string("haloColor")))
            if (style != captionStyle) {
                captionStyle = style
                revision += 1
            }
        }
        sync()
    }

    fun select(id: String?) {
        selectedId = id
        sync()
    }

    fun clear() {
        entries.values.forEach { it.marker.map = null }
        entries.clear()
        map = null
    }

    private fun sync() {
        val map = map ?: return
        val wanted = specs.associateBy { it.id }
        entries.keys.filter { it !in wanted }.forEach { id -> entries.remove(id)?.marker?.map = null }
        for (spec in wanted.values) {
            val entry = entries.getOrPut(spec.id) { Entry(newMarker(spec.id)) }
            val drawn = Drawn(spec, spec.id == selectedId, revision)
            if (entry.drawn == drawn) continue
            draw(entry.marker, drawn)
            entry.drawn = drawn
            if (entry.marker.map == null) entry.marker.map = map
        }
    }

    private fun newMarker(id: String) = Marker().apply {
        setOnClickListener {
            onTap(id)
            true
        }
    }

    private fun draw(marker: Marker, drawn: Drawn) {
        val spec = drawn.spec
        marker.position = LatLng(spec.lat, spec.lng)
        marker.zIndex = if (drawn.selected) SELECTED_Z_INDEX else spec.zIndex

        val sprite = sprites[if (drawn.selected) spec.selectedIcon ?: spec.icon else spec.icon]
        // 그림이 아직 안 올라온 마커를 SDK 기본 핀으로 보이지 않게 숨겨 둔다.
        marker.isVisible = sprite != null
        if (sprite != null) {
            marker.icon = sprite.image
            marker.width = sprite.width
            marker.height = sprite.height
            marker.anchor = sprite.anchor
            marker.captionOffset = sprite.captionOffset
        }

        marker.captionText = spec.caption.orEmpty()
        marker.captionTextSize = captionStyle.size ?: Marker.DEFAULT_CAPTION_TEXT_SIZE
        marker.captionColor = captionStyle.color ?: Color.BLACK
        marker.captionHaloColor = captionStyle.haloColor ?: Color.WHITE
    }

    private companion object {
        /** 웹이 주는 zIndex보다 늘 크게 잡아 고른 마커를 맨 위에 둔다. */
        const val SELECTED_Z_INDEX = 1_000_000

        fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }

        /** #rgb, #rrggbb, #rrggbbaa를 읽는다. CSS는 알파가 뒤에 오고 Android는 앞에 온다. */
        fun cssColor(value: String?): Int? {
            val hex = value?.removePrefix("#")?.takeIf { value.startsWith("#") && it.all(Char::isLetterOrDigit) } ?: return null
            val full = when (hex.length) {
                3 -> hex.map { "$it$it" }.joinToString("") + "ff"
                6 -> hex + "ff"
                8 -> hex
                else -> return null
            }
            val rgba = full.toLongOrNull(16) ?: return null
            return Color.argb((rgba and 0xff).toInt(), (rgba shr 24 and 0xff).toInt(), (rgba shr 16 and 0xff).toInt(), (rgba shr 8 and 0xff).toInt())
        }
    }
}
