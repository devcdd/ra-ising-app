package com.raisingapp

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit

/** 권한 창을 한 번에 하나씩 띄우고, 웹이 묻는 권한 상태(granted, denied, prompt)를 만든다. */
class Permissions(private val activity: ComponentActivity) {
    private class Request(val permissions: Array<String>, val done: (granted: Boolean) -> Unit)

    private val prefs = activity.getSharedPreferences("raising.permissions", Context.MODE_PRIVATE)
    private val queue = ArrayDeque<Request>()
    private val launcher = activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val request = queue.removeFirstOrNull() ?: return@registerForActivityResult
        request.done(result.values.any { it })
        queue.firstOrNull()?.let(::launch)
    }

    fun isGranted(permissions: Array<String>): Boolean =
        permissions.any { ContextCompat.checkSelfPermission(activity, it) == PackageManager.PERMISSION_GRANTED }

    /** 하나라도 허용되면 granted로 본다. 위치는 대략적인 위치만 허용해도 쓸 수 있다. */
    fun request(permissions: Array<String>, done: (granted: Boolean) -> Unit) {
        if (isGranted(permissions)) return done(true)
        val request = Request(permissions, done)
        queue.addLast(request)
        if (queue.size == 1) launch(request)
    }

    fun status(name: String?): String = when (name) {
        "location" -> if (isGranted(LOCATION)) "granted" else askable(Manifest.permission.ACCESS_FINE_LOCATION)
        "notification" -> when {
            NotificationManagerCompat.from(activity).areNotificationsEnabled() -> "granted"
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> askable(Manifest.permission.POST_NOTIFICATIONS)
            else -> "denied"
        }
        else -> "unavailable"
    }

    fun request(name: String?, done: (status: String) -> Unit) {
        val permissions = when {
            name == "location" -> LOCATION
            name == "notification" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(Manifest.permission.POST_NOTIFICATIONS)
            else -> return done(status(name))
        }
        request(permissions) { done(status(name)) }
    }

    private fun launch(request: Request) {
        prefs.edit { request.permissions.forEach { putBoolean(it, true) } }
        launcher.launch(request.permissions)
    }

    /** Android는 "아직 안 물음"과 "다시 묻지 않음"을 구분해 주지 않아서, 물은 적이 있는지를 따로 적어 둔다. */
    private fun askable(permission: String): String =
        if (!prefs.getBoolean(permission, false) || activity.shouldShowRequestPermissionRationale(permission)) "prompt" else "denied"

    companion object {
        val LOCATION = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    }
}
