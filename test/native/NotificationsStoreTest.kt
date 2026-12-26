package dev.wefter.bridge

// Checks the rules of the store. Copy it to app/src/test/java/dev/wefter/bridge/ of the generated Android project
// and run `./gradlew :app:testDevelopmentDebugUnitTest`.

import java.io.File
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationsStoreTest {
    private val file = File.createTempFile("notifications", ".json").also { it.delete() }
    private var zone = TimeZone.getTimeZone("Europe/London")
    private var time = at("2027-01-04T08:00:00") // a Monday

    @After fun clean() { file.delete() }

    private fun at(text: String, zone: TimeZone = this.zone): Long =
            java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss").apply { timeZone = zone }.parse(text)!!.time

    private fun open() = NotificationsStore(file, { time }, { zone })
    private fun once(id: String, at: Long, exact: Boolean = false) =
            JSONObject().put("id", id).put("title", id).put("at", at).apply { if (exact) put("exact", true) }
    private fun repeat(id: String, hour: Int, minute: Int, vararg days: Int) =
            JSONObject().put("id", id).put("title", id)
                    .put("repeat", JSONObject().put("hour", hour).put("minute", minute).put("weekdays", JSONArray(days.toList())))
    private fun NotificationsStore.due() = takeDue().map { it.getString("id") }

    @Test
    fun `a one-time notification is shown once, even late and after a restart`() {
        val store = open()
        assertEquals(time + 1000, store.schedule(once("a", time + 1000)))
        assertEquals(emptyList<String>(), store.due())
        time += 5 * 86_400_000L
        val again = open()
        assertEquals(listOf("a"), again.due())
        assertEquals(emptyList<String>(), again.due())
        assertEquals(null, again.nextAlarm(false))
    }

    @Test
    fun `the same id replaces and cancel removes`() {
        val store = open()
        store.schedule(once("a", time + 1000))
        store.schedule(once("a", time + 9000))
        store.schedule(once("b", time + 5000))
        assertEquals(listOf("b", "a"), store.scheduled().map { it.getString("id") })
        store.cancel(listOf("b", "unknown"))
        assertEquals(time + 9000, store.nextAlarm(false))
    }

    @Test
    fun `exact and ordinary ones have their own alarm`() {
        val store = open()
        store.schedule(once("a", time + 1000))
        store.schedule(once("b", time + 2000, exact = true))
        assertEquals(time + 1000, store.nextAlarm(false))
        assertEquals(time + 2000, store.nextAlarm(true))
    }

    @Test
    fun `a repeat runs on its weekdays`() {
        val store = open()
        assertEquals(at("2027-01-04T10:00:00"), store.schedule(repeat("w", 10, 0, 1, 3, 5)))
        time = at("2027-01-04T10:00:03")
        assertEquals(listOf("w"), store.due())
        assertEquals(at("2027-01-06T10:00:00"), store.nextAlarm(false))
        // On its own time, the next one is a week later.
        time = at("2027-01-04T10:00:00")
        assertEquals(at("2027-01-11T10:00:00"), store.schedule(repeat("m", 10, 0, 1)))
        assertEquals(at("2027-01-10T07:30:00"), store.schedule(repeat("s", 7, 30, 0)))
    }

    @Test
    fun `a repeat missed by more than an hour is skipped`() {
        val store = open()
        store.schedule(repeat("d", 10, 0, 0, 1, 2, 3, 4, 5, 6))
        time = at("2027-01-04T10:40:00")
        assertEquals(listOf("d"), store.due())
        time = at("2027-01-05T22:00:00")
        assertEquals(emptyList<String>(), store.due())
        assertEquals(at("2027-01-06T10:00:00"), store.nextAlarm(false))
    }

    @Test
    fun `repeats follow the clock and moments don't`() {
        val store = open()
        store.schedule(repeat("d", 10, 0, 0, 1, 2, 3, 4, 5, 6))
        store.schedule(once("a", at("2027-01-04T12:00:00")))
        val moment = at("2027-01-04T12:00:00")
        zone = TimeZone.getTimeZone("Asia/Kathmandu")
        store.realign()
        val times = store.scheduled().associate { it.getString("id") to it.getLong("next") }
        assertEquals(moment, times["a"])
        // 08:00 in London is 13:45 in Kathmandu, so the next 10:00 there is tomorrow's.
        assertEquals(at("2027-01-05T10:00:00", zone), times["d"])
    }

    @Test
    fun `10 o'clock stays 10 o'clock when summer time starts`() {
        time = at("2027-03-27T11:00:00")
        val store = open()
        assertEquals(at("2027-03-28T10:00:00"), store.schedule(repeat("d", 10, 0, 0, 1, 2, 3, 4, 5, 6)))
        assertEquals(22 * 3_600_000L, store.nextAlarm(false)!! - time)
    }

    @Test
    fun `a tap counts once and only for a notification of the app`() {
        val store = open()
        store.addUnused("k1")
        assertFalse(store.use("forged"))
        assertTrue(open().use("k1"))
        assertFalse(open().use("k1"))
        for (n in 1..201) store.addUnused("n$n")
        assertFalse(store.use("n1"))
        assertTrue(store.use("n2"))
    }

    @Test
    fun `button sets are replaced and kept`() {
        val actions = JSONArray().put(JSONObject().put("id", "reply"))
        open().setActions(JSONArray().put(JSONObject().put("id", "message").put("actions", actions)))
        assertEquals("reply", open().actions("message")!!.getJSONObject(0).getString("id"))
        open().setActions(JSONArray())
        assertEquals(null, open().actions("message"))
    }

    @Test
    fun `a broken file doesn't stop the app`() {
        file.writeText("nope")
        val store = open()
        store.schedule(once("a", time + 1))
        assertEquals(1, open().scheduled().size)
        File(file.path + ".broken").delete()
    }
}
