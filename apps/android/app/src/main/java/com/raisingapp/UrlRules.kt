package com.raisingapp

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri

/** WebView의 메인 프레임이 다른 주소로 가려 할 때의 규칙(docs/bridge.md "주소를 여는 규칙"). */
object UrlRules {
    fun shouldOverride(activity: MainActivity, view: WebView, request: WebResourceRequest): Boolean {
        if (!request.isForMainFrame) return false
        val uri = request.url
        return when (uri.scheme?.lowercase()) {
            "http", "https", "about", "blob", "data" -> false
            "javascript", "file", "content" -> true
            "raisingapp" -> {
                activity.openDeepLink(uri)
                true
            }
            "intent" -> {
                openIntentUrl(activity, uri.toString())?.let(view::loadUrl)
                true
            }
            else -> {
                openExternal(activity, uri)
                true
            }
        }
    }

    fun openExternal(context: Context, uri: Uri): Boolean = start(context, Intent(Intent.ACTION_VIEW, uri))

    /**
     * intent: 주소를 풀어 앱을 연다. 열 앱이 없으면 WebView에서 대신 열 주소를 돌려준다.
     * 웹이 준 주소라 다른 앱의 내보내지 않은 화면을 지목하지 못하게 브라우저에서 열 수 있는 것으로만 좁힌다.
     */
    fun openIntentUrl(context: Context, url: String): String? {
        val intent = runCatching { Intent.parseUri(url, Intent.URI_INTENT_SCHEME) }.getOrNull() ?: return null
        intent.addCategory(Intent.CATEGORY_BROWSABLE)
        intent.component = null
        intent.selector = null
        if (start(context, intent)) return null

        val fallback = intent.getStringExtra("browser_fallback_url")
        if (fallback != null && fallback.toUri().scheme?.lowercase() in setOf("http", "https")) return fallback
        intent.`package`?.let { start(context, Intent(Intent.ACTION_VIEW, "market://details?id=$it".toUri())) }
        return null
    }

    fun openInAppBrowser(context: Context, uri: Uri): Boolean = try {
        CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(context, uri)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }

    fun openSettings(context: Context, target: String?): Boolean {
        val intent = if (target == "notifications" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        }
        return start(context, intent)
    }

    private fun start(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}
