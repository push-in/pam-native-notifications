package dev.pam.notifications

import android.content.Context
import android.content.ContextWrapper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The schedule bookkeeping of PamScheduledNotifications against a device
 * stand-in: a preferences map that survives a restart and an alarm table that
 * does not, as on Android. The Android glue runs in
 * ScheduledNotificationsInstrumentedTest.
 */
class ScheduledNotificationsTest {
    private val context: Context = ContextWrapper(null)
    private val device = Device()
    private lateinit var original: PamScheduledNotifications.Platform

    @Before fun install() {
        original = PamScheduledNotifications.platform
        PamScheduledNotifications.platform = device
    }

    @After fun restorePlatform() {
        PamScheduledNotifications.platform = original
    }

    private fun entry(id: String, triggerAt: Long, data: String = """{"order":7}""") =
        PamScheduledNotifications.Entry(id, triggerAt, "Reminder", "Your order", 3, data, "myapp://orders/7")

    @Test fun aRestartBeforeTheTimeArmsTheSameAlarmAgain() {
        PamScheduledNotifications.schedule(context, entry("r1", triggerAt = NOW + 300_000))
        assertEquals(mapOf("r1" to NOW + 300_000), device.alarms)

        device.restart()
        PamScheduledNotifications.restore(context, afterBoot = true, now = NOW + 60_000)

        assertEquals(mapOf("r1" to NOW + 300_000), device.alarms)
        assertTrue(device.shown.isEmpty())
        assertEquals(setOf("r1"), device.preferences.keys)
    }

    @Test fun oneThatCameDueWhileOffIsShownOnceAsMissed() {
        PamScheduledNotifications.schedule(context, entry("r1", triggerAt = NOW + 300_000))
        PamScheduledNotifications.schedule(context, entry("r2", triggerAt = NOW + 86_400_000))

        device.restart()
        PamScheduledNotifications.restore(context, afterBoot = true, now = NOW + 600_000)

        assertEquals(listOf(entry("r1", NOW + 300_000)), device.shown)
        assertEquals(mapOf("r2" to NOW + 86_400_000), device.alarms)
        assertEquals(setOf("r2"), device.preferences.keys)

        device.restart()
        PamScheduledNotifications.restore(context, afterBoot = true, now = NOW + 700_000)
        assertEquals("a second restart shows nothing again", 1, device.shown.size)
        assertEquals(mapOf("r2" to NOW + 86_400_000), device.alarms)
    }

    @Test fun aCancelledOneDoesNotComeBack() {
        PamScheduledNotifications.schedule(context, entry("r1", triggerAt = NOW + 300_000))
        PamScheduledNotifications.cancel(context, "r1")
        assertTrue(device.alarms.isEmpty())

        device.restart()
        PamScheduledNotifications.restore(context, afterBoot = true, now = NOW + 600_000)

        assertTrue(device.alarms.isEmpty())
        assertTrue(device.shown.isEmpty())
        assertTrue(device.preferences.isEmpty())
    }

    @Test fun aFiredAlarmIsForgottenButANewerScheduleOfTheIdIsKept() {
        PamScheduledNotifications.schedule(context, entry("r1", triggerAt = NOW + 300_000))
        PamScheduledNotifications.delivered(context, "r1", NOW + 300_000)
        assertTrue(device.preferences.isEmpty())

        PamScheduledNotifications.schedule(context, entry("r1", triggerAt = NOW + 300_000))
        PamScheduledNotifications.schedule(context, entry("r1", triggerAt = NOW + 900_000))
        // The first alarm was replaced, but a delivery already on its way still arrives.
        PamScheduledNotifications.delivered(context, "r1", NOW + 300_000)
        assertEquals(setOf("r1"), device.preferences.keys)

        device.restart()
        PamScheduledNotifications.restore(context, afterBoot = true, now = NOW + 600_000)
        assertEquals(mapOf("r1" to NOW + 900_000), device.alarms)
        assertTrue(device.shown.isEmpty())
    }

    @Test fun outsideARestartPastOnesAreLeftToTheirAlarm() {
        // An app update or a start after a force stop: Doze may still be holding the
        // alarm of a past entry, so showing it here could show it twice.
        PamScheduledNotifications.schedule(context, entry("past", triggerAt = NOW + 1_000))
        PamScheduledNotifications.schedule(context, entry("future", triggerAt = NOW + 300_000))
        device.alarms.clear()

        PamScheduledNotifications.restore(context, afterBoot = false, now = NOW + 60_000)

        assertEquals(mapOf("future" to NOW + 300_000), device.alarms)
        assertTrue(device.shown.isEmpty())
        assertEquals(setOf("past", "future"), device.preferences.keys)
    }

    @Test fun anUnreadableRecordIsDropped() {
        device.preferences["broken"] = "not json"
        device.preferences["old"] = """{"title":"no triggerAt"}"""
        PamScheduledNotifications.schedule(context, entry("r1", triggerAt = NOW + 300_000))

        PamScheduledNotifications.restore(context, afterBoot = true, now = NOW)

        assertEquals(setOf("r1"), device.preferences.keys)
        assertEquals(mapOf("r1" to NOW + 300_000), device.alarms)
    }

    @Test fun aRecordKeepsEveryFieldOfTheNotification() {
        val original = entry("r1", NOW + 300_000, data = """{"text":"ação \"quoted\""}""")
        assertEquals(original, PamScheduledNotifications.Entry.parse("r1", original.json()))
        assertNull(PamScheduledNotifications.Entry.parse("r1", "[]"))
    }

    @Test fun thePlanArmsInTimeOrder() {
        val plan = PamScheduledNotifications.plan(
            listOf(entry("b", NOW + 2), entry("a", NOW + 1), entry("z", NOW), entry("y", NOW - 5)),
            now = NOW,
            afterBoot = true,
        )
        assertEquals(listOf("a", "b"), plan.arm.map { it.id })
        assertEquals("due exactly now counts as missed", listOf("y", "z"), plan.missed.map { it.id })
        assertTrue(PamScheduledNotifications.plan(plan.missed, NOW, afterBoot = false).missed.isEmpty())
    }

    /** Preferences persist across [restart]; alarms do not. */
    private class Device : PamScheduledNotifications.Platform {
        val preferences = LinkedHashMap<String, String>()
        val alarms = LinkedHashMap<String, Long>()
        val shown = ArrayList<PamScheduledNotifications.Entry>()

        fun restart() = alarms.clear()

        override fun entries(context: Context): Map<String, String> = LinkedHashMap(preferences)
        override fun write(context: Context, id: String, json: String) { preferences[id] = json }
        override fun remove(context: Context, ids: Collection<String>) { ids.forEach(preferences::remove) }
        override fun arm(context: Context, entry: PamScheduledNotifications.Entry) { alarms[entry.id] = entry.triggerAt }
        override fun disarm(context: Context, id: String) { alarms.remove(id) }
        override fun showMissed(context: Context, entry: PamScheduledNotifications.Entry) { shown += entry }
    }

    private companion object {
        const val NOW = 1_800_000_000_000L
    }
}
