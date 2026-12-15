package com.raisingapp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Base64
import androidx.core.content.edit
import androidx.core.graphics.toColorInt
import org.json.JSONObject

class TabItem(
    val key: String,
    val title: String,
    val path: String,
    val icon: Bitmap? = null,
    val iconWidth: Float = 26f,
    val iconHeight: Float = 26f,
    val badge: Int = 0,
)

class TabsConfig(val tabs: List<TabItem>, val tint: Int) {
    fun find(key: String?): TabItem? = tabs.firstOrNull { it.key == key }
}

/** 웹이 tabs.set으로 바꾼 탭 구성. 다음 실행 때 웹이 뜨기 전부터 쓰이게 저장해 둔다. */
class TabsStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("raising.tabs", Context.MODE_PRIVATE)

    fun load(): TabsConfig {
        val saved = prefs.getString(KEY, null) ?: return defaults()
        return runCatching { parse(JSONObject(saved)) }.getOrElse { defaults() }
    }

    /** 값이 이상하면 BridgeError를 던지고 아무것도 저장하지 않는다. */
    fun save(params: JSONObject): TabsConfig {
        val config = parse(params)
        prefs.edit { putString(KEY, params.toString()) }
        return config
    }

    private fun defaults() = TabsConfig(
        listOf(
            TabItem("home", context.getString(R.string.tab_home), "/"),
            TabItem("map", context.getString(R.string.tab_map), "/map"),
            TabItem("community", context.getString(R.string.tab_community), "/community"),
            TabItem("my", context.getString(R.string.tab_my), "/mypage"),
        ),
        BRAND,
    )

    private fun parse(params: JSONObject): TabsConfig {
        val raws = params.optJSONArray("tabs") ?: throw BridgeError.invalid("tabs가 없습니다")
        if (raws.length() == 0) throw BridgeError.invalid("tabs가 비었습니다")
        if (raws.length() > MAX_TABS) throw BridgeError.invalid("탭은 ${MAX_TABS}개까지 둘 수 있습니다")
        val tabs = (0 until raws.length()).map { index ->
            val raw = raws.optJSONObject(index) ?: throw BridgeError.invalid("tabs[$index]가 객체가 아닙니다")
            val key = raw.string("key")?.takeIf { it.isNotEmpty() } ?: throw BridgeError.invalid("tabs[$index].key가 없습니다")
            val title = raw.string("title") ?: throw BridgeError.invalid("tabs[$index].title이 없습니다")
            val path = raw.string("path")?.takeIf(AppConfig::isPath) ?: throw BridgeError.invalid("tabs[$index].path가 올바르지 않습니다")
            val icon = raw.optJSONObject("icon")
            TabItem(
                key = key,
                title = title,
                path = path,
                icon = DataUrl.bitmap(icon?.string("uri")),
                iconWidth = icon?.number("width")?.toFloat()?.takeIf { it > 0 } ?: 26f,
                iconHeight = icon?.number("height")?.toFloat()?.takeIf { it > 0 } ?: 26f,
                badge = raw.number("badge")?.toInt()?.coerceAtLeast(0) ?: 0,
            )
        }
        if (tabs.map { it.key }.toSet().size != tabs.size) throw BridgeError.invalid("tabs의 key가 겹칩니다")
        return TabsConfig(tabs, hexColor(params.string("tint")) ?: BRAND)
    }

    companion object {
        private const val KEY = "config"

        /** BottomNavigationView가 받는 최대 개수다. */
        const val MAX_TABS = 5
        val BRAND = Color.rgb(0xff, 0x5e, 0x00)

        /** #rrggbb만 읽는다. */
        fun hexColor(value: String?): Int? {
            if (value == null || !Regex("#[0-9a-fA-F]{6}").matches(value)) return null
            return value.toColorInt()
        }
    }
}

object DataUrl {
    class Data(val mime: String, val bytes: ByteArray)

    fun decode(uri: String?): Data? {
        if (uri == null || !uri.startsWith("data:")) return null
        val comma = uri.indexOf(',')
        if (comma < 0) return null
        val header = uri.substring(5, comma)
        if (!header.endsWith(";base64")) return null
        val bytes = runCatching { Base64.decode(uri.substring(comma + 1), Base64.DEFAULT) }.getOrNull() ?: return null
        return Data(header.substringBefore(';').ifEmpty { "application/octet-stream" }, bytes)
    }

    fun bitmap(uri: String?): Bitmap? {
        val data = decode(uri)?.takeIf { it.mime.startsWith("image/") } ?: return null
        return BitmapFactory.decodeByteArray(data.bytes, 0, data.bytes.size)
    }
}
