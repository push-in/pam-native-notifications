package dev.pam.notifications

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.core.graphics.createBitmap
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * What PushRenderingRule::color(), largeIcon(), image(), the channel() options
 * and suppressInForeground() do to the notification a push renders
 * (push-in/pam-team#37). Images come from the app's private `pam-files`, so the
 * test needs no network; NATIVE graphics decodes them for real.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PresentationRobolectricTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)

    @Before
    fun setUp() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val files = File(context.filesDir, "pam-files").apply { mkdirs() }
        png(File(files, "avatar.png"), 256, 256, Color.RED)
        png(File(files, "thumbnail.png"), 1200, 600, Color.BLUE)
    }

    @After
    fun tearDown() {
        PamPushRendering.clear(context)
        PamActiveRoute.setForeground(false)
        manager.cancelAll()
        File(context.filesDir, "pam-files").deleteRecursively()
    }

    private fun png(file: File, width: Int, height: Int, color: Int) {
        val bitmap = createBitmap(width, height).apply { eraseColor(color) }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** The JSON PushRenderingRule::toArray() sends for a notification() rule. */
    private fun rule(type: String, style: JSONObject, channelId: String = "", suppress: JSONArray? = null) = JSONObject()
        .put("type", type).put("field", "type").put("kind", PamPushRendering.KIND_NOTIFICATION)
        .put("title", "{title}").put("body", "{body}")
        .put("channelId", channelId).put("channelName", if (channelId.isEmpty()) "" else "Activity")
        .put("suppress", suppress ?: JSONArray())
        .put("reply", JSONObject.NULL).put("markRead", JSONObject.NULL).put("replyFailures", JSONObject.NULL)
        .put("style", style)

    private fun render(type: String, id: String, extra: String = ""): Boolean = PamPushRendering.render(
        context,
        id,
        "",
        "",
        """{"type":"$type","title":"Ana liked your post","body":"Sunset at the beach","avatar":"avatar.png","thumbnail":"thumbnail.png"$extra}""",
    )

    private fun posted(): List<Notification> = shadowOf(manager).allNotifications

    @Test
    fun colorLargeIconAndBigPictureReachTheNotification() {
        PamPushRendering.register(
            context,
            rule(
                "like",
                JSONObject().put("color", "#20B8BD").put("largeIcon", "{avatar}").put("image", "{thumbnail}"),
            ).toString(),
        )
        assertTrue(render("like", "p-1"))
        val notification = posted().single()
        assertEquals(Color.parseColor("#20B8BD"), notification.color)
        val largeIcon = notification.getLargeIcon()
        assertNotNull("largeIcon() must set the large icon", largeIcon)
        val picture = notification.extras.getParcelable(Notification.EXTRA_PICTURE, Bitmap::class.java)
        assertNotNull("image() must expand as BigPictureStyle", picture)
        // Decoded with the aspect ratio kept (Android may still shrink it when posting).
        assertEquals("picture ${picture!!.width}x${picture.height}", 2, picture.width / picture.height)
        assertTrue("picture ${picture.width}x${picture.height}", picture.width in 360..1200)
        assertEquals("Ana liked your post", notification.extras.getString(Notification.EXTRA_TITLE_BIG))
        assertEquals("Sunset at the beach", notification.extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)?.toString())
    }

    @Test
    fun withoutAnImageTheBodyExpandsAsBigTextAndMissingImagesAreSkipped() {
        PamPushRendering.register(context, rule("plain", JSONObject()).toString())
        assertTrue(render("plain", "p-2"))
        val plain = posted().single()
        assertEquals("Sunset at the beach", plain.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString())
        assertFalse(plain.extras.containsKey(Notification.EXTRA_PICTURE))
        assertNull(plain.getLargeIcon())
        assertEquals(Notification.COLOR_DEFAULT, plain.color)

        manager.cancelAll()
        // An image that does not load never drops the push: it falls back to big text.
        PamPushRendering.register(
            context,
            rule("broken", JSONObject().put("largeIcon", "{missing}").put("image", "{missing}")).toString(),
        )
        assertTrue(render("broken", "p-3", ""","missing":"nowhere.png""""))
        val broken = posted().single()
        assertNull(broken.getLargeIcon())
        assertFalse(broken.extras.containsKey(Notification.EXTRA_PICTURE))
        assertEquals("Sunset at the beach", broken.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString())
    }

    @Test
    fun channelOptionsApplyOnlyWhenAndroidCreatesTheChannel() {
        val style = JSONObject()
            .put("color", "#20B8BD")
            .put("channel", JSONObject().put("description", "Likes and comments").put("vibrate", true).put("lights", true))
        PamPushRendering.register(context, rule("like", style, channelId = "activity").toString())
        assertTrue(render("like", "p-4"))
        val channel = manager.getNotificationChannel("activity")
        assertEquals("Activity", channel.name)
        assertEquals("Likes and comments", channel.description)
        assertTrue(channel.shouldVibrate())
        assertTrue(channel.shouldShowLights())
        assertEquals(Color.parseColor("#20B8BD"), channel.lightColor)
        assertEquals("activity", posted().single().channelId)

        // Android keeps a channel as it was created (and as the user changed it):
        // new options under the same id change nothing.
        manager.deleteNotificationChannel("other")
        manager.createNotificationChannel(NotificationChannel("other", "Other", NotificationManager.IMPORTANCE_LOW))
        PamPushRendering.register(context, rule("comment", style, channelId = "other").toString())
        assertTrue(render("comment", "p-5"))
        val kept = manager.getNotificationChannel("other")
        assertNull(kept.description)
        assertFalse(kept.shouldVibrate())
        assertFalse(kept.shouldShowLights())
        assertEquals(NotificationManager.IMPORTANCE_LOW, kept.importance)
    }

    @Test
    fun suppressInForegroundSkipsThePushOnlyWhileTheAppIsVisible() {
        PamPushRendering.register(
            context,
            rule("like", JSONObject(), suppress = JSONArray().put(JSONObject().put("foreground", true))).toString(),
        )
        PamActiveRoute.setForeground(true)
        // Handled (PushMessage::$rendered), but nothing is shown.
        assertTrue(render("like", "p-6"))
        assertTrue(posted().isEmpty())
        PamActiveRoute.setForeground(false)
        assertTrue(render("like", "p-7"))
        assertEquals(1, posted().size)
    }
}
