package dev.pam.notifications

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Each PushRenderingRule presentation on a real system notification shade
 * (push-in/pam-team#37): what the system keeps of the posted notification is
 * asserted, and the expanded shade is saved as a PNG per presentation in the
 * runner's additional test output (pulled by Gradle into
 * build/outputs/connected_android_test_additional_output/).
 */
@RunWith(AndroidJUnit4::class)
class PresentationInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)

    @Before
    fun setUp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
        assumeTrue("notifications are blocked for the test app", NotificationManagerCompat.from(context).areNotificationsEnabled())
        manager.cancelAll()
        listOf("pam-push", "pam-37-activity").forEach(manager::deleteNotificationChannel)
        val files = File(context.filesDir, "pam-files").apply { mkdirs() }
        image(File(files, "pam-37-avatar.png"), 256, 256, Color.rgb(0xE5, 0x39, 0x35), circle = true)
        image(File(files, "pam-37-thumbnail.png"), 1200, 600, Color.rgb(0x1E, 0x88, 0xE5), circle = false)
    }

    @After
    fun tearDown() {
        instrumentation.uiAutomation.executeShellCommand("cmd statusbar collapse").close()
        PamPushRendering.clear(context)
        PamActiveRoute.setForeground(false)
        manager.cancelAll()
        listOf("pam-push", "pam-37-activity").forEach(manager::deleteNotificationChannel)
        File(context.filesDir, "pam-files").listFiles { file -> file.name.startsWith("pam-37-") }?.forEach(File::delete)
    }

    private fun image(file: File, width: Int, height: Int, color: Int, circle: Boolean) {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(if (circle) Color.WHITE else color)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = if (circle) color else Color.WHITE }
        canvas.drawCircle(width / 2f, height / 2f, minOf(width, height) / 3f, paint)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** The JSON PushRenderingRule::toArray() sends for a notification() rule. */
    private fun rule(type: String, style: JSONObject, channelId: String = "", suppress: JSONArray = JSONArray()) = JSONObject()
        .put("type", type).put("field", "type").put("kind", PamPushRendering.KIND_NOTIFICATION)
        .put("title", "{title}").put("body", "{body}").put("key", "{key}")
        .put("channelId", channelId).put("channelName", if (channelId.isEmpty()) "" else "Activity")
        .put("suppress", suppress)
        .put("reply", JSONObject.NULL).put("markRead", JSONObject.NULL).put("replyFailures", JSONObject.NULL)
        .put("style", style)

    private fun push(type: String, key: String, title: String): Boolean = PamPushRendering.render(
        context,
        "pam-37-$key",
        "",
        "",
        JSONObject()
            .put("type", type).put("key", key).put("title", title).put("body", "Sunset at the beach, 12 likes")
            .put("avatar", "pam-37-avatar.png").put("thumbnail", "pam-37-thumbnail.png")
            .toString(),
    )

    private fun posted(key: String): StatusBarNotification? {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) {
            manager.activeNotifications.firstOrNull { it.tag == PamPushRendering.Presentation(key = key).tag }?.let { return it }
            SystemClock.sleep(50)
        }
        return null
    }

    /** Expands the shade and keeps a PNG of it, named after the presentation. */
    private fun screenshot(name: String) {
        instrumentation.uiAutomation.executeShellCommand("cmd statusbar expand-notifications").close()
        SystemClock.sleep(1_500)
        val shot = instrumentation.uiAutomation.takeScreenshot()
        instrumentation.uiAutomation.executeShellCommand("cmd statusbar collapse").close()
        SystemClock.sleep(500)
        val directory = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
        if (shot == null || directory == null) {
            Log.i(LOG_TAG, "no screenshot for $name (bitmap=${shot != null}, additionalTestOutputDir=$directory)")
            return
        }
        val file = File(directory.apply { mkdirs() }, "presentation-api${Build.VERSION.SDK_INT}-$name.png")
        file.outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        Log.i(LOG_TAG, "screenshot ${file.absolutePath}")
    }

    @Test
    fun eachPresentationReachesTheSystemShade() {
        // 1. image(): BigPictureStyle (the newest notification is expanded at the top of the shade).
        PamPushRendering.register(context, rule("pam37-picture", JSONObject().put("image", "{thumbnail}")).toString())
        assertTrue(push("pam37-picture", "picture", "Ana posted a photo"))
        val picture = assertNotNull("image() notification was not posted", posted("picture"))
        val pictureExtras = picture.notification.extras
        assertTrue(
            "BigPictureStyle picture missing: ${pictureExtras.keySet()}",
            pictureExtras.containsKey(Notification.EXTRA_PICTURE) || pictureExtras.containsKey("android.pictureIcon"),
        )
        assertEquals("android.app.Notification\$BigPictureStyle", pictureExtras.getString(Notification.EXTRA_TEMPLATE))
        screenshot("1-image")
        manager.cancelAll()

        // 2. largeIcon() + color().
        PamPushRendering.register(
            context,
            rule("pam37-avatar", JSONObject().put("largeIcon", "{avatar}").put("color", "#20B8BD")).toString(),
        )
        assertTrue(push("pam37-avatar", "avatar", "Ana liked your post"))
        val avatar = assertNotNull("largeIcon() notification was not posted", posted("avatar")).notification
        assertNotNull("largeIcon() did not reach the system", avatar.getLargeIcon())
        assertEquals(Color.parseColor("#20B8BD"), avatar.color)
        screenshot("2-large-icon-color")
        manager.cancelAll()

        // 3. channel() options: kept by the system as created.
        val channelStyle = JSONObject()
            .put("color", "#E53935")
            .put("channel", JSONObject().put("description", "Likes and comments").put("vibrate", true).put("lights", true))
        PamPushRendering.register(context, rule("pam37-channel", channelStyle, channelId = "pam-37-activity").toString())
        assertTrue(push("pam37-channel", "channel", "Bia commented on your post"))
        assertEquals("pam-37-activity", assertNotNull(posted("channel")).notification.channelId)
        val channel = manager.getNotificationChannel("pam-37-activity")
        assertEquals("Likes and comments", channel.description)
        assertTrue(channel.shouldVibrate())
        assertTrue(channel.shouldShowLights())
        assertEquals(Color.parseColor("#E53935"), channel.lightColor)
        screenshot("3-channel")
        manager.cancelAll()

        // 4. Plain rule: big text, default accent.
        PamPushRendering.register(context, rule("pam37-plain", JSONObject()).toString())
        assertTrue(push("pam37-plain", "plain", "Weekly digest"))
        val plain = assertNotNull(posted("plain")).notification
        assertEquals("android.app.Notification\$BigTextStyle", plain.extras.getString(Notification.EXTRA_TEMPLATE))
        screenshot("4-plain")
        manager.cancelAll()

        // 5. suppressInForeground(): handled, nothing shown while the app is visible.
        PamPushRendering.register(
            context,
            rule("pam37-quiet", JSONObject(), suppress = JSONArray().put(JSONObject().put("foreground", true))).toString(),
        )
        PamActiveRoute.setForeground(true)
        assertTrue(push("pam37-quiet", "quiet", "Should not show"))
        SystemClock.sleep(1_000)
        assertTrue(manager.activeNotifications.none { it.tag == PamPushRendering.Presentation(key = "quiet").tag })
        PamActiveRoute.setForeground(false)
        assertTrue(push("pam37-quiet", "quiet", "Shown in the background"))
        assertNotNull("suppressInForeground() also hid the background push", posted("quiet"))
        screenshot("5-suppress-in-foreground-background")
    }

    private fun <T> assertNotNull(message: String, value: T?): T {
        org.junit.Assert.assertNotNull(message, value)
        return value!!
    }

    private fun <T> assertNotNull(value: T?): T = assertNotNull("notification was not posted", value)

    private companion object {
        const val LOG_TAG = "PamPresentationTest"
    }
}
