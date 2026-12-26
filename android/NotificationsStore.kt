package dev.wefter.bridge

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Calendar
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject

/**
 * The scheduled notifications, the button sets and which shown notifications haven't been used yet, in one file.
 * The time rules are the same as in `NotificationsStore.swift`; change both together. Thread-safe.
 *
 * A record is `NotificationRecord` in `src/notifications.ts`, with `next`, the time it is shown next.
 */
class NotificationsStore(
        private val file: File,
        private val now: () -> Long = System::currentTimeMillis,
        private val zone: () -> TimeZone = TimeZone::getDefault
) {
    private val scheduled = LinkedHashMap<String, JSONObject>()
    private var actionSets = JSONObject()
    /** The keys of shown notifications nobody tapped yet, oldest first. */
    private val unused = LinkedHashSet<String>()

    init {
        load()
    }

    /** Adds or replaces a scheduled notification, and returns when it is shown first. */
    @Synchronized
    fun schedule(record: JSONObject): Long {
        val repeat = record.optJSONObject("repeat")
        val next = if (repeat != null) nextTime(repeat, now(), zone()) else record.getLong("at")
        scheduled[record.getString("id")] = JSONObject(record.toString()).put("next", next)
        write()
        return next
    }

    /** Removes scheduled notifications. */
    @Synchronized
    fun cancel(ids: Collection<String>) {
        if (ids.map { scheduled.remove(it) }.any { it != null }) write()
    }

    /** Every scheduled notification, soonest first. */
    @Synchronized
    fun scheduled(): List<JSONObject> = scheduled.values.map { JSONObject(it.toString()) }.sortedBy { it.getLong("next") }

    /** When the next notification is due, among those that want the exact minute or those that don't. */
    @Synchronized
    fun nextAlarm(exact: Boolean): Long? =
            scheduled.values.filter { it.optBoolean("exact") == exact }.minOfOrNull { it.getLong("next") }

    /**
     * The notifications to show now. One-time ones are removed and shown however late they are. Repeats move on to
     * their next time, and one that is more than an hour late, as the phone was off, is skipped.
     */
    @Synchronized
    fun takeDue(): List<JSONObject> {
        val time = now()
        val due = scheduled.values.filter { it.getLong("next") <= time }.sortedBy { it.getLong("next") }
        if (due.isEmpty()) return emptyList()
        val shown = ArrayList<JSONObject>()
        for (record in due) {
            val repeat = record.optJSONObject("repeat")
            if (repeat == null || time - record.getLong("next") <= MAX_LATE_MS) shown.add(JSONObject(record.toString()))
            if (repeat == null) scheduled.remove(record.getString("id")) else record.put("next", nextTime(repeat, time, zone()))
        }
        write()
        return shown
    }

    /** Works out the repeats' times again, after the phone's clock or time zone changed. */
    @Synchronized
    fun realign() {
        for (record in scheduled.values) {
            record.optJSONObject("repeat")?.let { record.put("next", nextTime(it, now(), zone())) }
        }
        write()
    }

    /** The buttons of a set, or `null` for an unknown set. */
    @Synchronized
    fun actions(set: String): JSONArray? = actionSets.optJSONArray(set)

    /** Replaces all button sets. */
    @Synchronized
    fun setActions(sets: JSONArray) {
        actionSets = JSONObject()
        for (i in 0 until sets.length()) {
            val set = sets.getJSONObject(i)
            actionSets.put(set.getString("id"), set.getJSONArray("actions"))
        }
        write()
    }

    /** Remembers a shown notification by its [key]. */
    @Synchronized
    fun addUnused(key: String) {
        unused.add(key)
        while (unused.size > MAX_UNUSED) unused.remove(unused.first())
        write()
    }

    /**
     * Whether a tap is real and new. `false` for one that was dealt with already, as Android gives a screen it
     * rebuilds the same intent again, and for one another app made up.
     */
    @Synchronized
    fun use(key: String): Boolean {
        if (!unused.remove(key)) return false
        write()
        return true
    }

    private fun load() {
        if (!file.exists()) return
        try {
            val state = JSONObject(file.readText())
            val records = state.getJSONArray("scheduled")
            for (i in 0 until records.length()) records.getJSONObject(i).let { scheduled[it.getString("id")] = it }
            actionSets = state.getJSONObject("actions")
            val keys = state.getJSONArray("unused")
            for (i in 0 until keys.length()) unused.add(keys.getString(i))
        } catch (e: Exception) {
            // Kept for a look at what went wrong; starting over is better than failing on every call.
            file.renameTo(File(file.path + ".broken"))
        }
    }

    private fun write() {
        val state =
                JSONObject()
                        .put("version", 1)
                        .put("scheduled", JSONArray(scheduled.values))
                        .put("actions", actionSets)
                        .put("unused", JSONArray(unused))
        val next = File(file.path + ".new")
        FileOutputStream(next).use {
            it.write(state.toString().toByteArray())
            it.fd.sync()
        }
        if (!next.renameTo(file)) throw IOException("Could not save the notifications.")
    }

    companion object {
        const val MAX_LATE_MS = 3_600_000L
        private const val MAX_UNUSED = 200

        /** The next time after [after] that the clock shows the repeat's time on one of its weekdays. */
        fun nextTime(repeat: JSONObject, after: Long, zone: TimeZone): Long {
            val weekdays = repeat.getJSONArray("weekdays").let { days -> (0 until days.length()).map { days.getInt(it) } }
            val calendar = Calendar.getInstance(zone)
            // Eight days, as today's time may have passed already on the only weekday.
            for (day in 0..8) {
                calendar.timeInMillis = after
                calendar.add(Calendar.DAY_OF_MONTH, day)
                calendar.set(Calendar.HOUR_OF_DAY, repeat.getInt("hour"))
                calendar.set(Calendar.MINUTE, repeat.getInt("minute"))
                calendar.set(Calendar.SECOND, 0)
                calendar.set(Calendar.MILLISECOND, 0)
                val time = calendar.timeInMillis
                if (time > after && calendar.get(Calendar.DAY_OF_WEEK) - 1 in weekdays) return time
            }
            throw IllegalArgumentException("A repeat needs at least one weekday.")
        }
    }
}
