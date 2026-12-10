package dev.pam.notifications

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * PamScheduledNotifications on a device: real preferences, AlarmManager and
 * notifications. A restart is simulated the way Android applies it to the
 * app: its alarms and PendingIntents are dropped, the preferences stay.
 */
@RunWith(AndroidJUnit4::class)
class ScheduledNotificationsInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val notifications get() = context.getSystemService(NotificationManager::class.java)
    private val ids = ArrayList<String>()

    @Before fun allowNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    @After fun cleanUp() {
        ids.forEach {
            PamScheduledNotifications.cancel(context, it)
            notifications.cancel(it.hashCode())
        }
    }

    @Test fun theRestoreReceiverGetsRestartAndUpdateFromTheSystemOnly() {
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            val receivers = context.packageManager.queryBroadcastReceivers(Intent(action).setPackage(context.packageName), 0)
            val receiver = receivers.singleOrNull { it.activityInfo.name == ScheduledNotificationsRestoreReceiver::class.java.name }
            assertNotNull(action, receiver)
            assertFalse(action, receiver!!.activityInfo.exported)
        }
    }

    @Test fun aRestartArmsTheFutureOneAgainAndShowsTheOverdueOneOnce() {
        val now = System.currentTimeMillis()
        val future = schedule(now + 4_000)
        val overdue = schedule(now + 500)
        restart(future, overdue)
        SystemClock.sleep(1_000)

        PamScheduledNotifications.restore(context, afterBoot = true)

        assertTrue("the overdue one is shown at once", posted(overdue))
        assertNull(stored(overdue))
        assertNotNull("the future one has an alarm again", alarm(future))
        assertFalse(posted(future))
        await("the re-armed alarm fires") { posted(future) && stored(future) == null }

        notifications.cancel(overdue.hashCode())
        PamScheduledNotifications.restore(context, afterBoot = true)
        SystemClock.sleep(500)
        assertFalse("a second restart does not show it again", posted(overdue))
    }

    @Test fun aCancelledOneNeitherFiresNorComesBackAfterARestart() {
        val id = schedule(System.currentTimeMillis() + 1_500)
        PamScheduledNotifications.cancel(context, id)
        restart(id)

        PamScheduledNotifications.restore(context, afterBoot = true)
        SystemClock.sleep(3_000)

        assertFalse(posted(id))
        assertNull(stored(id))
        assertNull(alarm(id))
    }

    @Test fun anAlarmThatFiresForgetsItsRecord() {
        val id = schedule(System.currentTimeMillis() + 1_000)
        assertNotNull(stored(id))
        await("the alarm fires") { posted(id) && stored(id) == null }
    }

    private fun schedule(triggerAt: Long): String {
        val id = "scheduled-${UUID.randomUUID()}"
        ids += id
        PamScheduledNotifications.schedule(
            context,
            PamScheduledNotifications.Entry(id, triggerAt, "Reminder", id, 2, """{"id":"$id"}""", ""),
        )
        return id
    }

    /** What a restart does to the app's alarms: gone, with their PendingIntents. */
    private fun restart(vararg ids: String) {
        for (id in ids) {
            alarm(id)?.let {
                context.getSystemService(AlarmManager::class.java).cancel(it)
                it.cancel()
            }
        }
    }

    private fun alarm(id: String): PendingIntent? = PendingIntent.getBroadcast(
        context,
        id.hashCode(),
        Intent().setComponent(ComponentName(context, NotificationReceiver::class.java)),
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun stored(id: String): String? = PamScheduledNotifications.platform.entries(context)[id]

    private fun posted(id: String): Boolean = notifications.activeNotifications.any { it.id == id.hashCode() }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 30_000
        while (!condition()) {
            assertTrue(what, SystemClock.elapsedRealtime() < deadline)
            SystemClock.sleep(100)
        }
    }
}
