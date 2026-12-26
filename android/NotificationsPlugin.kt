package dev.wefter.bridge

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import org.json.JSONArray
import org.json.JSONObject

/** Shows and schedules notifications, and tells the page about taps. Works with no screen, except for asking. */
class NotificationsPlugin(context: Context, dispatcher: BridgeDispatcher) : WefterPlugin(context, dispatcher) {
    private val app = context.applicationContext

    init {
        if (context is Activity) {
            hasBeenOpen = false
            // The screen may have been opened by a tap.
            tapped(context.intent, launchedApp = true)
        }
    }

    // Permission

    /** `prompt`, `granted` or `denied`. Before Android 13 nothing is asked; the user can only turn them off. */
    private fun state(): String {
        if (NotificationsCenter.isAllowed(app)) return "granted"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || context !is Activity) return "denied"
        val permission = Manifest.permission.POST_NOTIFICATIONS
        // Allowed as a permission but turned off in the settings, so asking changes nothing.
        if (hasPermission(permission)) return "denied"
        return if (checkPermissions(listOf(permission))[permission] == PermissionState.PROMPT) "prompt" else "denied"
    }

    /** Where the permission stands, and whether exact times are allowed. */
    @WefterMethod
    fun checkPermissions(payload: JSONObject, callback: (Result<Any>) -> Unit) = answer(callback) {
        JSONObject().put("state", state()).put("exactAlarms", NotificationsCenter.canBeExact(app))
    }

    /** Asks the user, when they can still be asked. */
    @WefterMethod
    fun requestPermissions(payload: JSONObject, callback: (Result<Any>) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            resolve(callback, JSONObject().put("state", state()))
        } else {
            requestPermissions(listOf(Manifest.permission.POST_NOTIFICATIONS)) {
                resolve(callback, JSONObject().put("state", state()))
            }
        }
    }

    /** Opens the app's page with notification settings, or the one for exact alarms. */
    @WefterMethod
    fun openSettings(payload: JSONObject, callback: (Result<Any>) -> Unit) {
        val intent =
                when {
                    payload.optString("page") == "exactAlarms" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.fromParts("package", app.packageName, null))
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ->
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName)
                    else -> null
                }
        try {
            if (intent == null) openAppSettings() else appActivity.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            openAppSettings()
        }
        resolve(callback)
    }

    // Channels and buttons

    /** Adds a channel, or changes its name and description. */
    @WefterMethod
    fun createChannel(payload: JSONObject, callback: (Result<Any>) -> Unit) = answer(callback) {
        val channel = payload.getJSONObject("channel")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val importance =
                    when (channel.getString("importance")) {
                        "min" -> NotificationManager.IMPORTANCE_MIN
                        "low" -> NotificationManager.IMPORTANCE_LOW
                        "high" -> NotificationManager.IMPORTANCE_HIGH
                        else -> NotificationManager.IMPORTANCE_DEFAULT
                    }
            val created = NotificationChannel(channel.getString("id"), channel.getString("name"), importance)
            created.description = channel.getString("description").ifEmpty { null }
            created.enableVibration(channel.getBoolean("vibration"))
            if (!channel.getBoolean("sound")) created.setSound(null, null)
            NotificationManagerCompat.from(app).createNotificationChannel(created)
        }
        JSONObject()
    }

    /** Removes a channel. */
    @WefterMethod
    fun deleteChannel(payload: JSONObject, callback: (Result<Any>) -> Unit) = answer(callback) {
        val id = payload.getString("id")
        if (id == NotificationsCenter.DEFAULT_CHANNEL) throw WefterError("INVALID_CHANNEL", "The default channel can't be removed.")
        NotificationManagerCompat.from(app).deleteNotificationChannel(id)
        JSONObject()
    }

    /** Replaces the button sets. */
    @WefterMethod
    fun setActions(payload: JSONObject, callback: (Result<Any>) -> Unit) = answer(callback) {
        NotificationsCenter.store(app).setActions(payload.getJSONArray("sets"))
        JSONObject()
    }

    // Showing and scheduling

    /** Refuses what could never appear, while the developer is looking. */
    private fun check(record: JSONObject, source: String) {
        if (!NotificationsCenter.isAllowed(app)) {
            throw WefterError("PERMISSION_DENIED", "The user doesn't allow notifications. Call requestPermissions first.")
        }
        // A message from a server is shown as well as possible instead.
        if (source != "local") return
        val channel = record.optString("channel")
        if (channel.isNotEmpty() && !NotificationsCenter.hasChannel(app, channel)) {
            throw WefterError("UNKNOWN_CHANNEL", "There is no channel \"$channel\". Call createChannel first.")
        }
        val actions = record.optString("actions")
        if (actions.isNotEmpty() && NotificationsCenter.store(app).actions(actions) == null) {
            throw WefterError("UNKNOWN_ACTIONS", "There is no action set \"$actions\". Call setActions first.")
        }
        val image = record.optString("image")
        if (image.isNotEmpty() && !NotificationsCenter.hasImage(app, image)) {
            throw WefterError("INVALID_IMAGE", "The app has no file \"$image\".")
        }
    }

    /** Shows a notification now. `source` is `push` when the Push plugin shows a message. */
    @WefterMethod
    fun show(payload: JSONObject, callback: (Result<Any>) -> Unit) = answer(callback) {
        val record = payload.getJSONObject("notification")
        val source = if (payload.optString("source") == "push") "push" else "local"
        check(record, source)
        NotificationsCenter.show(app, record, source)
        JSONObject()
    }

    /** Keeps a notification for later. */
    @WefterMethod
    fun schedule(payload: JSONObject, callback: (Result<Any>) -> Unit) = answer(callback) {
        val record = payload.getJSONObject("notification")
        check(record, "local")
        if (record.optBoolean("exact") && !NotificationsCenter.canBeExact(app)) {
            throw WefterError(
                    "EXACT_ALARM_DENIED",
                    "Android doesn't let the app show notifications at the exact minute. Set \"notifications.exactAlarms\" " +
                            "in wefter.config.json, then let the user allow it with openSettings(\"exactAlarms\")."
            )
        }
        val next = NotificationsCenter.store(app).schedule(record)
        NotificationsCenter.setAlarms(app)
        JSONObject().put("nextAt", next)
    }

    /** The notifications that wait for their time. */
    @WefterMethod
    fun getScheduled(payload: JSONObject, callback: (Result<Any>) -> Unit) = answer(callback) {
        val list = JSONArray()
        for (record in NotificationsCenter.store(app).scheduled()) {
            val info = NotificationsCenter.eventOf(record, "local")
            info.remove("source")
            info.put("title", record.getString("title")).put("body", record.getString("body"))
            info.put("nextAt", record.getLong("next")).put("state", "set")
            record.optJSONObject("repeat")?.let { info.put("repeat", it) }
            list.put(info)
        }
        JSONObject().put("notifications", list)
    }

    /** Forgets scheduled notifications. */
    @WefterMethod
    fun cancel(payload: JSONObject, callback: (Result<Any>) -> Unit) = answer(callback) {
        NotificationsCenter.store(app).cancel(idsOf(payload))
        NotificationsCenter.setAlarms(app)
        JSONObject()
    }

    /** The notifications the user can still see. */
    @WefterMethod
    fun getShown(payload: JSONObject, callback: (Result<Any>) -> Unit) = answer(callback) {
        JSONObject().put("notifications", JSONArray(NotificationsCenter.shown(app)))
    }

    /** Removes notifications from the screen. */
    @WefterMethod
    fun dismiss(payload: JSONObject, callback: (Result<Any>) -> Unit) = answer(callback) {
        NotificationsCenter.dismiss(app, idsOf(payload))
        JSONObject()
    }

    /** iOS only: Android shows a dot by itself and has no number of the app's own. */
    @WefterMethod
    fun setBadge(payload: JSONObject, callback: (Result<Any>) -> Unit) = resolve(callback)

    private fun idsOf(payload: JSONObject): List<String> =
            payload.getJSONArray("ids").let { ids -> (0 until ids.length()).map { ids.getString(it) } }

    /** Works out an answer on the notifications' own thread, as it reads files and pictures. */
    private fun answer(callback: (Result<Any>) -> Unit, work: () -> JSONObject) {
        NotificationsCenter.async {
            val result =
                    try {
                        Result.success<Any>(work())
                    } catch (e: WefterError) {
                        Result.failure(e)
                    } catch (e: Exception) {
                        Result.failure(WefterError("NOTIFICATIONS_ERROR", e.message ?: e.toString()))
                    }
            callback(result)
        }
    }

    // Taps

    override fun onNewIntent(intent: Intent): Boolean = tapped(intent, launchedApp = !hasBeenOpen)

    /** Tells the page about a tap, and opens its link like a deep link. */
    private fun tapped(intent: Intent, launchedApp: Boolean): Boolean {
        if (intent.action != NotificationsCenter.ACTION_OPEN) return false
        val event = NotificationsCenter.takeTap(app, intent) ?: return true
        deliver(event, launchedApp)
        return true
    }

    override fun onResume() {
        isOpen = true
        hasBeenOpen = true
    }

    override fun onPause() {
        isOpen = false
    }

    companion object {
        /** Whether the app's screen is in front. */
        @Volatile var isOpen = false
            private set

        /**
         * Whether this screen has been in front before. A tap can arrive as a new intent without that: when Android
         * had stopped the app, it first restores the old screen.
         */
        @Volatile var hasBeenOpen = false
            private set

        /** Restores what Android forgets when the app is stopped by force, and names the default channel. */
        fun onApplicationCreate(app: Application) = NotificationsCenter.async {
            NotificationsCenter.createDefaultChannel(app)
            NotificationsCenter.refresh(app)
        }

        /** Sends an event to the page, when there is one. */
        fun send(name: String, data: JSONObject) {
            (WefterBridge.getPlugin("notifications") as? NotificationsPlugin)?.emit(name, data)
        }

        /**
         * Hands a tap or an `opensApp` button to the page, which may still be loading. A `link` goes to `onDeepLink`
         * as well, but only a page of the app itself. The Push plugin calls it for messages Firebase showed.
         */
        fun deliver(event: JSONObject, launchedApp: Boolean) {
            val link = event.optString("link")
            if (isOwnPage(link)) {
                val url = "https://localhost$link"
                if (launchedApp) DeepLinkInbox.launch(url) else DeepLinkInbox.receive(url)
            } else {
                event.remove("link")
            }
            if (event.has("actionId")) EventInbox.hold("notifications:action", event)
            else EventInbox.hold("notifications:tap", event.put("launchedApp", launchedApp))
        }

        /** Whether [link] is a path inside the app: `//` and `/\` would lead to another site. */
        fun isOwnPage(link: String): Boolean = Regex("""/(?![/\\])[^\s\\\p{Cntrl}]*""").matches(link)
    }
}
