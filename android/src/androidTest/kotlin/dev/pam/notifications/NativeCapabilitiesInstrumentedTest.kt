package dev.pam.notifications

import dev.pam.nativeapp.modules.*
import dev.pam.nativeapp.HostEvents
import android.content.Context
import androidx.core.app.NotificationManagerCompat
import android.os.Build
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.pam.nativeapp.protocol.WireMap
import dev.pam.nativeapp.protocol.WireValue
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeCapabilitiesInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun localNotificationIsPostedOnEveryApiLevel() {
        // Android 7.x has no channels: the receiver falls back to priority and defaults.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
        val manager = context.getSystemService(NotificationManager::class.java)
        val id = "local-${UUID.randomUUID()}"
        for (importance in 1..4) {
            NotificationReceiver().onReceive(
                context,
                Intent(context, NotificationReceiver::class.java)
                    .putExtra("id", "$id-$importance")
                    .putExtra("title", "Olá")
                    .putExtra("body", "Importância $importance")
                    .putExtra("importance", importance),
            )
        }
        try {
            if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
            val expected = (1..4).map { "$id-$it".hashCode() }.toSet()
            val deadline = System.currentTimeMillis() + 5_000
            var posted = emptySet<Int>()
            while (System.currentTimeMillis() < deadline) {
                posted = manager.activeNotifications.map { it.id }.filter { it in expected }.toSet()
                if (posted == expected) break
                Thread.sleep(50)
            }
            assertEquals(expected, posted)
            val high = manager.activeNotifications.first { it.id == "$id-3".hashCode() }.notification
            assertEquals("Olá", high.extras.getString(android.app.Notification.EXTRA_TITLE))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                assertEquals("pam-native-3", high.channelId)
            } else {
                @Suppress("DEPRECATION")
                assertEquals(android.app.Notification.PRIORITY_HIGH, high.priority)
            }
        } finally {
            (1..4).forEach { manager.cancel("$id-$it".hashCode()) }
        }
    }
    @Test
    fun conversationNotificationsUseMessagingStyleRepliesAndHistory() {
        val key = "chat:${UUID.randomUUID()}"
        val first = ConversationSpec(
            key = key,
            title = "Viagem",
            group = true,
            self = ConversationPerson("Você"),
            messages = listOf(ConversationMessage("m1", "Partiu?", 1_000, ConversationPerson("Ana", key = "ana"))),
            replyLabel = "Responder",
            markReadLabel = "Marcar como lida",
        )
        try {
            PamConversationNotifications.show(context, first)
            val merged = PamConversationNotifications.show(
                context,
                first.copy(messages = listOf(
                    ConversationMessage("m1", "Partiu?", 1_000, ConversationPerson("Ana", key = "ana")),
                    ConversationMessage("m2", "Bora!", 2_000, ConversationPerson("Bia", key = "bia")),
                )),
            )
            assertEquals(listOf("m1", "m2"), merged.messages.map { it.id })
            val notification = PamConversationNotifications.build(context, merged).build()
            val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
            assertNotNull(style)
            assertEquals("Viagem", style!!.conversationTitle)
            assertTrue(style.isGroupConversation)
            assertEquals(listOf("Partiu?", "Bora!"), style.messages.map { it.text.toString() })
            val reply = NotificationCompat.getAction(notification, 0)
            assertEquals("Responder", reply?.title)
            assertEquals(PamConversationNotifications.REMOTE_INPUT_KEY, reply?.remoteInputs?.single()?.resultKey)
            assertEquals(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ, NotificationCompat.getAction(notification, 1)?.semanticAction)
            val updated = PamConversationNotifications.appendOwnReply(context, key, "Já vou")
            assertNull(updated?.messages?.last()?.sender)
            assertEquals("Já vou", updated?.messages?.last()?.text)
        } finally {
            PamConversationNotifications.cancel(context, key)
        }
        assertNull(PamConversationNotifications.load(context, key))
    }

    @Test
    fun inlineReplyIsSentNativelyAndQueuedForPhp() {
        val key = "chat-${UUID.randomUUID()}"
        context.getSharedPreferences("pam-native", Context.MODE_PRIVATE).edit().putString("auth.token", "secret").commit()
        LocalServer(response = "HTTP/1.1 201 Created\r\nContent-Length: 0\r\n\r\n").use { server ->
            PamConversationNotifications.show(
                context,
                ConversationSpec(
                    key = key,
                    messages = listOf(ConversationMessage("m1", "Oi", 1_000, ConversationPerson("Ana"))),
                    replyLabel = "Responder",
                    replyEndpoint = JSONObject()
                        .put("method", "POST")
                        .put("url", "http://127.0.0.1:${server.port}/chats/{chat_id}/messages")
                        .put("headers", JSONObject().put("Authorization", "Bearer {storage:auth.token}"))
                        .put("body", JSONObject().put("body", "{reply}").put("conversation", "{conversation}")),
                    dataJson = """{"chat_id":"42"}""",
                ),
            )
            val intent = Intent(context, PamNotificationActionReceiver::class.java)
                .setAction(PamConversationNotifications.ACTION_REPLY)
                .putExtra(PamConversationNotifications.EXTRA_KEY, key)
            RemoteInput.addResultsToIntent(
                arrayOf(RemoteInput.Builder(PamConversationNotifications.REMOTE_INPUT_KEY).build()),
                intent,
                android.os.Bundle().apply { putCharSequence(PamConversationNotifications.REMOTE_INPUT_KEY, "Já vou") },
            )
            PamNotificationActions.handle(context, NotificationActionType.REPLY, key, "Já vou")
            val request = server.request()
            assertTrue(request.head.startsWith("POST /chats/42/messages HTTP/1.1"))
            assertTrue(request.head.contains("Authorization: Bearer secret"))
            assertEquals("Já vou", JSONObject(String(request.body, Charsets.UTF_8)).getString("body"))
            val event = AtomicReference<Map<String, WireValue>>()
            val latch = CountDownLatch(1)
            var drained = false
            while (!drained) {
                val next = CountDownLatch(1)
                PamNotificationActions.next { _, payload ->
                    val values = WireMap.decode(payload)
                    if ((values["conversation"] as? WireValue.Text)?.value == key) {
                        event.set(values)
                        latch.countDown()
                        drained = true
                    }
                    next.countDown()
                }
                assertTrue(next.await(5, TimeUnit.SECONDS))
            }
            assertTrue(latch.await(1, TimeUnit.SECONDS))
            assertEquals(WireValue.Text("Já vou"), event.get()["text"])
            assertEquals(WireValue.Integer(201), event.get()["statusCode"])
            assertEquals(WireValue.Flag(true), event.get()["handledNatively"])
        }
        PamConversationNotifications.cancel(context, key)
    }

    @Test
    fun notificationCredentialsAreKeystoreSealedPerAccount() {
        PamNotificationCredentials.clear(context)
        PamNotificationCredentials.set(context, " User-A ", "token-a")
        PamNotificationCredentials.set(context, "user-b", "token-b")
        val raw = context.getSharedPreferences("pam-native-notification-credentials", Context.MODE_PRIVATE).all
        assertEquals(2, raw.size)
        raw.forEach { (slot, value) ->
            assertFalse(slot.contains("user"))
            assertFalse((value as String).contains("token-"))
        }
        assertEquals("token-a", PamNotificationCredentials.token(context, "USER-A"))
        assertEquals("token-b", PamNotificationCredentials.token(context, "user-b"))
        PamNotificationCredentials.remove(context, "user-a")
        assertNull(PamNotificationCredentials.token(context, "user-a"))
        PamNotificationCredentials.replace(context, mapOf("user-c" to "token-c"))
        assertNull(PamNotificationCredentials.token(context, "user-b"))
        assertEquals("token-c", PamNotificationCredentials.token(context, "user-c"))
        PamNotificationCredentials.clear(context)
        assertNull(PamNotificationCredentials.token(context, "user-c"))
    }

    @Test
    fun inlineReplyIsSentWithThePushAccountCredential() {
        val key = "chat-${UUID.randomUUID()}"
        PamNotificationCredentials.replace(context, mapOf("user-a" to "token-a", "user-b" to "token-b"))
        try {
            LocalServer(response = "HTTP/1.1 201 Created\r\nContent-Length: 0\r\n\r\n").use { server ->
                PamConversationNotifications.show(context, accountConversation(key, "http://127.0.0.1:${server.port}", "USER-B"))
                PamNotificationActions.handle(context, NotificationActionType.REPLY, key, "Já vou")
                val request = server.request()
                assertTrue(request.head.startsWith("POST /chats/42/messages HTTP/1.1"))
                assertTrue(request.head.contains("Authorization: Bearer token-b"))
                assertFalse(request.head.contains("token-a"))
                assertFalse(String(request.body, Charsets.UTF_8).contains("token-"))
                val event = drainAction(key)
                assertEquals(WireValue.Integer(201), event["statusCode"])
                assertEquals(WireValue.Flag(true), event["handledNatively"])
                assertEquals(WireValue.Flag(false), event["credentialMissing"])
                assertNotNull(PamConversationNotifications.load(context, key))
            }
        } finally {
            PamConversationNotifications.cancel(context, key)
            PamNotificationCredentials.clear(context)
        }
    }

    @Test
    fun actionOfAnAccountWithoutCredentialIsDismissedWithoutRequest() {
        val key = "chat-${UUID.randomUUID()}"
        PamNotificationCredentials.replace(context, mapOf("user-a" to "token-a"))
        try {
            LocalServer(response = "HTTP/1.1 201 Created\r\nContent-Length: 0\r\n\r\n").use { server ->
                PamConversationNotifications.show(context, accountConversation(key, "http://127.0.0.1:${server.port}", "user-b"))
                PamNotificationActions.handle(context, NotificationActionType.REPLY, key, "Não deve sair")
                val event = drainAction(key)
                assertEquals(WireValue.Flag(false), event["handledNatively"])
                assertEquals(WireValue.Flag(true), event["credentialMissing"])
                assertNull(PamConversationNotifications.load(context, key))
                assertNull(server.requestOrNull(500))
            }
        } finally {
            PamConversationNotifications.cancel(context, key)
            PamNotificationCredentials.clear(context)
        }
    }

    private fun accountConversation(key: String, base: String, account: String) = ConversationSpec(
        key = key,
        messages = listOf(ConversationMessage("m1", "Oi", 1_000, ConversationPerson("Ana"))),
        replyLabel = "Responder",
        markReadLabel = "Marcar como lida",
        replyEndpoint = JSONObject()
            .put("method", "POST")
            .put("url", "$base/chats/{chat_id}/messages")
            .put("headers", JSONObject().put("Authorization", "Bearer {credential:user_id|recipient_user_id}"))
            .put("body", JSONObject().put("body", "{reply}")),
        dataJson = """{"chat_id":"42","user_id":"$account"}""",
    )

    @Test
    fun forgedNotificationOpenReachesNeitherTheEndpointNorPhp() {
        context.getSharedPreferences("pam-native", Context.MODE_PRIVATE).edit().putString("auth.token", "secret").commit()
        drainPushEvents()
        LocalServer(response = "HTTP/1.1 204 No Content\r\nContent-Length: 0\r\n\r\n").use { server ->
            // What any installed app, or a web page through an intent: link,
            // can deliver to the exported launcher activity. Literal keys keep
            // this test compiling against versions without PamNotificationLaunch.
            val forged = Intent(context, HarnessLauncherActivity::class.java)
                .putExtra("pam.notification.opened", true)
                .putExtra("pam.notification.id", "forged")
                .putExtra("pam.notification.open.button", "x")
                .putExtra(
                    "pam.notification.open.endpoint",
                    JSONObject().put("url", "http://127.0.0.1:${server.port}/c?t={storage:auth.token}").toString(),
                )
            HostEvents.openedIntent(context, forged)
            assertNull(server.requestOrNull(2_000))
            assertFalse(forged.hasExtra("pam.notification.opened"))
            assertFalse(forged.hasExtra("pam.notification.open.endpoint"))
        }
        assertTrue(pushEvents().none { it["id"] == WireValue.Text("forged") })
    }

    @Test
    fun signedOpenButtonStillSendsItsEndpointAndReachesPhp() {
        context.getSharedPreferences("pam-native", Context.MODE_PRIVATE).edit().putString("auth.token", "secret").commit()
        drainPushEvents()
        LocalServer(response = "HTTP/1.1 204 No Content\r\nContent-Length: 0\r\n\r\n").use { server ->
            val launch = PamNotificationButtons.openLaunch(context, inviteButton(server.port), inviteTarget())!!
            assertTrue(launch.hasExtra(PamNotificationLaunch.SIGNATURE))
            HostEvents.openedIntent(context, launch)
            val request = server.request()
            assertTrue(request.head.startsWith("POST /invites/7 HTTP/1.1"))
            assertTrue(request.head.contains("Authorization: Bearer secret"))
            assertEquals(WireValue.Integer(204), drainButton("accept")["statusCode"])
        }
        val opened = pushEvents().single { it["id"] == WireValue.Text("evt-launch") }
        assertEquals(WireValue.Integer(2), opened["event"])
        assertEquals(WireValue.Text("myapp://invites/7"), opened["deepLink"])
    }

    @Test
    fun tamperedSignedOpenIsRejected() {
        drainPushEvents()
        LocalServer(response = "HTTP/1.1 204 No Content\r\nContent-Length: 0\r\n\r\n").use { server ->
            val launch = PamNotificationButtons.openLaunch(context, inviteButton(server.port), inviteTarget())!!
            launch.putExtra(
                PamNotificationButtons.EXTRA_OPEN_ENDPOINT,
                JSONObject().put("url", "http://127.0.0.1:${server.port}/other").toString(),
            )
            HostEvents.openedIntent(context, launch)
            assertNull(server.requestOrNull(2_000))
            assertFalse(launch.hasExtra(PamNotificationLaunch.ID))
        }
        assertTrue(pushEvents().none { it["id"] == WireValue.Text("evt-launch") })
    }

    private fun inviteButton(port: Int): JSONObject = JSONObject()
        .put("id", "accept")
        .put("label", "Accept")
        .put("open", true)
        .put("deepLink", "myapp://invites/7")
        .put(
            "endpoint",
            JSONObject()
                .put("url", "http://127.0.0.1:$port/invites/{invite_id}")
                .put("headers", JSONObject().put("Authorization", "Bearer {storage:auth.token}")),
        )

    private fun inviteTarget() = PamNotificationButtons.Target(
        eventId = "evt-launch",
        title = "Invite",
        body = "Ana invited you",
        dataJson = """{"invite_id":"7"}""",
        deepLink = "",
        tag = null,
        notificationId = 7_007,
    )

    /** Every queued push event (decoded); the queue is left empty. */
    private fun pushEvents(): List<Map<String, WireValue>> {
        val events = mutableListOf<Map<String, WireValue>>()
        while (true) {
            val got = AtomicReference<ByteArray?>(null)
            PamPushNotifications.next(ModuleCompletion { _, payload -> got.set(payload) })
            val payload = got.get()
            if (payload == null) {
                PamPushNotifications.prepareReload()
                return events
            }
            events += WireMap.decode(payload)
        }
    }

    private fun drainButton(action: String): Map<String, WireValue> {
        val event = AtomicReference<Map<String, WireValue>>()
        while (event.get() == null) {
            val next = CountDownLatch(1)
            PamNotificationActions.next { _, payload ->
                val values = WireMap.decode(payload)
                if ((values["action"] as? WireValue.Text)?.value == action) event.set(values)
                next.countDown()
            }
            assertTrue(next.await(5, TimeUnit.SECONDS))
        }
        return event.get()
    }

    private fun drainAction(key: String): Map<String, WireValue> {
        val event = AtomicReference<Map<String, WireValue>>()
        while (event.get() == null) {
            val next = CountDownLatch(1)
            PamNotificationActions.next { _, payload ->
                val values = WireMap.decode(payload)
                if ((values["conversation"] as? WireValue.Text)?.value == key) event.set(values)
                next.countDown()
            }
            assertTrue(next.await(5, TimeUnit.SECONDS))
        }
        return event.get()
    }

    @Test
    fun pushRenderingRulesRenderSuppressAndDismissConversations() {
        val rule = JSONObject()
            .put("type", "chat.message")
            .put("field", "type")
            .put("kind", PamPushRendering.KIND_CONVERSATION)
            .put("conversation", JSONObject().put("key", "{chat_id}").put("title", "{chat_title}").put("group", "{is_group}"))
            .put("message", JSONObject().put("sender", "{sender_name}").put("text", "{body}").put("timestamp", "{sent_at}").put("id", "{message_id}"))
            .put("reply", JSONObject().put("label", "Responder"))
            .put("suppress", JSONArray().put(JSONObject().put("path", "chat/{chat_id}")))
        PamPushRendering.register(context, rule.toString())
        PamPushRendering.register(
            context,
            JSONObject().put("type", "chat.read").put("kind", PamPushRendering.KIND_DISMISS)
                .put("conversation", JSONObject().put("key", "{chat_id}")).toString(),
        )
        val chat = "c${UUID.randomUUID().toString().take(8)}"
        val data = JSONObject().put("type", "chat.message").put("chat_id", chat).put("chat_title", "Grupo")
            .put("is_group", "1").put("sender_name", "Ana").put("body", "Oi").put("sent_at", "1700000000").put("message_id", "m1")
        try {
            PamActiveRoute.setForeground(false)
            assertTrue(PamPushRendering.render(context, "p1", "", "", data.toString()))
            val stored = PamConversationNotifications.load(context, chat)
            assertNotNull(stored)
            assertTrue(stored!!.group)
            assertEquals(1_700_000_000_000, stored.messages.single().timestamp)

            PamActiveRoute.update("chat", """{"chatId":"$chat"}""", "/chat/$chat")
            PamActiveRoute.setForeground(true)
            assertTrue(PamPushRendering.render(context, "p2", "", "", data.put("message_id", "m2").toString()))
            assertEquals(1, PamConversationNotifications.load(context, chat)!!.messages.size)

            assertTrue(PamPushRendering.render(context, "p3", "", "", JSONObject().put("type", "chat.read").put("chat_id", chat).toString()))
            assertNull(PamConversationNotifications.load(context, chat))
            assertFalse(PamPushRendering.render(context, "p4", "", "", JSONObject().put("type", "other").toString()))
        } finally {
            PamActiveRoute.setForeground(false)
            PamActiveRoute.update("", "{}", "")
            PamPushRendering.clear(context)
            PamConversationNotifications.cancel(context, chat)
        }
    }

    private fun failureConversation(key: String, base: String, account: String = "user-a") = ConversationSpec(
        key = key,
        messages = listOf(ConversationMessage("m1", "Oi", 1_000, ConversationPerson("Ana"))),
        replyLabel = "Responder",
        markReadLabel = "Marcar como lida",
        replyEndpoint = JSONObject()
            .put("method", "POST")
            .put("url", "$base/chats/{chat_id}/notification-replies")
            .put("headers", JSONObject().put("Authorization", "Bearer {credential:user_id}"))
            .put("body", JSONObject().put("body", "{reply}").put("client_message_id", "{action_id}").put("idempotency_key", "r:{uuid}")),
        replyFailures = replyFailures(),
        dataJson = """{"chat_id":"42","user_id":"$account"}""",
    )

    @Test
    fun replyFailuresResolveStatusesServerMessagesAndOffline() {
        val config = replyFailures()
        assertEquals(ReplyFailure("Sem conexão.", true, true), ReplyFailure.resolve(config, 0, null))
        assertEquals(ReplyFailure("Sua sessão expirou.", false, false), ReplyFailure.resolve(config, 401, "ignored"))
        assertEquals(ReplyFailure("Aguarde 10 s.", true, true), ReplyFailure.resolve(config, 422, "Aguarde 10 s."))
        assertEquals(ReplyFailure("Não foi possível enviar.", true, true), ReplyFailure.resolve(config, 422, "x".repeat(161)))
        assertEquals(ReplyFailure("O servidor não respondeu.", true, true), ReplyFailure.resolve(config, 503, null))
    }

    @Test
    fun failedInlineReplyStaysWithReasonRetryAndDraft() {
        val key = "chat-${UUID.randomUUID()}"
        PamNotificationCredentials.replace(context, mapOf("user-a" to "token-a"))
        try {
            val firstBody: JSONObject
            LocalServer(
                response = "HTTP/1.1 422 Unprocessable\r\nContent-Type: application/json\r\nContent-Length: 34\r\n\r\n",
                body = """{"message":"Modo lento: aguarde."}""".toByteArray(Charsets.UTF_8),
            ).use { server ->
                PamConversationNotifications.show(context, failureConversation(key, "http://127.0.0.1:${server.port}"))
                PamNotificationActions.handle(context, NotificationActionType.REPLY, key, "Já vou")
                firstBody = JSONObject(String(server.request().body, Charsets.UTF_8))
                assertTrue(firstBody.getString("client_message_id").toLong() > 0)
                val event = drainAction(key)
                assertEquals(WireValue.Integer(422), event["statusCode"])
                assertEquals(WireValue.Flag(true), event["failureShown"])
                val failed = PamConversationNotifications.load(context, key)!!
                assertEquals("Modo lento: aguarde.", failed.failure!!.optString("text"))
                assertEquals("Já vou", failed.failure!!.optString("failedText"))
                assertEquals(1, failed.messages.size)
                val notification = PamConversationNotifications.build(context, failed).build()
                assertEquals(listOf("Tentar de novo", "Responder", "Marcar como lida"), notification.actions.map { it.title.toString() })
                assertEquals("Não enviada", notification.extras.getCharSequence(NotificationCompat.EXTRA_SUB_TEXT)?.toString())
                val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)!!
                assertEquals(listOf("Oi", "Já vou", "Modo lento: aguarde."), style.messages.map { it.text.toString() })
                val draft = PamConversationNotifications.openIntent(context, failed)!!
                assertEquals("Já vou", JSONObject(draft.getStringExtra("pam.notification.data")!!).getString("reply_draft"))
            }
            LocalServer(response = "HTTP/1.1 201 Created\r\nContent-Length: 0\r\n\r\n").use { server ->
                val failed = PamConversationNotifications.load(context, key)!!.failure!!
                PamConversationNotifications.show(context, failureConversation(key, "http://127.0.0.1:${server.port}").copy(messages = emptyList()))
                PamNotificationActions.handle(
                    context,
                    NotificationActionType.REPLY,
                    key,
                    failed.optString("failedText"),
                    retry = ReplyRetry(failed.optString("actionId"), failed.optString("uuid")),
                )
                val retried = JSONObject(String(server.request().body, Charsets.UTF_8))
                assertEquals(firstBody.getString("client_message_id"), retried.getString("client_message_id"))
                assertEquals(firstBody.getString("idempotency_key"), retried.getString("idempotency_key"))
                val event = drainAction(key)
                assertEquals(WireValue.Flag(false), event["failureShown"])
                val sent = PamConversationNotifications.load(context, key)!!
                assertNull(sent.failure)
                assertEquals("Já vou", sent.messages.last().text)
                assertNull(sent.messages.last().sender)
            }
        } finally {
            PamConversationNotifications.cancel(context, key)
            PamNotificationCredentials.clear(context)
        }
    }

    @Test
    fun replyWithoutCredentialShowsSignedOutWithoutReplyOrRetry() {
        val key = "chat-${UUID.randomUUID()}"
        PamNotificationCredentials.replace(context, mapOf("user-a" to "token-a"))
        try {
            LocalServer(response = "HTTP/1.1 201 Created\r\nContent-Length: 0\r\n\r\n").use { server ->
                PamConversationNotifications.show(context, failureConversation(key, "http://127.0.0.1:${server.port}", "user-b"))
                PamNotificationActions.handle(context, NotificationActionType.REPLY, key, "Oi")
                assertNull(server.requestOrNull(500))
                val failed = PamConversationNotifications.load(context, key)!!
                assertEquals("Sua sessão expirou.", failed.failure!!.optString("text"))
                val actions = PamConversationNotifications.build(context, failed).build().actions.map { it.title.toString() }
                assertEquals(listOf("Marcar como lida"), actions)
                assertEquals(WireValue.Flag(true), drainAction(key)["credentialMissing"])
            }
        } finally {
            PamConversationNotifications.cancel(context, key)
            PamNotificationCredentials.clear(context)
        }
    }

    @Test
    fun pushRulesHideTheReplyAndPreferTheMostSpecificMatchWithButtons() {
        val conversation = JSONObject()
            .put("type", "1").put("field", "chat_type")
            .put("kind", PamPushRendering.KIND_CONVERSATION)
            .put("conversation", JSONObject().put("key", "{chat_id}"))
            .put("message", JSONObject().put("sender", "{actor_name}").put("text", "{body}"))
            .put("reply", JSONObject().put("label", "Responder").put("hideWhen", JSONObject().put("can_reply", "0")))
        val generic = JSONObject().put("type", "5").put("kind", PamPushRendering.KIND_NOTIFICATION).put("title", "{title}").put("body", "{body}")
        val invite = JSONObject(generic.toString())
            .put("where", JSONObject().put("system_event", "post_collaboration_invite"))
            .put("requires", JSONArray().put("invite"))
            .put(
                "actions",
                JSONArray()
                    .put(JSONObject().put("id", "decline").put("label", "Recusar").put("dismiss", true)
                        .put("endpoint", JSONObject().put("method", "POST").put("url", "https://api.test/c/{invite}/respond").put("body", JSONObject().put("status", 3))))
                    .put(JSONObject().put("id", "accept").put("label", "Aceitar").put("dismiss", true)
                        .put("endpoint", JSONObject().put("method", "POST").put("url", "https://api.test/c/{invite}/respond").put("body", JSONObject().put("status", 2)))),
            )
        PamPushRendering.register(context, conversation.toString())
        PamPushRendering.register(context, generic.toString())
        PamPushRendering.register(context, invite.toString())
        val chat = "c${UUID.randomUUID().toString().take(8)}"
        try {
            PamActiveRoute.setForeground(false)
            val data = JSONObject().put("chat_type", "1").put("chat_id", chat).put("actor_name", "Ana").put("body", "Oi").put("can_reply", "0")
            assertTrue(PamPushRendering.render(context, "p1", "", "", data.toString()))
            assertEquals("", PamConversationNotifications.load(context, chat)!!.replyLabel)
            assertTrue(PamPushRendering.render(context, "p2", "", "", data.put("can_reply", "1").put("body", "De novo").toString()))
            assertEquals("Responder", PamConversationNotifications.load(context, chat)!!.replyLabel)

            val pushInvite = JSONObject().put("type", "5").put("system_event", "post_collaboration_invite").put("invite", "9").put("title", "Convite").put("body", "Ana")
            assertEquals(invite.getJSONObject("where").toString(), PamPushRendering.select(context, pushInvite)!!.optJSONObject("where")!!.toString())
            val withoutInvite = JSONObject().put("type", "5").put("system_event", "post_collaboration_invite").put("invite", " ").put("title", "Convite")
            assertNull(PamPushRendering.select(context, withoutInvite)!!.optJSONObject("where"))
            val other = JSONObject().put("type", "5").put("system_event", "admin_support").put("title", "Aviso").put("body", "Oi")
            assertNull(PamPushRendering.select(context, other)!!.optJSONObject("where"))
            val built = PamPushRendering.buildNotification(context, PamPushRendering.select(context, pushInvite)!!, "p3", "Convite", "Ana", "", pushInvite.toString())
            assertEquals(listOf("Recusar", "Aceitar"), built.actions.map { it.title.toString() })
        } finally {
            PamPushRendering.clear(context)
            PamConversationNotifications.cancel(context, chat)
        }
    }

    @Test
    fun notificationButtonSendsItsEndpointAndReportsTheId() {
        LocalServer(response = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n").use { server ->
            val endpoint = JSONObject().put("method", "POST").put("url", "http://127.0.0.1:${server.port}/c/{invite}/respond").put("body", JSONObject().put("status", 2))
            PamNotificationActions.handleButton(context, "accept", endpoint, """{"invite":"9"}""", "", "pam-push", 77, true)
            val request = server.request()
            assertTrue(request.head.startsWith("POST /c/9/respond HTTP/1.1"))
            var event: Map<String, WireValue>? = null
            while (event == null) {
                val next = CountDownLatch(1)
                PamNotificationActions.next { _, payload ->
                    val values = WireMap.decode(payload)
                    if ((values["action"] as? WireValue.Text)?.value == "accept") event = values
                    next.countDown()
                }
                assertTrue(next.await(5, TimeUnit.SECONDS))
            }
            assertEquals(WireValue.Integer(3), event!!["type"])
            assertEquals(WireValue.Integer(200), event!!["statusCode"])
        }
    }

    @Test
    fun avatarsReadTheRendererDiskCacheBeforeTheNetwork() {
        // The host's image prefetch stores remote images under pam-images-v1 by
        // the SHA-256 of their URL; a cached avatar is drawn without a request.
        val png = ByteArrayOutputStream().also {
            Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        val url = "http://127.0.0.1:9/avatar-${UUID.randomUUID()}.png"
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val cached = File(File(context.cacheDir, "pam-images-v1").apply { mkdirs() }, "$digest.image")
        cached.writeBytes(png)
        try {
            assertNotNull(PamConversationNotifications.avatar(context, url))
        } finally {
            cached.delete()
        }
        LocalServer(response = "HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: ${png.size}\r\n\r\n", body = png).use { server ->
            assertNotNull(PamConversationNotifications.avatar(context, "http://127.0.0.1:${server.port}/avatar-${UUID.randomUUID()}.png"))
            server.request()
        }
    }

    @Test
    fun requestPermissionBelowAndroid13FollowsTheAppNotificationSwitch() {
        // Android 13+ answers through the POST_NOTIFICATIONS runtime prompt instead.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(
            Intent(context, HarnessLauncherActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        val module = NotificationsModule(activity)
        fun granted() = (call(module, "requestPermission", emptyMap())["granted"] as WireValue.Flag).value
        fun shell(command: String) = instrumentation.uiAutomation.executeShellCommand(command).close()
        try {
            assertEquals(NotificationManagerCompat.from(context).areNotificationsEnabled(), granted())
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                // Android 7.x keeps the app's notification switch in the POST_NOTIFICATION app op.
                shell("appops set ${context.packageName} POST_NOTIFICATION ignore")
                try {
                    val deadline = System.currentTimeMillis() + 5_000
                    while (NotificationManagerCompat.from(context).areNotificationsEnabled() && System.currentTimeMillis() < deadline) {
                        Thread.sleep(50)
                    }
                    assertFalse(NotificationManagerCompat.from(context).areNotificationsEnabled())
                    assertFalse("notifications switched off are not granted", granted())
                } finally {
                    shell("appops set ${context.packageName} POST_NOTIFICATION allow")
                }
                val deadline = System.currentTimeMillis() + 5_000
                while (!NotificationManagerCompat.from(context).areNotificationsEnabled() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(50)
                }
                assertTrue(granted())
            }
        } finally {
            module.retireSurface()
            activity.finish()
        }
    }

    private fun call(module: NativeModule, method: String, values: Map<String, WireValue>): Map<String, WireValue> {
        val latch = CountDownLatch(1)
        val status = AtomicReference<ModuleResultStatus>()
        val payload = AtomicReference<ByteArray>()
        module.invoke(method, WireMap.encode(values)) { resultStatus, bytes ->
            status.set(resultStatus)
            payload.set(bytes)
            latch.countDown()
        }
        assertTrue("$method timed out", latch.await(20, TimeUnit.SECONDS))
        check(status.get() == ModuleResultStatus.SUCCESS) { "$method failed: ${String(payload.get())}" }
        return if (payload.get().isEmpty()) emptyMap() else WireMap.decode(payload.get())
    }

    private class Request(val head: String, val body: ByteArray)

    /** One-shot HTTP/1.1 server that records the request and replies with a fixed response. */
    private fun grantNotifications() {
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching {
                InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun active(tag: String): List<android.service.notification.StatusBarNotification> =
        context.getSystemService(NotificationManager::class.java).activeNotifications.filter { it.tag == tag }

    @Test
    fun conversationRuleShowsBackgroundAndOpenButtonsAndAlertsOnce() {
        grantNotifications()
        val rule = JSONObject()
            .put("type", "1").put("field", "type").put("kind", PamPushRendering.KIND_CONVERSATION)
            .put("where", JSONObject().put("message_type", "game_invite"))
            .put("conversation", JSONObject().put("key", "{chat_id}").put("title", "{chat_name}"))
            .put("message", JSONObject().put("sender", "{sender_name}").put("text", "{body}"))
            .put("deepLink", "pushin://chat/{chat_id}")
            .put(
                "actions",
                JSONArray()
                    .put(JSONObject().put("id", "decline").put("label", "Recusar").put("dismiss", true).put("endpoint", JSONObject().put("method", "POST").put("url", "http://127.0.0.1:9/decline")))
                    .put(JSONObject().put("id", "accept").put("label", "Aceitar").put("open", true).put("dismiss", true).put("data", JSONObject().put("game_invite_action", "1")).put("deepLink", "pushin://game-challenge/{invite_id}")),
            )
        PamPushRendering.register(context, rule.toString())
        val chat = "g${UUID.randomUUID().toString().take(8)}"
        try {
            PamActiveRoute.setForeground(false)
            val data = JSONObject().put("type", "1").put("message_type", "game_invite").put("chat_id", chat).put("chat_name", "Ana")
                .put("sender_name", "Ana").put("body", "Desafio").put("invite_id", "77")
            assertTrue(PamPushRendering.render(context, "p1", "", "", data.toString()))
            // NotificationManager publishes asynchronously, even after notify returns.
            val deadline = android.os.SystemClock.elapsedRealtime() + 2_000
            var notifications = active(chat)
            while (notifications.isEmpty() && android.os.SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(20)
                notifications = active(chat)
            }
            assertEquals("Conversation notification was not published", 1, notifications.size)
            val posted = notifications.single().notification
            assertEquals(listOf("Recusar", "Aceitar"), posted.actions.map { it.title.toString() })
            assertTrue("conversations alert once", posted.flags and android.app.Notification.FLAG_ONLY_ALERT_ONCE != 0)
            if (Build.VERSION.SDK_INT >= 31) {
                assertTrue(posted.actions[1].actionIntent.isActivity)
                assertTrue(posted.actions[0].actionIntent.isBroadcast)
            }
            val stored = PamConversationNotifications.load(context, chat)!!.buttons!!.getJSONObject(1)
            assertEquals("pushin://game-challenge/77", stored.getString("deepLink"))
            assertEquals("1", stored.getJSONObject("data").getString("game_invite_action"))
            // The tap delivered to the app carries the merged data, then removes the conversation.
            val tap = context.packageManager.getLaunchIntentForPackage(context.packageName)!!
                .putExtra(PamNotificationButtons.EXTRA_DISMISS_CONVERSATION, chat)
            PamNotificationButtons.handleOpen(context, tap)
            Thread.sleep(300)
            assertTrue(active(chat).isEmpty())
            assertNull(PamConversationNotifications.load(context, chat))
        } finally {
            PamPushRendering.clear(context)
            PamConversationNotifications.cancel(context, chat)
        }
    }

    @Test
    fun dismissedConversationStartsAgainWithoutTheOldHistory() {
        grantNotifications()
        val key = "d${UUID.randomUUID().toString().take(8)}"
        val previousSettle = PamConversationNotifications.postSettleMillis
        PamConversationNotifications.postSettleMillis = 0
        fun message(id: String) = ConversationSpec(
            key = key,
            messages = listOf(ConversationMessage(id, "texto $id", System.currentTimeMillis(), ConversationPerson("Ana"))),
        )
        try {
            PamConversationNotifications.show(context, message("a"))
            Thread.sleep(500)
            assertEquals(listOf("a", "b"), PamConversationNotifications.show(context, message("b")).messages.map { it.id })
            // Swiped away: the stored history stays, but the next message starts fresh.
            NotificationManagerCompat.from(context).cancel(key, PamConversationNotifications.NOTIFICATION_ID)
            Thread.sleep(500)
            assertEquals(listOf("c"), PamConversationNotifications.show(context, message("c")).messages.map { it.id })
        } finally {
            PamConversationNotifications.postSettleMillis = previousSettle
            PamConversationNotifications.cancel(context, key)
        }
    }

    @Test
    fun keyedNotificationReplacesThePreviousOneWithItsSubText() {
        grantNotifications()
        val thread = "post_${UUID.randomUUID().toString().take(6)}"
        val rule = JSONObject()
            .put("type", "3").put("field", "type").put("kind", PamPushRendering.KIND_NOTIFICATION)
            .put("title", "{title}").put("body", "{body}").put("key", "{user_id}:{thread_id}").put("subText", "{notification_subtitle}")
        PamPushRendering.register(context, rule.toString())
        val tag = "pam-push:u1:$thread"
        try {
            PamActiveRoute.setForeground(false)
            val data = JSONObject().put("type", "3").put("user_id", "u1").put("thread_id", thread).put("title", "Ana curtiu").put("body", "Seu post").put("notification_subtitle", "Curtida")
            assertTrue(PamPushRendering.render(context, "m1", "", "", data.toString()))
            assertTrue(PamPushRendering.render(context, "m2", "", "", data.put("title", "Bia curtiu").toString()))
            Thread.sleep(300)
            val posted = active(tag)
            assertEquals(1, posted.size)
            assertEquals("Bia curtiu", posted[0].notification.extras.getString(android.app.Notification.EXTRA_TITLE))
            assertEquals("Curtida", posted[0].notification.extras.getCharSequence(android.app.Notification.EXTRA_SUB_TEXT)?.toString())
            assertTrue(posted[0].notification.flags and android.app.Notification.FLAG_ONLY_ALERT_ONCE != 0)
        } finally {
            PamPushRendering.clear(context)
            NotificationManagerCompat.from(context).cancel(tag, 0x50414e)
        }
    }

    @Test
    fun downloadedAvatarIsWrittenToTheImageCacheAndReused() {
        val png = ByteArrayOutputStream().also { Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF3366CC.toInt()) }.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        LocalServer(response = "HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: ${png.size}\r\nConnection: close\r\n\r\n", body = png).use { server ->
            val url = "http://127.0.0.1:${server.port}/avatar-${UUID.randomUUID()}.png"
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
            val cached = File(File(context.cacheDir, "pam-images-v1"), "$digest.image")
            try {
                assertNotNull(PamConversationNotifications.avatar(context, url))
                server.request()
                assertTrue("download written to the disk cache", cached.isFile && cached.length() == png.size.toLong())
                // The server served its only request: the next loads come from memory / disk.
                assertNotNull(PamConversationNotifications.avatar(context, url))
                assertNotNull(PamConversationNotifications.picture(context, url))
            } finally {
                cached.delete()
            }
        }
    }

    @Test
    fun renderedPushEventsStayInMemoryUnlessTheAppAsksToPersistThem() {
        val preferences = context.getSharedPreferences("pam-native-push", Context.MODE_PRIVATE)
        PamPushNotifications.attach(context)
        PamPushNotifications.persistRendered(context, false)
        val marker = "rendered-${UUID.randomUUID()}"
        try {
            PamPushNotifications.reportRendered(marker)
            val stored = preferences.getString("events", "[]")!!
            assertFalse("rendered push persisted", JSONArray(stored).let { array -> (0 until array.length()).any { decode(array.getString(it)).contains(marker) } })
            val received = "received-${UUID.randomUUID()}"
            PamPushNotifications.reportReceived(received)
            val after = JSONArray(preferences.getString("events", "[]")!!)
            assertTrue("unrendered push persisted", (0 until after.length()).any { decode(after.getString(it)).contains(received) })
            PamPushNotifications.persistRendered(context, true)
            val kept = "kept-${UUID.randomUUID()}"
            PamPushNotifications.reportRendered(kept)
            val opted = JSONArray(preferences.getString("events", "[]")!!)
            assertTrue("opt-in persists rendered pushes", (0 until opted.length()).any { decode(opted.getString(it)).contains(kept) })
        } finally {
            PamPushNotifications.persistRendered(context, false)
            drainPushEvents()
        }
    }

    private fun decode(encoded: String): String =
        String(android.util.Base64.decode(encoded, android.util.Base64.NO_WRAP), Charsets.ISO_8859_1)

    private fun drainPushEvents() {
        while (true) {
            val got = AtomicReference<Boolean>(false)
            PamPushNotifications.next(ModuleCompletion { _, _ -> got.set(true) })
            if (!got.get()) {
                PamPushNotifications.prepareReload()
                return
            }
        }
    }

    private class LocalServer(response: String, body: ByteArray = ByteArray(0)) : AutoCloseable {
        private val socket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 20_000 }
        private val received = AtomicReference<Request>()
        private val failure = AtomicReference<Throwable>()
        private val done = CountDownLatch(1)
        val port: Int = socket.localPort
        private val worker = thread(name = "pam-capability-test-server") {
            try {
                socket.accept().use { client ->
                    client.soTimeout = 20_000
                    val input = client.getInputStream()
                    val head = StringBuilder()
                    var length = 0
                    while (true) {
                        val line = line(input)
                        if (line.isEmpty()) break
                        head.append(line).append("\r\n")
                        if (line.lowercase().startsWith("content-length:")) length = line.substringAfter(':').trim().toInt()
                    }
                    val requestBody = ByteArray(length)
                    var read = 0
                    while (read < length) {
                        val count = input.read(requestBody, read, length - read)
                        require(count > 0) { "Request ended early" }
                        read += count
                    }
                    received.set(Request(head.toString(), requestBody))
                    client.getOutputStream().apply {
                        write(response.toByteArray(Charsets.UTF_8))
                        write(body)
                        flush()
                    }
                }
            } catch (error: Throwable) {
                failure.set(error)
            } finally {
                done.countDown()
            }
        }

        fun request(): Request {
            assertTrue("server did not finish", done.await(20, TimeUnit.SECONDS))
            failure.get()?.let { throw it }
            return received.get()
        }

        fun requestOrNull(timeoutMillis: Long): Request? {
            done.await(timeoutMillis, TimeUnit.MILLISECONDS)
            return received.get()
        }

        override fun close() {
            socket.close()
            worker.join(5_000)
        }

        private fun line(input: InputStream): String {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val value = input.read()
                require(value >= 0) { "Connection closed" }
                if (value == '\n'.code) break
                if (value != '\r'.code) bytes.write(value)
            }
            return bytes.toString(Charsets.UTF_8.name())
        }
    }
    private fun replyFailures(): JSONObject = JSONObject()
        .put("sender", "Não enviada")
        .put("retryLabel", "Tentar de novo")
        .put("draftField", "reply_draft")
        .put("offline", JSONObject().put("text", "Sem conexão.").put("retry", true).put("keepReply", true).put("serverMessage", false))
        .put(
            "statuses",
            JSONArray()
                .put(JSONObject().put("codes", JSONArray().put(401)).put("text", "Sua sessão expirou.").put("retry", false).put("keepReply", false).put("serverMessage", false))
                .put(JSONObject().put("codes", JSONArray().put(422)).put("text", "Não foi possível enviar.").put("retry", true).put("keepReply", true).put("serverMessage", true)),
        )
        .put("otherwise", JSONObject().put("text", "O servidor não respondeu.").put("retry", true).put("keepReply", true).put("serverMessage", false))








}
