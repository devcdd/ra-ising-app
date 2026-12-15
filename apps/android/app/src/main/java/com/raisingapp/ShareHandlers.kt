package com.raisingapp

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.kakao.sdk.share.ShareClient
import com.kakao.sdk.share.WebSharerClient
import com.kakao.sdk.template.model.Button
import com.kakao.sdk.template.model.Content
import com.kakao.sdk.template.model.FeedTemplate
import com.kakao.sdk.template.model.Link
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** share.open, kakao.share, image.save. 그림을 받아 와야 해서 한데 둔다. */
class ShareHandlers(private val activity: MainActivity) {
    private val io = Executors.newCachedThreadPool()
    private var waiting: Reply? = null

    private val chooser = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val reply = waiting ?: return@registerForActivityResult
        waiting = null
        // 고른 앱을 알리는 방송이 공유 창이 닫히는 것보다 조금 늦게 올 수 있다.
        Bridge.postDelayed(CHOSEN_WAIT_MS) {
            val chosen = ShareResultReceiver.chosen
            reply.ok(JSONObject().put("ok", chosen).put("dismissed", !chosen))
        }
    }

    fun open(params: JSONObject, reply: Reply) {
        val text = listOfNotNull(params.string("text"), params.string("url")).filter { it.isNotEmpty() }.joinToString("\n")
        val title = params.string("title")
        val imageUrl = params.string("imageUrl")
        if (text.isEmpty() && imageUrl.isNullOrEmpty()) throw BridgeError.invalid("share: url, text, imageUrl 중 하나가 필요합니다")
        if (imageUrl.isNullOrEmpty()) return launch(text, title, null, reply)

        io.execute {
            val image = runCatching { cache(Images.fetch(imageUrl)) }
            Bridge.onMain {
                val attached = image.getOrNull()
                if (attached == null && text.isEmpty()) reply.fail(image.exceptionOrNull() ?: BridgeError(BridgeError.NATIVE)) else launch(text, title, attached, reply)
            }
        }
    }

    fun kakao(params: JSONObject, reply: Reply) {
        val url = params.string("url")?.takeIf { it.isNotEmpty() } ?: throw BridgeError.invalid("kakao.share: url이 필요합니다")
        val link = Link(url, url)
        val template = FeedTemplate(
            Content(params.string("title").orEmpty(), params.string("imageUrl").orEmpty(), link, params.string("description")),
            null,
            null,
            params.string("buttonTitle")?.takeIf { it.isNotEmpty() }?.let { listOf(Button(it, link)) } ?: emptyList(),
        )
        if (!ShareClient.instance.isKakaoTalkSharingAvailable(activity)) {
            val opened = UrlRules.openInAppBrowser(activity, WebSharerClient.instance.makeDefaultUrl(template))
            return if (opened) reply.ok() else reply.fail(BridgeError.NATIVE, "kakao.share 실패: 브라우저를 열 수 없습니다")
        }
        ShareClient.instance.shareDefault(activity, template) { result, error ->
            Bridge.onMain {
                if (result == null) return@onMain reply.fail(BridgeError.NATIVE, "kakao.share 실패: ${error?.message}")
                runCatching { activity.startActivity(result.intent) }
                    .onSuccess { reply.ok() }
                    .onFailure { reply.fail(BridgeError.NATIVE, "kakao.share 실패: ${it.message}") }
            }
        }
    }

    fun saveImage(params: JSONObject, reply: Reply) {
        val url = params.string("url")?.takeIf { it.isNotEmpty() } ?: throw BridgeError.invalid("image.save: url이 필요합니다")
        val save = {
            io.execute {
                runCatching { store(Images.fetch(url)) }.onSuccess { reply.ok() }.onFailure(reply::fail)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            save()
        } else {
            activity.permissions.request(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE)) { granted ->
                if (granted) save() else reply.fail(BridgeError.PERMISSION_DENIED, "저장 권한이 없습니다")
            }
        }
    }

    private fun launch(text: String, title: String?, image: Pair<Uri, String>?, reply: Reply) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = image?.second ?: "text/plain"
            if (text.isNotEmpty()) putExtra(Intent.EXTRA_TEXT, text)
            if (title != null) {
                putExtra(Intent.EXTRA_SUBJECT, title)
                putExtra(Intent.EXTRA_TITLE, title)
            }
            if (image != null) {
                putExtra(Intent.EXTRA_STREAM, image.first)
                clipData = ClipData.newRawUri(null, image.first)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        // 고른 앱의 이름을 시스템이 채워 넣어야 해서 바꿀 수 있는 PendingIntent여야 한다.
        val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val chosen = PendingIntent.getBroadcast(
            activity, 0, Intent(activity, ShareResultReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or mutable,
        )
        ShareResultReceiver.chosen = false
        waiting?.ok(JSONObject().put("ok", false).put("dismissed", true))
        waiting = reply
        chooser.launch(Intent.createChooser(send, title, chosen.intentSender))
    }

    private fun cache(image: Images.Image): Pair<Uri, String> {
        val dir = File(activity.cacheDir, "shared").apply {
            deleteRecursively()
            mkdirs()
        }
        val file = File(dir, "raising-${System.currentTimeMillis()}.${image.extension}")
        file.writeBytes(image.bytes)
        return FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file) to image.mime
    }

    private fun store(image: Images.Image) {
        val resolver = activity.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "raising-${System.currentTimeMillis()}.${image.extension}")
            put(MediaStore.Images.Media.MIME_TYPE, image.mime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Raising")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val uri = resolver.insert(collection, values) ?: throw BridgeError(BridgeError.NATIVE, "사진 보관함에 자리를 만들지 못했습니다")
        try {
            resolver.openOutputStream(uri)?.use { it.write(image.bytes) } ?: throw BridgeError(BridgeError.NATIVE, "사진 보관함에 쓸 수 없습니다")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            }
        } catch (error: Throwable) {
            resolver.delete(uri, null, null)
            throw error
        }
    }

    private companion object {
        const val CHOSEN_WAIT_MS = 300L
    }
}

/** 공유 창에서 앱을 고르면 시스템이 부른다. 그냥 닫으면 오지 않는다. */
class ShareResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        chosen = true
    }

    companion object {
        @Volatile
        var chosen = false
    }
}

object Images {
    class Image(val bytes: ByteArray, val mime: String) {
        val extension: String
            get() = when (mime) {
                "image/png" -> "png"
                "image/webp" -> "webp"
                "image/gif" -> "gif"
                else -> "jpg"
            }
    }

    private const val MAX_BYTES = 20 * 1024 * 1024

    /** http, https, data 주소의 그림을 읽는다. 네트워크를 쓰므로 메인 스레드에서 부르면 안 된다. */
    fun fetch(source: String): Image {
        val bytes = DataUrl.decode(source)?.bytes ?: download(if (AppConfig.isPath(source)) AppConfig.url(source) else source)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val mime = bounds.outMimeType ?: throw BridgeError.invalid("그림이 아닙니다")
        return Image(bytes, mime)
    }

    private fun download(url: String): ByteArray {
        if (url.toUri().scheme?.lowercase() !in setOf("http", "https")) throw BridgeError.invalid("그림 주소가 올바르지 않습니다")
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 15_000
        try {
            if (connection.responseCode !in 200..299) throw BridgeError(BridgeError.NATIVE, "그림을 받지 못했습니다(HTTP ${connection.responseCode})")
            return connection.inputStream.use { input ->
                val bytes = input.readAtMost(MAX_BYTES + 1)
                if (bytes.size > MAX_BYTES) throw BridgeError(BridgeError.NATIVE, "그림이 너무 큽니다")
                bytes
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun InputStream.readAtMost(limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (out.size() < limit) {
            val read = read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}
