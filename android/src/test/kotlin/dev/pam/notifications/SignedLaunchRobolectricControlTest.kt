package dev.pam.notifications

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import dev.pam.nativeapp.HostEvents
import dev.pam.nativeapp.protocol.WireValue
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The positive control of ForgedLaunchRobolectricTest: an open button the
 * plugin signed itself (PamNotificationButtons.openLaunch) still calls its
 * endpoint with the stored token and reaches PHP, with a running app and with
 * a cold start, while the same launch with a swapped endpoint is dropped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SignedLaunchRobolectricControlTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val harness = LaunchAttackHarness(context)

    @Before
    fun setUp() {
        // openLaunch() targets the app's launcher activity, which a library test has to declare.
        val launcher = ComponentName(context.packageName, "dev.pam.notifications.TestLauncher")
        shadowOf(context.packageManager).addActivityIfNotPresent(launcher)
        shadowOf(context.packageManager).addIntentFilterForActivity(
            launcher,
            IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) },
        )
        harness.start()
    }

    @After
    fun tearDown() = harness.stop()

    private fun signed(): Intent {
        val button = JSONObject().put("id", "accept").put("label", "Accept").put("open", true)
            .put(
                "endpoint",
                JSONObject()
                    .put("url", "${harness.baseUrl}/invites/{invite_id}")
                    .put("headers", JSONObject().put("Authorization", "Bearer {storage:auth.token}")),
            )
        val target = PamNotificationButtons.Target(
            eventId = "evt-signed", title = "Invite", body = "Ana invited you", dataJson = """{"invite_id":"7"}""",
            deepLink = "myapp://invites/7", tag = null, notificationId = 7_007,
        )
        val intent = PamNotificationButtons.openLaunch(context, button, target)
        assertNotNull("launch intent (launcher activity registered)", intent)
        return intent!!
    }

    @Test
    fun aSignedOpenButtonStillSendsItsEndpointAndReachesPhp() {
        HostEvents.openedIntent(context, signed())
        assertEquals(
            listOf("POST /invites/7 Authorization=Bearer ${LaunchAttackHarness.TOKEN}"),
            harness.requestsAfter(1),
        )
        assertTrue(harness.pushEvents().any { it["id"] == WireValue.Text("evt-signed") })
    }

    @Test
    fun aSignedTapThatColdStartsTheAppIsTheLaunchNotification() {
        HostEvents.initialIntent(context, signed())
        assertEquals(
            listOf("POST /invites/7 Authorization=Bearer ${LaunchAttackHarness.TOKEN}"),
            harness.requestsAfter(1),
        )
        assertTrue(harness.pushEvents().any { it["id"] == WireValue.Text("evt-signed") })
    }

    @Test
    fun aSignedOpenWithASwappedEndpointIsDropped() {
        val tampered = signed().putExtra(
            "pam.notification.open.endpoint",
            JSONObject().put("url", "${harness.baseUrl}/steal?t={storage:auth.token}").toString(),
        )
        HostEvents.openedIntent(context, tampered)
        assertEquals(emptyList<String>(), harness.requestsAfter(0))
        assertTrue(harness.pushEvents().none { it["id"] == WireValue.Text("evt-signed") })
    }
}
