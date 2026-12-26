package dev.wefter.bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONObject

/**
 * Wakes the app for a scheduled notification, for a button that doesn't open it, and when Android has dropped or
 * misplaced the alarms: after a restart, an app update, or a change of the clock, the time zone or the permission
 * for exact alarms.
 */
class NotificationsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val pending = goAsync()
        if (intent.action == NotificationsCenter.ACTION_BUTTON) {
            NotificationsCenter.async { press(app, intent) { pending.finish() } }
            return
        }
        val clockChanged = intent.action == Intent.ACTION_TIME_CHANGED || intent.action == Intent.ACTION_TIMEZONE_CHANGED
        NotificationsCenter.async(done = { pending.finish() }) { NotificationsCenter.refresh(app, clockChanged) }
    }

    /** Gives a pressed button to the background jobs that wait for it, or to the page when there are none. */
    private fun press(context: Context, intent: Intent, done: () -> Unit) {
        val event =
                try {
                    NotificationsCenter.takeTap(context, intent)
                } catch (e: Exception) {
                    Log.e(NotificationsCenter.TAG, "A notification button failed", e)
                    null
                } ?: return done()
        fun keep() = EventInbox.hold("notifications:action", event, persist = true)
        if (!BackgroundBridge.supports("background", "trigger")) {
            keep()
            return done()
        }
        val trigger = JSONObject().put("event", "notificationAction").put("data", event)
        BackgroundBridge.call(context, "background", "trigger", trigger) { result ->
            val jobs = (result.getOrNull() as? JSONObject)?.optJSONArray("jobs")
            if (jobs == null || jobs.length() == 0) keep()
            done()
        }
    }
}
