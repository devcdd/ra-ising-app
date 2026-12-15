package com.raisingapp

import android.net.Uri
import androidx.core.net.toUri

object AppConfig {
    val baseUrl: Uri = BuildConfig.WEB_URL.trimEnd('/').toUri()

    /** addWebMessageListener와 addDocumentStartJavaScript가 받는 꼴(scheme://host[:port])이다. */
    val origin: String = buildString {
        append(baseUrl.scheme).append("://").append(baseUrl.host)
        if (baseUrl.port != -1) append(':').append(baseUrl.port)
    }

    val version: String = BuildConfig.VERSION_NAME
    val build: String = BuildConfig.VERSION_CODE.toString()
    val userAgentSuffix = " RaisingApp/$version (android)"

    val openUrlSchemes = listOf("tel", "mailto", "sms", "geo", "nmap", "kakaomap", "market", "intent", "app-settings")

    fun isPath(path: String?): Boolean =
        path != null && path.startsWith("/") && !path.startsWith("//") && !path.contains('\\')

    fun url(path: String): String = origin + path

    fun isOwnPage(url: String?): Boolean = url != null && isOwnOrigin(url.toUri())

    fun isOwnOrigin(uri: Uri): Boolean =
        uri.scheme.equals(baseUrl.scheme, ignoreCase = true) &&
            uri.host.equals(baseUrl.host, ignoreCase = true) &&
            port(uri) == port(baseUrl)

    private fun port(uri: Uri): Int = when {
        uri.port != -1 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        else -> 80
    }
}
