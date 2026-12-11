package dev.pam.notifications

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The arm step of a real device restart, driven by scripts/emulator-reboot-scenario.sh:
 * it schedules here, runs `adb reboot` and checks the result from the shell
 * (notifications, the records file), so nothing of the test touches the app after the
 * restart. Skipped unless the instrumentation gets `-e pamRebootPhase arm`.
 */
@RunWith(AndroidJUnit4::class)
class ScheduledNotificationsRebootTest {
    @Test fun armBeforeARealRestart() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("run by scripts/emulator-reboot-scenario.sh", arguments.getString("pamRebootPhase") == "arm")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
        val armedAt = arguments.getString("armedAt")!!.toLong()
        val overdueAt = armedAt + arguments.getString("overdueSeconds")!!.toLong() * 1_000
        val futureAt = armedAt + arguments.getString("futureSeconds")!!.toLong() * 1_000
        for (id in IDS) PamScheduledNotifications.cancel(context, id)

        PamScheduledNotifications.schedule(context, entry(OVERDUE, overdueAt))
        PamScheduledNotifications.schedule(context, entry(FUTURE, futureAt))
        PamScheduledNotifications.schedule(context, entry(CANCELLED, overdueAt))
        PamScheduledNotifications.cancel(context, CANCELLED)

        val stored = PamScheduledNotifications.platform.entries(context)
        assertNotNull(stored[OVERDUE])
        assertNotNull(stored[FUTURE])
        assertEquals(setOf(OVERDUE, FUTURE), stored.keys.filter { it in IDS }.toSet())
    }

    private fun entry(id: String, triggerAt: Long) =
        PamScheduledNotifications.Entry(id, triggerAt, "QA $id", "reboot scenario", 3, """{"qa":"$id"}""", "")

    private companion object {
        // Ids and their String.hashCode() (the notification id) are fixed: the script greps them.
        const val OVERDUE = "qa-reboot-overdue" // 718621653
        const val FUTURE = "qa-reboot-future" // -650596370
        const val CANCELLED = "qa-reboot-cancelled" // 344806214
        val IDS = setOf(OVERDUE, FUTURE, CANCELLED)
    }
}
