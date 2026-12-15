package com.raisingapp

import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.Menu
import android.view.View
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toDrawable
import com.google.android.material.bottomnavigation.BottomNavigationView

class TabBar(
    private val view: BottomNavigationView,
    private val onTap: (key: String) -> Unit,
    private val onRetap: (key: String) -> Unit,
) {
    private val ids = HashMap<String, Int>()
    private var tint = TabsStore.BRAND

    /** 코드에서 선택을 바꿀 때 사람이 누른 것으로 처리되지 않게 한다. */
    private var quiet = false

    init {
        view.isItemActiveIndicatorEnabled = false
        view.setOnItemSelectedListener { item ->
            if (!quiet) keyOf(item.itemId)?.let(onTap)
            true
        }
        view.setOnItemReselectedListener { item ->
            if (!quiet) keyOf(item.itemId)?.let(onRetap)
        }
    }

    fun render(config: TabsConfig, selectedKey: String) = quietly {
        ids.values.forEach(view::removeBadge)
        view.menu.clear()
        config.tabs.forEachIndexed { index, tab ->
            val id = ids.getOrPut(tab.key) { View.generateViewId() }
            view.menu.add(Menu.NONE, id, index, tab.title).icon = icon(tab)
            if (tab.badge > 0) view.getOrCreateBadge(id).number = tab.badge
        }
        ids[selectedKey]?.let { view.selectedItemId = it }
        tint = config.tint
        applyColors()
    }

    fun select(key: String) = quietly {
        val id = ids[key] ?: return@quietly
        if (view.selectedItemId != id) view.selectedItemId = id
    }

    /** 밝은 테마와 어두운 테마가 바뀌면 리소스 색을 다시 읽는다. */
    fun applyColors() {
        val inactive = ContextCompat.getColor(view.context, R.color.tab_bar_inactive)
        val colors = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(tint, inactive),
        )
        view.itemIconTintList = colors
        view.itemTextColor = colors
        view.itemRippleColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(tint, 0x1f))
        // setBackgroundResource는 같은 리소스면 아무 일도 하지 않아서, 새 테마의 색으로 다시 만든 그림을 넣는다.
        view.background = AppCompatResources.getDrawable(view.context, R.drawable.tab_bar_background)
    }

    private fun keyOf(id: Int): String? = ids.entries.firstOrNull { it.value == id }?.key

    private fun quietly(block: () -> Unit) {
        quiet = true
        try {
            block()
        } finally {
            quiet = false
        }
    }

    private fun icon(tab: TabItem): Drawable? {
        val bitmap = tab.icon ?: return AppCompatResources.getDrawable(view.context, DEFAULT_ICONS[tab.key] ?: R.drawable.ic_tab_generic)
        return fit(bitmap, tab.iconWidth, tab.iconHeight).toDrawable(view.resources)
    }

    /** 탭바는 아이콘을 정사각형 칸에 늘려 그려서, 웹이 준 크기와 비율이 남게 칸 크기의 그림에 미리 앉힌다. */
    private fun fit(source: Bitmap, widthDp: Float, heightDp: Float): Bitmap {
        val box = view.resources.getDimensionPixelSize(R.dimen.tab_icon_size)
        val density = view.resources.displayMetrics.density
        val scale = minOf(1f, box / (widthDp * density), box / (heightDp * density))
        val width = widthDp * density * scale
        val height = heightDp * density * scale
        val result = createBitmap(box, box)
        val left = (box - width) / 2
        val top = (box - height) / 2
        Canvas(result).drawBitmap(source, null, RectF(left, top, left + width, top + height), Paint(Paint.FILTER_BITMAP_FLAG))
        return result
    }

    private companion object {
        val DEFAULT_ICONS = mapOf(
            "home" to R.drawable.ic_tab_home,
            "map" to R.drawable.ic_tab_map,
            "community" to R.drawable.ic_tab_community,
            "my" to R.drawable.ic_tab_my,
        )
    }
}
