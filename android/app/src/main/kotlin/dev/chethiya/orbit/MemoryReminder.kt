package dev.chethiya.orbit

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * "A month ago you saved…": at most one a week, only about something really saved on this day in an earlier month,
 * in its own quiet channel. Can be turned off in Orbit's settings or in Android's.
 */
class MemoryReminder : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val pending = goAsync()
        Thread { try { show(context.applicationContext) } catch (_: Exception) {} finally { pending.finish() } }.start()
    }

    private fun show(c: Context) {
        val p = OrbitEngine.prefs(c)
        val now = System.currentTimeMillis()
        if (!p.getBoolean("memories", true) || now - p.getLong("memory_last", 0L) < TimeUnit.DAYS.toMillis(6)) return
        if (!NotificationManagerCompat.from(c).areNotificationsEnabled()) return
        val today = Calendar.getInstance()
        val history = OrbitEngine.readHistory(c)
        val found = (0 until history.length()).mapNotNull { history.optJSONObject(it) }.filter { h ->
            if (h.optBoolean("vault") || h.optString("quality") == "audio") return@filter false
            val d = Calendar.getInstance().apply { timeInMillis = h.optLong("t") * 1000L }
            d.get(Calendar.DAY_OF_MONTH) == today.get(Calendar.DAY_OF_MONTH) && now - d.timeInMillis > TimeUnit.DAYS.toMillis(25)
        }
        val item = found.firstOrNull { OrbitEngine.findMediaPath(c, it.optString("id")) != null } ?: return
        val id = item.optString("id")
        val then = Calendar.getInstance().apply { timeInMillis = item.optLong("t") * 1000L }
        val months = (today.get(Calendar.YEAR) - then.get(Calendar.YEAR)) * 12 + today.get(Calendar.MONTH) - then.get(Calendar.MONTH)
        val ago = when { months >= 12 -> "${months / 12} year${if (months >= 24) "s" else ""} ago"; months > 1 -> "$months months ago"; else -> "A month ago" }
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Memories", NotificationManager.IMPORTANCE_LOW).apply { description = "Something you saved on this day, at most once a week" })
        }
        val open = PendingIntent.getActivity(c, 7101, Intent(c, MainActivity::class.java).apply {
            action = "dev.chethiya.orbit.MEMORY.$id"
            putExtra(MainActivity.EXTRA_OPEN_ID, id)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val picture = OrbitEngine.findMediaPath(c, id)?.let { MediaLibrary.thumbnail(c, id, it, 720) }?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        val more = if (found.size > 1) "${found.size} saved on this day" else ShortText.title(item.optString("title"), 40, "Saved in Orbit")
        nm.notify(7101, NotificationCompat.Builder(c, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(0xFF1A73E8.toInt())
            .setContentTitle(ago.replaceFirstChar { it.uppercase() })
            .setContentText(more)
            .setAutoCancel(true)
            .setContentIntent(open)
            .apply {
                if (picture != null) {
                    setLargeIcon(picture)
                    setStyle(NotificationCompat.BigPictureStyle().bigPicture(picture).bigLargeIcon(null as android.graphics.Bitmap?).setSummaryText(more))
                }
            }
            .build())
        p.edit().putLong("memory_last", now).apply()
    }

    companion object {
        private const val CHANNEL = "orbit_memories"

        /** Checks once a day around 6 pm; Android picks the exact moment, so the phone is not woken for it. */
        fun schedule(c: Context) {
            val am = c.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val at = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 18); set(Calendar.MINUTE, 0); if (timeInMillis < System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1) }
            val pi = PendingIntent.getBroadcast(c, 7100, Intent(c, MemoryReminder::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            am.setInexactRepeating(AlarmManager.RTC, at.timeInMillis, AlarmManager.INTERVAL_DAY, pi)
        }
    }
}
