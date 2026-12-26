package dev.wefter.bridge

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * Shows notifications and sets the alarms for scheduled ones. Used by the plugin and by [NotificationsReceiver],
 * so it works with no screen.
 */
object NotificationsCenter {
    const val TAG = "WefterNotifications"
    const val DEFAULT_CHANNEL = "default"
    const val ACTION_OPEN = "dev.wefter.notifications.OPEN"
    const val ACTION_BUTTON = "dev.wefter.notifications.BUTTON"
    const val ACTION_ALARM = "dev.wefter.notifications.ALARM"
    /** The notification as JSON, in taps and in the shown notification. */
    const val EXTRA_NOTIFICATION = "dev.wefter.notification"
    const val EXTRA_ACTION_ID = "dev.wefter.notification.action"
    const val EXTRA_INPUT = "dev.wefter.notification.input"
    private const val SUMMARY = "dev.wefter.notification.summary"
    private const val MAX_IMAGE_SIZE = 1024

    private var opened: NotificationsStore? = null
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "WefterNotifications") }

    /** The store, opened on first use. */
    @Synchronized
    fun store(context: Context): NotificationsStore =
            opened
                    ?: NotificationsStore(File(context.applicationContext.noBackupFilesDir, "wefter-notifications.json"))
                            .also { opened = it }

    /** Runs [work] on the notifications' own thread, then [done]. */
    fun async(done: () -> Unit = {}, work: () -> Unit) = executor.execute {
        try {
            work()
        } catch (e: Exception) {
            Log.e(TAG, "Notifications failed", e)
        } finally {
            done()
        }
    }

    fun isAllowed(context: Context): Boolean = NotificationManagerCompat.from(context).areNotificationsEnabled()

    // Scheduled notifications

    /** Whether Android lets the app show a notification at the exact minute. */
    fun canBeExact(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms(context).canScheduleExactAlarms()

    /**
     * Shows what is due and sets the alarms for what comes next. With [clockChanged] the repeats' times are worked
     * out again first.
     */
    fun refresh(context: Context, clockChanged: Boolean = false) {
        val store = store(context)
        if (clockChanged) store.realign()
        for (record in store.takeDue()) {
            try {
                show(context, record, "local")
            } catch (e: Exception) {
                Log.e(TAG, "Notification \"${record.optString("id")}\" could not be shown", e)
            }
        }
        setAlarms(context)
    }

    /**
     * One alarm for the next exact notification and one for the next ordinary one, which each set the following one
     * when they go off. Android limits how many alarms an app may have.
     */
    fun setAlarms(context: Context) {
        val manager = alarms(context)
        for (exact in listOf(false, true)) {
            val intent = Intent(context, NotificationsReceiver::class.java).setAction(ACTION_ALARM)
                    .setData(Uri.parse("wefter-notification:${if (exact) "exact" else "about"}"))
            val alarm = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val time = store(context).nextAlarm(exact)
            when {
                time == null -> manager.cancel(alarm)
                exact && canBeExact(context) -> manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, alarm)
                else -> manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, alarm)
            }
        }
    }

    private fun alarms(context: Context) = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    // Channels

    /** The channel of notifications that name none, in the user's language. */
    fun createDefaultChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val name = WefterText.get(context, "notifications.channel")
        manager(context).createNotificationChannel(
                NotificationChannel(DEFAULT_CHANNEL, name, NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    fun hasChannel(context: Context, id: String): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.O || manager(context).getNotificationChannel(id) != null

    private fun manager(context: Context) =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    // Showing

    /**
     * Shows [record]. For one of the app itself ([source] is `local`), the page hears of it while the app is open,
     * and one that should be silent then isn't shown.
     */
    fun show(context: Context, record: JSONObject, source: String) {
        if (source == "local" && NotificationsPlugin.isOpen) {
            NotificationsPlugin.send("notifications:received", eventOf(record, source).put("title", record.optString("title")).put("body", record.optString("body")))
            if (record.optString("foreground") == "silent") return
        }
        val id = record.getString("id")
        val key = UUID.randomUUID().toString()
        val shown = JSONObject(record.toString()).put("source", source).put("key", key)
        val channel = record.optString("channel").ifEmpty { DEFAULT_CHANNEL }
        if (!hasChannel(context, channel)) Log.w(TAG, "There is no channel \"$channel\", so \"$id\" uses the default one")
        val builder =
                NotificationCompat.Builder(context, if (hasChannel(context, channel)) channel else DEFAULT_CHANNEL)
                        .setSmallIcon(R.drawable.wefter_notification_icon)
                        .setColor(ContextCompat.getColor(context, R.color.wefter_notification_color))
                        .setContentTitle(record.optString("title"))
                        .setContentText(record.optString("body"))
                        .setAutoCancel(true)
                        .setSilent(!record.optBoolean("sound", true))
                        // Before Android 8, which has no channels.
                        .setDefaults(NotificationCompat.DEFAULT_SOUND or NotificationCompat.DEFAULT_LIGHTS)
                        .setContentIntent(openIntent(context, shown, null))
                        .addExtras(Bundle().apply { putString(EXTRA_NOTIFICATION, shown.toString()) })
        val image = record.optString("image").ifEmpty { null }?.let { loadImage(context, it) }
        if (image != null) {
            builder.setLargeIcon(image).setStyle(
                    NotificationCompat.BigPictureStyle().bigPicture(image).bigLargeIcon(null as Bitmap?)
                            .setSummaryText(record.optString("body"))
            )
        } else {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(record.optString("body")))
        }
        addActions(context, builder, record, shown)
        val group = record.optString("group")
        if (group.isNotEmpty()) builder.setGroup(group).setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)

        store(context).addUnused(key)
        post(context, id, builder.build())
        if (group.isNotEmpty()) showSummary(context, group, channel)
    }

    private fun post(context: Context, tag: String, notification: Notification) {
        try {
            NotificationManagerCompat.from(context).notify(tag, 0, notification)
        } catch (e: SecurityException) {
            throw WefterError("PERMISSION_DENIED", "The user doesn't allow notifications.")
        }
    }

    private fun addActions(context: Context, builder: NotificationCompat.Builder, record: JSONObject, shown: JSONObject) {
        val set = record.optString("actions").ifEmpty { return }
        val actions = store(context).actions(set)
        if (actions == null) {
            Log.w(TAG, "There is no action set \"$set\"; call Notifications.setActions first")
            return
        }
        for (i in 0 until actions.length()) {
            val action = actions.getJSONObject(i)
            val actionId = action.getString("id")
            val input = action.optJSONObject("input")
            val intent =
                    if (action.optBoolean("opensApp")) openIntent(context, shown, actionId, mutable = input != null)
                    else buttonIntent(context, shown, actionId, mutable = input != null)
            val button = NotificationCompat.Action.Builder(0, action.getString("title"), intent)
            if (input != null) {
                val label = input.optString("placeholder").ifEmpty { action.getString("title") }
                button.addRemoteInput(RemoteInput.Builder(EXTRA_INPUT).setLabel(label).build()).setAllowGeneratedReplies(true)
            }
            builder.addAction(button.build())
        }
    }

    /** Opens the app's screen directly: Android 12 and later don't let a receiver do it. */
    private fun openIntent(context: Context, shown: JSONObject, actionId: String?, mutable: Boolean = false): PendingIntent {
        val intent = tapIntent(Intent(context, MainActivity::class.java).setAction(ACTION_OPEN), shown, actionId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(context, 0, intent, flags(mutable))
    }

    private fun buttonIntent(context: Context, shown: JSONObject, actionId: String, mutable: Boolean): PendingIntent {
        val intent = tapIntent(Intent(context, NotificationsReceiver::class.java).setAction(ACTION_BUTTON), shown, actionId)
        return PendingIntent.getBroadcast(context, 0, intent, flags(mutable))
    }

    /** The data makes the intent of every button its own; Android treats intents that differ only in extras as one. */
    private fun tapIntent(intent: Intent, shown: JSONObject, actionId: String?): Intent =
            intent.setData(Uri.fromParts("wefter-notification", shown.getString("key") + "/" + actionId.orEmpty(), null))
                    .putExtra(EXTRA_NOTIFICATION, shown.toString())
                    .putExtra(EXTRA_ACTION_ID, actionId)

    /** Android writes typed text into the intent, so that one can't be immutable. */
    private fun flags(mutable: Boolean): Int =
            PendingIntent.FLAG_UPDATE_CURRENT or
                    when {
                        !mutable -> PendingIntent.FLAG_IMMUTABLE
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> PendingIntent.FLAG_MUTABLE
                        else -> 0
                    }

    /** The line Android collapses a group into, once it has two notifications. */
    private fun showSummary(context: Context, group: String, channel: String) {
        if (shownIn(context, group).size < 2) return
        val launch = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val summary =
                NotificationCompat.Builder(context, if (hasChannel(context, channel)) channel else DEFAULT_CHANNEL)
                        .setSmallIcon(R.drawable.wefter_notification_icon)
                        .setColor(ContextCompat.getColor(context, R.color.wefter_notification_color))
                        .setGroup(group)
                        .setGroupSummary(true)
                        .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                        .setAutoCancel(true)
                        .setContentIntent(PendingIntent.getActivity(context, 0, launch, flags(false)))
                        .addExtras(Bundle().apply { putBoolean(SUMMARY, true) })
                        .build()
        post(context, "$SUMMARY.$group", summary)
    }

    /** Reads a picture of the web app or a file, no larger than a notification shows. */
    private fun loadImage(context: Context, path: String): Bitmap? {
        fun open(): InputStream =
                if (path.startsWith("file://")) File(Uri.parse(path).path.orEmpty()).inputStream()
                else context.assets.open("www/" + path.trimStart('/').substringBefore('?'))
        return try {
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            open().use { BitmapFactory.decodeStream(it, null, size) }
            val options = BitmapFactory.Options().apply { inSampleSize = 1 }
            while (maxOf(size.outWidth, size.outHeight) / options.inSampleSize > MAX_IMAGE_SIZE) options.inSampleSize *= 2
            open().use { BitmapFactory.decodeStream(it, null, options) } ?: throw java.io.IOException("not an image")
        } catch (e: Exception) {
            Log.w(TAG, "The notification's picture $path can't be read: $e")
            null
        }
    }

    // Shown notifications

    /** Whether the picture of a notification exists. */
    fun hasImage(context: Context, path: String): Boolean =
            try {
                if (path.startsWith("file://")) File(Uri.parse(path).path.orEmpty()).exists()
                else context.assets.open("www/" + path.trimStart('/').substringBefore('?')).use { true }
            } catch (_: java.io.IOException) {
                false
            }

    /** The notifications the user can still see, with those Firebase showed for push messages. */
    fun shown(context: Context): List<JSONObject> = active(context).mapNotNull { item ->
        val extras = item.notification.extras
        if (extras.getBoolean(SUMMARY)) return@mapNotNull null
        val record = extras.getString(EXTRA_NOTIFICATION)?.let { JSONObject(it) }
        if (record != null) {
            eventOf(record, record.getString("source")).put("title", record.optString("title")).put("body", record.optString("body"))
        } else {
            JSONObject()
                    .put("id", item.tag ?: item.id.toString())
                    .put("title", extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty())
                    .put("body", extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty())
                    .put("data", JSONObject())
                    .put("source", "push")
        }
    }

    /** Removes notifications from the screen, and the line of a group that has none left. */
    fun dismiss(context: Context, ids: Collection<String>) {
        val manager = NotificationManagerCompat.from(context)
        val gone = active(context).filter { (it.tag ?: it.id.toString()) in ids }
        gone.forEach { manager.cancel(it.tag, it.id) }
        for (group in gone.mapNotNull { it.notification.group }.toSet()) {
            if (shownIn(context, group).none { it !in ids }) manager.cancel("$SUMMARY.$group", 0)
        }
    }

    private fun active(context: Context) =
            manager(context).activeNotifications.filter { it.packageName == context.packageName }

    /** The ids of a group's notifications, without its summary. */
    private fun shownIn(context: Context, group: String): List<String> =
            active(context).filter { it.notification.group == group && !it.notification.extras.getBoolean(SUMMARY) }
                    .map { it.tag.orEmpty() }

    // Taps

    /** What the page gets about a notification. */
    fun eventOf(record: JSONObject, source: String): JSONObject {
        val event =
                JSONObject()
                        .put("id", record.getString("id"))
                        .put("data", record.optJSONObject("data") ?: JSONObject())
                        .put("source", source)
        if (record.optString("link").isNotEmpty()) event.put("link", record.getString("link"))
        return event
    }

    /**
     * The event of a tap or button in [intent], or `null` when it isn't one, or was dealt with already. The
     * notification is removed; Android only does that itself for a tap on the text.
     */
    fun takeTap(context: Context, intent: Intent): JSONObject? {
        if (intent.action != ACTION_OPEN && intent.action != ACTION_BUTTON) return null
        val record =
                try {
                    JSONObject(intent.getStringExtra(EXTRA_NOTIFICATION) ?: return null)
                } catch (_: org.json.JSONException) {
                    return null
                }
        if (!store(context).use(record.optString("key"))) return null
        val event = eventOf(record, record.getString("source"))
        val actionId = intent.getStringExtra(EXTRA_ACTION_ID)
        if (actionId != null) {
            event.put("actionId", actionId)
            RemoteInput.getResultsFromIntent(intent)?.getCharSequence(EXTRA_INPUT)?.let { event.put("input", it.toString()) }
            closeInput(context, record, event.has("input"))
        }
        dismiss(context, listOf(record.getString("id")))
        return event
    }

    /** Ends the spinner Android shows after a typed answer; without an update it keeps the notification. */
    private fun closeInput(context: Context, record: JSONObject, hasInput: Boolean) {
        if (!hasInput) return
        val channel = record.optString("channel").ifEmpty { DEFAULT_CHANNEL }
        val done =
                NotificationCompat.Builder(context, if (hasChannel(context, channel)) channel else DEFAULT_CHANNEL)
                        .setSmallIcon(R.drawable.wefter_notification_icon)
                        .setContentTitle(record.optString("title"))
                        .setContentText(record.optString("body"))
                        .setSilent(true)
                        .setTimeoutAfter(1)
                        .build()
        try {
            post(context, record.getString("id"), done)
        } catch (_: WefterError) {
            // Notifications were turned off meanwhile, so there is nothing on screen either.
        }
    }
}
