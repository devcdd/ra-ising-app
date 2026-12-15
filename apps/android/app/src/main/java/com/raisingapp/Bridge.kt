package com.raisingapp

import android.os.Handler
import android.os.Looper
import org.json.JSONObject

class BridgeError(val code: String, message: String? = null) : Exception(message) {
    companion object {
        const val UNSUPPORTED = "E_UNSUPPORTED"
        const val PERMISSION_DENIED = "E_PERMISSION_DENIED"
        const val TIMEOUT = "E_TIMEOUT"
        const val CANCELLED = "E_CANCELLED"
        const val INVALID_PARAMS = "E_INVALID_PARAMS"
        const val NATIVE = "E_NATIVE"

        fun invalid(message: String) = BridgeError(INVALID_PARAMS, message)
    }
}

/** RPC 하나의 답을 보낸다. 어느 스레드에서 불러도 되고 처음 한 번만 나간다. */
class Reply(private val send: (JSONObject) -> Unit, val id: String) {
    private var done = false

    fun ok(result: Any? = JSONObject().put("ok", true)) = finish(Bridge.response(id, result))

    fun fail(code: String, message: String? = null) = finish(Bridge.error(id, code, message))

    fun fail(error: Throwable) = when (error) {
        is BridgeError -> fail(error.code, error.message)
        else -> fail(BridgeError.NATIVE, error.message ?: error.toString())
    }

    private fun finish(envelope: JSONObject) {
        Bridge.onMain {
            if (done) return@onMain
            done = true
            send(envelope)
        }
    }
}

object Bridge {
    const val PROTOCOL = 1
    private const val ENVELOPE_VERSION = 1
    private val mainHandler = Handler(Looper.getMainLooper())

    fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    fun postDelayed(delayMs: Long, block: () -> Unit) {
        mainHandler.postDelayed(block, delayMs)
    }

    fun event(topic: String, payload: Any? = null): JSONObject =
        envelope("event").put("topic", topic).putOpt("payload", payload)

    fun response(id: String, result: Any?): JSONObject =
        envelope("rpc.response").put("id", id).put("ok", true).put("result", result ?: JSONObject.NULL)

    fun error(id: String, code: String, message: String?): JSONObject =
        envelope("rpc.response").put("id", id).put("ok", false)
            .put("error", JSONObject().put("code", code).putOpt("message", message))

    fun receiveScript(envelope: JSONObject): String =
        "window.__RAISING_BRIDGE__&&window.__RAISING_BRIDGE__.receive(${js(envelope)})"

    fun geoScript(function: String, id: String, argument: JSONObject): String =
        "window.__RAISING_GEO__&&window.__RAISING_GEO__.$function(${JSONObject.quote(id)},${js(argument)})"

    /** JSON에서는 되지만 예전 JavaScript 엔진이 줄바꿈으로 읽는 두 글자를 막는다. */
    fun js(json: JSONObject): String = json.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")

    private fun envelope(kind: String): JSONObject =
        JSONObject().put("v", ENVELOPE_VERSION).put("kind", kind).put("ts", System.currentTimeMillis())
}

fun JSONObject.string(name: String): String? = if (isNull(name)) null else opt(name) as? String

fun JSONObject.number(name: String): Double? = (opt(name) as? Number)?.toDouble()?.takeIf { it.isFinite() }
