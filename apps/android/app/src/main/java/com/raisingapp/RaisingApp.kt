package com.raisingapp

import android.app.Application
import android.content.Context
import android.webkit.WebView
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit
import com.kakao.sdk.common.KakaoSdk

class RaisingApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ThemeStore.apply(this)
        KakaoSdk.init(this, BuildConfig.KAKAO_NATIVE_APP_KEY)
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
    }
}

/** 웹이 theme.set으로 정한 테마. 다음 실행 때 첫 화면부터 맞게 저장해 둔다. */
object ThemeStore {
    private const val KEY = "theme"
    private val MODES = mapOf(
        "system" to AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
        "light" to AppCompatDelegate.MODE_NIGHT_NO,
        "dark" to AppCompatDelegate.MODE_NIGHT_YES,
    )

    fun isValid(theme: String?): Boolean = theme in MODES

    fun apply(context: Context) {
        // 웹은 따로 정하기 전까지 밝은 테마다. 기기가 어두운 테마여도 탭바만 어둡게 나오지 않게 맞춘다.
        val theme = prefs(context).getString(KEY, null) ?: "light"
        AppCompatDelegate.setDefaultNightMode(MODES[theme] ?: AppCompatDelegate.MODE_NIGHT_NO)
    }

    fun set(context: Context, theme: String) {
        prefs(context).edit { putString(KEY, theme) }
        apply(context)
    }

    private fun prefs(context: Context) = context.getSharedPreferences("raising.app", Context.MODE_PRIVATE)
}
