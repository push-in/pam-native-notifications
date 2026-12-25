package dev.pam.notifications

import android.app.Application
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Looper
import com.sun.net.httpserver.HttpServer
import dev.pam.nativeapp.push.BackgroundPush
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

/** PushRenderingRule::deliveredEndpoint(): a push that arrives is acknowledged once, without PHP. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PushDeliveryRobolectricTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val scheduler: JobScheduler get() = context.getSystemService(JobScheduler::class.java)
    private val requests = CopyOnWriteArrayList<PushReceipt>()
    private var status = 204

    private val plain = object : PamNotificationCredentials.Sealer {
        override fun seal(plain: ByteArray) = plain
        override fun open(sealed: ByteArray) = sealed
    }
    private val keystore = PamNotificationCredentials.sealer

    @Before
    fun setUp() {
        PamNotificationCredentials.sealer = plain
        PamNotificationCredentials.replace(context, mapOf("user-a" to "token-a", "user-b" to "token-b"))
        PamPushRendering.register(context, rule().toString())
        PamPushDelivery.forget(context)
        PamPushDelivery.send = { _, receipt, _ -> requests += receipt; status }
    }

    @After
    fun tearDown() {
        PamPushDelivery.forget(context)
        PamPushRendering.clear(context)
        PamNotificationCredentials.clear(context)
        PamNotificationCredentials.sealer = keystore
        PamActiveRoute.setForeground(false)
        scheduler.cancelAll()
    }

    private fun endpoint(url: String = "https://api.example.com/chats/{chat_id}/delivered") = JSONObject()
        .put("method", "POST").put("url", url)
        .put("headers", JSONObject().put("Authorization", "Bearer {credential:user_id}"))
        .put("body", JSONObject().put("up_to", "{sequence}"))

    private fun rule(endpoint: JSONObject = endpoint(), merged: Boolean = true) = JSONObject()
        .put("type", "message").put("field", "type").put("kind", PamPushRendering.KIND_NOTIFICATION)
        .put("title", "{title}").put("body", "{text}")
        .put("suppress", JSONArray().put(JSONObject().put("foreground", true)))
        .put(
            "delivered",
            JSONObject().put("endpoint", endpoint)
                .put("key", if (merged) "{user_id}:{chat_id}" else "")
                .put("sequence", if (merged) "{message_sequence}" else ""),
        )

    private fun data(chat: String = "chat-1", sequence: String? = "7", user: String = "user-a") = JSONObject()
        .put("type", "message").put("title", "Alice").put("text", "secret words")
        .put("chat_id", chat).put("user_id", user)
        .apply { if (sequence != null) put("message_sequence", sequence) }

    private fun arrive(data: JSONObject, id: String = "push-1") = PamPushDelivery.received(context, id, "", "", data.toString())

    /** Runs the job as Android would; returns whether it asked to be retried. */
    private fun runJob(): Boolean {
        val run = PamPushTokenRegistration.Cancellation()
        PamPushDelivery.started(run)
        return PamPushDelivery.drain(context, run)
    }

    @Test
    fun aBurstOfOneChatSendsOnlyTheHighestSequence() {
        arrive(data(sequence = "7"))
        arrive(data(sequence = "9"))
        arrive(data(sequence = "8"))
        arrive(data(chat = "chat-2", sequence = "3"))

        assertEquals(1, scheduler.allPendingJobs.size)
        assertTrue(requests.isEmpty())
        assertFalse(runJob())
        assertEquals(listOf("chat-1" to 9L, "chat-2" to 3L), requests.map { it.variables["chat_id"] to it.sequence }.sortedBy { it.first })
        assertEquals("9", requests.first { it.variables["chat_id"] == "chat-1" }.requestVariables()["sequence"])
        assertEquals(0, PamPushDelivery.queued(context))
    }

    @Test
    fun theJobWaitsForTheNetworkAndSurvivesTheProcess() {
        arrive(data())
        val job = scheduler.allPendingJobs.single()
        assertEquals(PamPushDelivery.JOB_ID, job.id)
        assertTrue(job.isExpedited)
        assertTrue(job.isPersisted)
        assertFalse(job.isPeriodic)
        assertNotNull(job.requiredNetwork)
        assertEquals(JobInfo.BACKOFF_POLICY_EXPONENTIAL, job.backoffPolicy)
    }

    @Test
    @Config(sdk = [28])
    fun olderAndroidUsesARegularJob() {
        arrive(data())
        assertEquals(PamPushDelivery.JOB_ID, scheduler.allPendingJobs.single().id)
        assertFalse(runJob())
        assertEquals(1, requests.size)
    }

    @Test
    fun aRedeliveredOrOlderPushCostsNoRequest() {
        arrive(data(sequence = "7"))
        runJob()
        scheduler.cancelAll()
        arrive(data(sequence = "7"))
        arrive(data(sequence = "5"))
        assertTrue(scheduler.allPendingJobs.isEmpty())
        assertEquals(1, requests.size)
    }

    @Test
    fun nothingIsSentWithoutASequenceOrForASignedOutAccount() {
        arrive(data(sequence = null))
        arrive(data(sequence = ""))
        arrive(data(sequence = "0"))
        arrive(data(sequence = "not a number"))
        arrive(data(chat = ""))
        arrive(data(user = "user-c"))
        arrive(data(user = ""))
        assertEquals(0, PamPushDelivery.queued(context))
        assertTrue(scheduler.allPendingJobs.isEmpty())
    }

    @Test
    fun signingOutBeforeTheJobRunsDropsTheReceipt() {
        arrive(data(user = "user-a"))
        arrive(data(user = "user-b"))
        PamNotificationCredentials.remove(context, "user-a")
        assertFalse(runJob())
        assertEquals(listOf("user-b"), requests.map { it.variables["user_id"] })
        assertEquals(0, PamPushDelivery.queued(context))
    }

    @Test
    fun aRedeliveredPushSchedulesTheReceiptADeadProcessLeftBehind() {
        arrive(data())
        val stored = context.getSharedPreferences("pam-native-push-delivery", Context.MODE_PRIVATE).getString("queue", null)
        // The process died after storing the receipt and before scheduling its job.
        PamPushDelivery.forget(context)
        PamPushDelivery.send = { _, receipt, _ -> requests += receipt; status }
        scheduler.cancelAll()
        context.getSharedPreferences("pam-native-push-delivery", Context.MODE_PRIVATE).edit().putString("queue", stored).commit()
        assertEquals(1, PamPushDelivery.queued(context))

        arrive(data())
        assertEquals(1, scheduler.allPendingJobs.size)
        assertFalse(runJob())
        assertEquals(1, requests.size)
    }

    @Test
    fun aRedeliveredPushKeepsTheRetryAlreadyScheduled() {
        arrive(data())
        status = 503
        assertTrue(runJob())
        val retry = scheduler.allPendingJobs.single()
        arrive(data())
        assertTrue(retry === scheduler.allPendingJobs.single())
        assertEquals(1, PamPushDelivery.queued(context))
    }

    @Test
    fun signingOutRemovesOnlyThatAccountFromTheQueue() {
        fun users() = JSONArray(context.getSharedPreferences("pam-native-push-delivery", Context.MODE_PRIVATE).getString("queue", "[]"))
            .let { list -> (0 until list.length()).map { list.getJSONObject(it).getJSONObject("variables").getString("user_id") }.toSet() }
        fun both() {
            PamNotificationCredentials.replace(context, mapOf("user-a" to "token-a", "user-b" to "token-b"))
            arrive(data(user = "user-a"))
            arrive(data(user = "user-b"))
            assertEquals(setOf("user-a", "user-b"), users())
        }
        both()
        // The app syncs the same accounts at every start, sometimes with a new token.
        PamNotificationCredentials.replace(context, mapOf("user-a" to "new-token", "user-b" to "token-b"))
        PamNotificationCredentials.set(context, "user-a", "newer-token")
        assertEquals(setOf("user-a", "user-b"), users())
        PamNotificationCredentials.remove(context, " USER-A ")
        assertEquals(setOf("user-b"), users())
        both()
        PamNotificationCredentials.replace(context, mapOf("user-a" to "token-a"))
        assertEquals(setOf("user-a"), users())
        both()
        PamNotificationCredentials.clear(context)
        assertEquals(emptySet<String>(), users())
    }

    @Test
    fun aPushValueNeverBecomesADotSegment() {
        arrive(data(chat = "."))
        arrive(data(chat = ".."))
        assertEquals(0, PamPushDelivery.queued(context))
        for (url in listOf("https://a.test/x/./y", "https://a.test/x/..", "https://a.test/%2E%2e/y", "https://a.test/.%2e?q=1", "https://a.test/x/..#f")) {
            assertTrue(url, NotificationEndpoint.dotSegments(url))
        }
        for (url in listOf("https://a.test", "https://a.test/a.b/...", "https://a.test/v1.0/x", "https://a.test/x?p=/../y")) {
            assertFalse(url, NotificationEndpoint.dotSegments(url))
        }
        // Every endpoint is covered, replies included: no request is made.
        val refused = runCatching {
            NotificationEndpoint.send(context, JSONObject().put("method", "POST").put("url", "https://a.test/chats/{chat_id}/read"), mapOf("chat_id" to ".."))
        }.exceptionOrNull()
        assertTrue(refused is IllegalArgumentException)
    }

    @Test
    fun aFinalAnswerIsNeverRepeated() {
        for (final in listOf(400, 401, 403, 404, 409, 422, 302)) {
            status = final
            arrive(data(chat = "chat-$final"))
            assertFalse("$final", runJob())
            assertEquals("$final", 0, PamPushDelivery.queued(context))
        }
        assertEquals(7, requests.size)
    }

    @Test
    fun temporaryFailuresAreRetriedALimitedNumberOfTimes() {
        for (temporary in listOf(0, 408, 429, 500, 503)) assertTrue("$temporary", PushDeliveryQueue.retryable(temporary))
        status = 503
        arrive(data())
        var runs = 0
        while (runJob()) runs++
        assertEquals(PushDeliveryQueue.MAX_ATTEMPTS, runs)
        assertEquals(PushDeliveryQueue.MAX_ATTEMPTS, requests.size)
        assertEquals(0, PamPushDelivery.queued(context))
    }

    @Test
    fun oneFailingReceiptDoesNotHoldTheOthers() {
        PamPushDelivery.send = { _, receipt, _ -> requests += receipt; if (receipt.variables["chat_id"] == "bad") 500 else 204 }
        arrive(data(chat = "bad"))
        arrive(data(chat = "good"))
        assertTrue(runJob())
        assertTrue(runJob())
        assertTrue(requests.any { it.variables["chat_id"] == "good" })
        assertEquals(1, PamPushDelivery.queued(context))
    }

    @Test
    fun aPushThatArrivesDuringTheRequestIsSentByTheSameJob() {
        PamPushDelivery.send = { _, receipt, _ ->
            requests += receipt
            if (receipt.sequence == 7L) {
                scheduler.cancelAll()
                arrive(data(sequence = "8"))
            }
            204
        }
        arrive(data(sequence = "7"))
        assertFalse(runJob())
        assertEquals(listOf(7L, 8L), requests.map { it.sequence })
        // The running job took it: no second job was scheduled over it.
        assertTrue(scheduler.allPendingJobs.isEmpty())
        // Once it ended, the next push gets a job of its own.
        arrive(data(sequence = "9"))
        assertEquals(1, scheduler.allPendingJobs.size)
    }

    @Test
    fun aStoppedJobKeepsTheReceiptAndItsAttempts() {
        PamPushDelivery.send = { _, receipt, run -> requests += receipt; run.stop(); 0 }
        arrive(data())
        repeat(PushDeliveryQueue.MAX_ATTEMPTS + 2) { assertTrue(runJob()) }
        assertEquals(1, PamPushDelivery.queued(context))
    }

    @Test
    fun aReceiptIsSentForASuppressedNotificationAndWithNotificationsOff() {
        // POST_NOTIFICATIONS is not granted here, and the rule is suppressed in the foreground.
        PamActiveRoute.setForeground(true)
        BackgroundPushReceiver().let { receiver ->
            context.registerReceiver(receiver, android.content.IntentFilter("test.push"), Context.RECEIVER_NOT_EXPORTED)
            context.sendBroadcast(
                android.content.Intent("test.push").setPackage(context.packageName)
                    .putExtra(BackgroundPush.EXTRA_ID, "push-1").putExtra(BackgroundPush.EXTRA_DATA_JSON, data().toString()),
            )
            shadowOf(Looper.getMainLooper()).idle()
        }
        val deadline = System.currentTimeMillis() + 5_000
        while (PamPushDelivery.queued(context) == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(1, PamPushDelivery.queued(context))
        assertTrue(shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.isEmpty())
    }

    @Test
    fun theStoredQueueHoldsNoMessageAndNoToken() {
        arrive(data())
        val stored = context.getSharedPreferences("pam-native-push-delivery", Context.MODE_PRIVATE).all.values.joinToString()
        assertTrue(stored.contains("chat-1"))
        for (secret in listOf("secret words", "Alice", "token-a")) assertFalse(secret, stored.contains(secret))
    }

    /** Every preference file of the app, with its values: what a push could have left on the device. */
    private fun storedPreferences(): Map<String, Map<String, *>> {
        val files = java.io.File(context.applicationInfo.dataDir, "shared_prefs").list().orEmpty()
            .filter { it.endsWith(".xml") }.map { it.removeSuffix(".xml") }
        return (files + listOf("pam-native-push-delivery", "pam-native-push-rendering")).toSortedSet()
            .associateWith { context.getSharedPreferences(it, Context.MODE_PRIVATE).all.toMap() }
    }

    /** The default: an app that registers no rule. The 0.5.0 promise is that no request leaves the device. */
    @Test
    fun withoutAnyRuleAPushSchedulesNothingAndStoresNothing() {
        PamPushRendering.clear(context)
        val before = storedPreferences()
        arrive(data())
        arrive(data(chat = "chat-2", sequence = "8", user = "user-b"))
        assertEquals(before, storedPreferences())
        assertEquals(0, PamPushDelivery.queued(context))
        assertNull(scheduler.getPendingJob(PamPushDelivery.JOB_ID))
        assertTrue(scheduler.allPendingJobs.isEmpty())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun rulesWithoutAnEndpointDoNothing() {
        PamPushRendering.clear(context)
        PamPushRendering.register(context, rule().apply { remove("delivered") }.toString())
        arrive(data())
        assertEquals(0, PamPushDelivery.queued(context))
        assertNull(context.getSharedPreferences("pam-native-push-delivery", Context.MODE_PRIVATE).getString("queue", null))
        assertNull(scheduler.getPendingJob(PamPushDelivery.JOB_ID))
        assertTrue(scheduler.allPendingJobs.isEmpty())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun withoutAKeyEveryPushSendsItsOwnReceipt() {
        val endpoint = JSONObject().put("method", "POST").put("url", "https://api.example.com/received/{_id}").put("headers", JSONObject()).put("body", JSONObject.NULL)
        PamPushRendering.register(context, rule(endpoint, merged = false).toString())
        arrive(data(sequence = null), id = "push-1")
        arrive(data(sequence = null), id = "push-2")
        arrive(data(sequence = null), id = "push-2")
        assertFalse(runJob())
        assertEquals(setOf("push-1", "push-2"), requests.map { it.variables["_id"] }.toSet())
        assertEquals(2, requests.size)
    }

    @Test
    fun theQueueIsBounded() {
        val queue = PushDeliveryQueue.from(null)
        for (index in 1..PushDeliveryQueue.MAX_RECEIPTS + 5) {
            queue.add(PushReceipt("subject-$index", 1, endpoint(), emptyMap(), queuedAt = 1_000))
        }
        assertEquals(PushDeliveryQueue.MAX_RECEIPTS, queue.size)
        assertEquals(PushDeliveryQueue.MAX_RECEIPTS, PushDeliveryQueue.from(queue.json()).size)
        assertNull(queue.begin(1_000 + PushDeliveryQueue.MAX_AGE_MS + 1))
        assertEquals(0, queue.size)
        assertEquals(0, PushDeliveryQueue.from("not json").size)
    }

    /** The whole path with a real server: the job, the HTTP request and the account's own token. */
    @Test
    fun theJobServicePostsTheReceiptAsThePushAccount() {
        val seen = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            seen += listOf(exchange.requestMethod, exchange.requestURI.path, exchange.requestHeaders.getFirst("Authorization"), exchange.requestBody.reader().readText()).joinToString(" ")
            exchange.sendResponseHeaders(204, -1)
            exchange.close()
        }
        server.start()
        try {
            (context as Application).applicationInfo.flags = context.applicationInfo.flags or ApplicationInfo.FLAG_DEBUGGABLE
            PamPushDelivery.forget(context)
            PamPushRendering.register(context, rule(endpoint("http://127.0.0.1:${server.address.port}/chats/{chat_id}/delivered")).toString())
            arrive(data(user = "user-b", sequence = "12"))

            val service = Robolectric.setupService(PushDeliveryJob::class.java)
            assertTrue(service.onStartJob(Shadow.newInstanceOf(JobParameters::class.java)))
            val deadline = System.currentTimeMillis() + 10_000
            while (!shadowOf(service).isJobFinished && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idle()
            }
            assertTrue(shadowOf(service).isJobFinished)
            assertFalse(shadowOf(service).isRescheduleNeeded)
            assertEquals(listOf("""POST /chats/chat-1/delivered Bearer token-b {"up_to":"12"}"""), seen.toList())
            assertEquals(0, PamPushDelivery.queued(context))
        } finally {
            server.stop(0)
        }
    }
}
