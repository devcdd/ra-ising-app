package com.raisingapp

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.AlarmManagerCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/** 기기 안 알림. 예약은 SharedPreferences에 적어 두고 AlarmManager가 때를 알린다. */
object Notifications {
    const val ACTION_OPENED = "com.raisingapp.action.NOTIFICATION_OPENED"
    const val EXTRA_ID = "com.raisingapp.extra.NOTIFICATION_ID"
    const val EXTRA_PATH = "com.raisingapp.extra.NOTIFICATION_PATH"
    private const val ACTION_FIRE = "com.raisingapp.action.NOTIFICATION_FIRE"
    private const val CHANNEL_ID = "default"
    private val REPEATS = mapOf(
        "daily" to Calendar.DAY_OF_YEAR,
        "weekly" to Calendar.WEEK_OF_YEAR,
        "monthly" to Calendar.MONTH,
        "yearly" to Calendar.YEAR,
    )

    fun schedule(context: Context, params: JSONObject) {
        val id = params.string("id")?.takeIf { it.isNotEmpty() } ?: throw BridgeError.invalid("id가 없습니다")
        val title = params.string("title")?.takeIf { it.isNotEmpty() } ?: throw BridgeError.invalid("title이 없습니다")
        val at = params.number("at")?.toLong() ?: throw BridgeError.invalid("at이 없습니다")
        val repeats = params.string("repeats")
        if (repeats != null && repeats !in REPEATS) throw BridgeError.invalid("repeats가 올바르지 않습니다")
        val path = params.string("path")
        if (path != null && !AppConfig.isPath(path)) throw BridgeError.invalid("path가 올바르지 않습니다")

        val record = JSONObject()
            .put("id", id).put("title", title).put("at", at)
            .putOpt("body", params.string("body")).putOpt("path", path).putOpt("repeats", repeats)
        prefs(context).edit { putString(id, record.toString()) }
        setAlarm(context, record)
    }

    fun cancel(context: Context, params: JSONObject) {
        val ids = if (params.optBoolean("all")) {
            list(context)
        } else {
            val array = params.optJSONArray("ids") ?: JSONArray()
            (0 until array.length()).mapNotNull { array.opt(it) as? String }
        }
        ids.forEach { id ->
            prefs(context).edit { remove(id) }
            context.getSystemService<AlarmManager>()?.cancel(firePendingIntent(context, id))
            NotificationManagerCompat.from(context).cancel(id, 0)
        }
    }

    fun list(context: Context): List<String> = prefs(context).all.keys.sorted()

    /** 재부팅하거나 앱을 새로 깔면 알람이 지워져서 다시 건다. */
    fun rescheduleAll(context: Context) {
        prefs(context).all.values.forEach { value ->
            runCatching { setAlarm(context, JSONObject(value as String)) }
        }
    }

    internal fun fire(context: Context, id: String) {
        val record = prefs(context).getString(id, null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return
        show(context, record)
        if (record.string("repeats") == null) {
            prefs(context).edit { remove(id) }
        } else {
            setAlarm(context, record)
        }
    }

    private fun setAlarm(context: Context, record: JSONObject) {
        val manager = context.getSystemService<AlarmManager>() ?: return
        val at = nextTime(record.getLong("at"), record.string("repeats"), System.currentTimeMillis())
        // 정확한 알람은 Android 12부터 따로 권한을 받아야 해서 쓰지 않는다. 몇 분 늦을 수 있다.
        AlarmManagerCompat.setAndAllowWhileIdle(manager, AlarmManager.RTC_WAKEUP, at, firePendingIntent(context, record.getString("id")))
    }

    /** 되풀이하는 알림은 처음 시각에서 주기만큼 건너뛴, 지금보다 뒤의 첫 시각에 울린다. */
    private fun nextTime(at: Long, repeats: String?, now: Long): Long {
        val field = REPEATS[repeats] ?: return at
        var step = 0
        var next = at
        while (next <= now) {
            step += 1
            next = Calendar.getInstance().apply {
                timeInMillis = at
                add(field, step)
            }.timeInMillis
        }
        return next
    }

    @SuppressLint("MissingPermission")
    private fun show(context: Context, record: JSONObject) {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, context.getString(R.string.notification_channel_name), NotificationManager.IMPORTANCE_DEFAULT)
            context.getSystemService<NotificationManager>()?.createNotificationChannel(channel)
        }
        val id = record.getString("id")
        val open = Intent(context, MainActivity::class.java)
            .setAction(ACTION_OPENED)
            .setData(uri("open", id))
            .putExtra(EXTRA_ID, id)
            .putExtra(EXTRA_PATH, record.string("path"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setColor(TabsStore.BRAND)
            .setContentTitle(record.getString("title"))
            .setContentText(record.string("body"))
            .setStyle(NotificationCompat.BigTextStyle().bigText(record.string("body")))
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .build()
        manager.notify(id, 0, notification)
    }

    private fun firePendingIntent(context: Context, id: String): PendingIntent {
        val intent = Intent(context, NotificationReceiver::class.java).setAction(ACTION_FIRE).setData(uri("fire", id))
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    /** PendingIntent는 extra가 달라도 같은 것으로 쳐서, id마다 다른 주소를 달아 구분한다. */
    private fun uri(kind: String, id: String): Uri = "raising-notification://$kind/${Uri.encode(id)}".toUri()

    private fun prefs(context: Context) = context.getSharedPreferences("raising.notifications", Context.MODE_PRIVATE)
}

class NotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.data?.lastPathSegment ?: return
        Notifications.fire(context, id)
    }
}

class NotificationBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            Notifications.rescheduleAll(context)
        }
    }
}
