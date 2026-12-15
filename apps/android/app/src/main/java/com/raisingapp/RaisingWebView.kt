package com.raisingapp

import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.webkit.WebView

/** 밑에 깔린 지도가 받아야 할 손짓을 지도 뷰로 넘기는 WebView. */
@SuppressLint("ViewConstructor")
class RaisingWebView(context: Context) : WebView(context) {
    /** 이 자리(WebView 기준 px)를 누른 손짓을 받을 뷰. 없으면 웹이 받는다. */
    var touchTarget: ((x: Float, y: Float) -> View?)? = null

    private var forwardTo: View? = null

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            forwardTo = touchTarget?.invoke(event.x, event.y)
        }
        val target = forwardTo ?: return super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            forwardTo = null
        }

        // 손가락을 뗄 때까지 지도가 받아야 해서, 부모가 중간에 가로채지 못하게 한다.
        parent?.requestDisallowInterceptTouchEvent(true)
        val mine = IntArray(2).also(::getLocationInWindow)
        val theirs = IntArray(2).also(target::getLocationInWindow)
        val copy = MotionEvent.obtain(event)
        copy.offsetLocation((mine[0] - theirs[0]).toFloat(), (mine[1] - theirs[1]).toFloat())
        target.dispatchTouchEvent(copy)
        copy.recycle()
        return true
    }
}
