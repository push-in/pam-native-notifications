package dev.pam.notifications

import android.content.Context
import android.os.Bundle
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Conversations, inline reply and mark-as-read need
 * `"plugins": {"notifications": {"conversation": true}}` (push-in/pam-team#734).
 * The option's manifest fragment adds the meta-data this reads; iOS leaves the
 * code out of apps without it, so Android refuses the same calls.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConversationOptionRobolectricTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() {
        PamPushRendering.clear(context)
        option(null)
    }

    private fun option(enabled: Boolean?) {
        val info = shadowOf(context.packageManager).getInternalMutablePackageInfo(context.packageName).applicationInfo!!
        info.metaData = enabled?.let { Bundle().apply { putBoolean(PamNotificationOptions.CONVERSATION, it) } }
    }

    private val conversationRule = JSONObject()
        .put("type", "message").put("kind", PamPushRendering.KIND_CONVERSATION)
        .put("conversation", JSONObject().put("key", "{chat}"))
        .put("message", JSONObject().put("text", "{text}").put("sender", "{sender}"))

    private fun notificationRule() = JSONObject()
        .put("type", "5").put("kind", PamPushRendering.KIND_NOTIFICATION).put("title", "{title}")
        .put("reply", JSONObject.NULL).put("markRead", JSONObject.NULL).put("replyFailures", JSONObject.NULL)

    @Test
    fun withoutTheOptionConversationRulesAreRefused() {
        assertFalse(PamNotificationOptions.conversation(context))
        for (rule in listOf(
            conversationRule,
            JSONObject().put("type", "message").put("kind", PamPushRendering.KIND_DISMISS),
            notificationRule().put("reply", JSONObject().put("label", "Reply")),
            notificationRule().put("markRead", JSONObject().put("label", "Read")),
            notificationRule().put("replyFailures", JSONObject()),
        )) {
            val error = assertThrows(IllegalArgumentException::class.java) { PamPushRendering.register(context, rule.toString()) }
            assertEquals(PamNotificationOptions.CONVERSATION_OFF, error.message)
        }
        PamPushRendering.register(context, notificationRule().toString())
        option(false)
        assertThrows(IllegalArgumentException::class.java) { PamPushRendering.register(context, conversationRule.toString()) }
    }

    @Test
    fun withTheOptionConversationRulesRegisterAndOlderOnesStopRenderingWhenItIsOff() {
        option(true)
        assertTrue(PamNotificationOptions.conversation(context))
        PamPushRendering.register(context, conversationRule.toString())
        PamPushRendering.register(context, notificationRule().put("reply", JSONObject().put("label", "Reply")).toString())
        option(null)
        // The rule stored while the option was on no longer renders.
        assertFalse(PamPushRendering.render(context, "p1", "", "", """{"type":"message","chat":"c-1","text":"hi","sender":"Ana"}"""))
    }
}
