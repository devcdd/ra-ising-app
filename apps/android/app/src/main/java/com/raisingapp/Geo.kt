package com.raisingapp

import android.annotation.SuppressLint
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.getSystemService
import androidx.core.location.LocationManagerCompat
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import org.json.JSONObject

/** 위치 한 번 읽기와 지켜보기. geo.* RPC와 navigator.geolocation 셰임(GEO_*)이 같이 쓴다. */
class Geo(private val activity: MainActivity) {
    class Options(json: JSONObject) {
        val highAccuracy: Boolean = json.optBoolean("enableHighAccuracy", true)
        val timeoutMs: Long = (json.number("timeout") ?: 15_000.0).toLong().coerceIn(1_000, 60_000)
        val maximumAgeMs: Long = (json.number("maximumAge") ?: 10_000.0).toLong().coerceAtLeast(0)
        val priority: Int get() = if (highAccuracy) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY
    }

    /** code는 GeolocationPositionError와 같다. */
    class Failure(val code: Int, val message: String) {
        fun toJson(): JSONObject = JSONObject().put("code", code).put("message", message)
    }

    private class Watch(
        val owner: Any,
        val request: LocationRequest,
        val onFailure: (Failure) -> Unit,
        val callback: LocationCallback,
    ) {
        var running = false
    }

    private val client = LocationServices.getFusedLocationProviderClient(activity)
    private val watches = LinkedHashMap<String, Watch>()
    private var started = false

    fun getCurrent(options: Options, onLocation: (Location) -> Unit, onFailure: (Failure) -> Unit) {
        withPermission(onFailure) { readCurrent(options, onLocation, onFailure) }
    }

    fun watch(owner: Any, id: String, options: Options, onLocation: (Location) -> Unit, onFailure: (Failure) -> Unit) {
        clear(owner, id)
        val request = LocationRequest.Builder(options.priority, WATCH_INTERVAL_MS)
            .setMinUpdateIntervalMillis(WATCH_INTERVAL_MS / 2)
            .build()
        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                result.lastLocation?.let(onLocation)
            }
        }
        val watch = Watch(owner, request, onFailure, callback)
        watches[watchKey(owner, id)] = watch
        withPermission(onFailure) { if (watches[watchKey(owner, id)] === watch) start(watch) }
    }

    fun clear(owner: Any, id: String) {
        watches.remove(watchKey(owner, id))?.let(::stop)
    }

    fun clearAll(owner: Any) {
        val mine = watches.filterValues { it.owner === owner }
        mine.forEach { (key, watch) ->
            watches.remove(key)
            stop(watch)
        }
    }

    /** 화면에 없는 동안에는 위치를 받지 않는다. 배터리를 아끼고, 배경 위치 권한 없이도 OS 제한에 걸리지 않는다. */
    fun onStart() {
        started = true
        if (activity.permissions.isGranted(Permissions.LOCATION)) watches.values.forEach(::start)
    }

    fun onStop() {
        started = false
        watches.values.forEach(::stop)
    }

    private fun withPermission(onFailure: (Failure) -> Unit, block: () -> Unit) {
        activity.permissions.request(Permissions.LOCATION) { granted ->
            if (granted) block() else onFailure(Failure(PERMISSION_DENIED, "위치 권한이 없습니다."))
        }
    }

    @SuppressLint("MissingPermission")
    private fun readCurrent(options: Options, onLocation: (Location) -> Unit, onFailure: (Failure) -> Unit) {
        val manager = activity.getSystemService<LocationManager>()
        if (manager != null && !LocationManagerCompat.isLocationEnabled(manager)) {
            return onFailure(Failure(POSITION_UNAVAILABLE, "기기의 위치 서비스가 꺼져 있습니다."))
        }
        val request = CurrentLocationRequest.Builder()
            .setPriority(options.priority)
            .setMaxUpdateAgeMillis(options.maximumAgeMs)
            .setDurationMillis(options.timeoutMs)
            .build()
        val startedAt = SystemClock.elapsedRealtime()
        client.getCurrentLocation(request, CancellationTokenSource().token)
            .addOnSuccessListener { location ->
                when {
                    location != null -> onLocation(location)
                    SystemClock.elapsedRealtime() - startedAt >= options.timeoutMs - TIMEOUT_SLACK_MS ->
                        onFailure(Failure(TIMEOUT, "위치를 제때 받지 못했습니다."))
                    else -> onFailure(Failure(POSITION_UNAVAILABLE, "위치 정보를 가져올 수 없습니다."))
                }
            }
            .addOnFailureListener { onFailure(Failure(POSITION_UNAVAILABLE, it.message ?: "위치 정보를 가져올 수 없습니다.")) }
    }

    @SuppressLint("MissingPermission")
    private fun start(watch: Watch) {
        if (watch.running || !started) return
        watch.running = true
        client.requestLocationUpdates(watch.request, watch.callback, Looper.getMainLooper())
            .addOnFailureListener {
                watch.running = false
                watch.onFailure(Failure(POSITION_UNAVAILABLE, it.message ?: "위치 정보를 가져올 수 없습니다."))
            }
    }

    private fun stop(watch: Watch) {
        if (!watch.running) return
        watch.running = false
        client.removeLocationUpdates(watch.callback)
    }

    private fun watchKey(owner: Any, id: String) = "${System.identityHashCode(owner)}:$id"

    companion object {
        const val PERMISSION_DENIED = 1
        const val POSITION_UNAVAILABLE = 2
        const val TIMEOUT = 3
        private const val WATCH_INTERVAL_MS = 2_000L
        private const val TIMEOUT_SLACK_MS = 200L

        fun coords(location: Location): JSONObject = JSONObject()
            .put("latitude", location.latitude)
            .put("longitude", location.longitude)
            .put("accuracy", location.accuracy.toDouble())
    }
}
