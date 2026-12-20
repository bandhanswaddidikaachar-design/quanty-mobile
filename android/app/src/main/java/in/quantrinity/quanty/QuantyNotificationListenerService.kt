package `in`.quantrinity.quanty

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject

/**
 * Opt-in notification reader. The service is declared in AndroidManifest.xml with
 * BIND_NOTIFICATION_LISTENER_SERVICE, but Android only binds it after the user explicitly turns
 * on Notification Access for Quanty in system settings. It is off by default; the plugin never
 * asks for or reads notifications unless readNotifications() is called after that opt-in.
 */
class QuantyNotificationListenerService : NotificationListenerService() {

    companion object {
        private const val MAX_NOTIFICATIONS = 40
        private const val MAX_TEXT = 500
        private val lock = Any()
        private val recent = ArrayDeque<JSONObject>()

        @Volatile
        private var connected = false

        fun isConnected(): Boolean = connected

        fun isEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners",
            ) ?: return false
            val expected = ComponentName(context, QuantyNotificationListenerService::class.java)
            return flat.split(':').any { entry ->
                val cn = ComponentName.unflattenFromString(entry.trim())
                cn != null && cn.packageName == expected.packageName && cn.className == expected.className
            }
        }

        fun read(limit: Int): JSONArray {
            val cap = limit.coerceIn(1, MAX_NOTIFICATIONS)
            val out = JSONArray()
            synchronized(lock) {
                val start = if (recent.size > cap) recent.size - cap else 0
                var index = 0
                for (item in recent) {
                    if (index >= start) out.put(item)
                    index += 1
                }
            }
            return out
        }

        fun clear() {
            synchronized(lock) {
                recent.clear()
            }
        }
    }

    override fun onListenerConnected() {
        connected = true
    }

    override fun onListenerDisconnected() {
        connected = false
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        try {
            if (sbn == null) return
            val notification: Notification = sbn.notification ?: return
            val extras = notification.extras ?: return
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()?.take(200) ?: ""
            val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()?.take(MAX_TEXT) ?: ""
            if (title.isEmpty() && text.isEmpty()) return
            val item = JSONObject()
                .put("package", sbn.packageName ?: "")
                .put("title", title)
                .put("text", text)
                .put("postedAt", sbn.postTime)
                .put("key", sbn.key ?: "")
            synchronized(lock) {
                recent.addLast(item)
                while (recent.size > MAX_NOTIFICATIONS) recent.removeFirst()
            }
        } catch (ignored: Exception) {
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        // Retained ring is bounded; removed notifications age out naturally.
    }
}
