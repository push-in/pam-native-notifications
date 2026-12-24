package dev.pam.notifications

import android.annotation.SuppressLint
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.edit
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/**
 * Delivery receipts (PushRenderingRule::deliveredEndpoint()): a push that
 * reached the device is stored and one job sends it as soon as there is a
 * network, with no Activity, PHP runtime, timer, wake lock or polling.
 */
internal object PamPushDelivery {
    private const val PREFERENCES = "pam-native-push-delivery"
    private const val QUEUE = "queue"
    private const val MAX_REMEMBERED = 64
    internal const val JOB_ID = 0x50414d44

    /** Guards the stored queue; may wait for the disk, so never taken on the main thread. */
    private val queueLock = Any()

    /** Guards [active] and [scheduled] only. Order: queueLock, then runLock. */
    private val runLock = Any()
    private var active: PamPushTokenRegistration.Cancellation? = null

    /** A job that has not started yet will send whatever is queued. */
    private var scheduled = false

    /** Highest sequence sent per subject, so a push redelivered or out of order costs no request. */
    private val sent = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>): Boolean = size > MAX_REMEMBERED
    }

    internal val worker = ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(1),
        { runnable -> Thread(runnable, "pam-push-delivery").apply { isDaemon = true } })

    /** HTTP status of one receipt; replaced in tests. */
    internal var send: (Context, PushReceipt, PamPushTokenRegistration.Cancellation) -> Int = ::request

    /** A push arrived. Never throws and never logs push data. */
    fun received(context: Context, id: String, title: String, body: String, dataJson: String) {
        try {
            val data = JSONObject(dataJson)
            val rule = PamPushRendering.select(context, data) ?: return
            if (rule.optJSONObject("delivered") == null) return
            val variables = NotificationTemplate.variables(dataJson) + mapOf("_id" to id, "_title" to title, "_body" to body)
            val receipt = PushReceipt.from(rule, variables, System.currentTimeMillis()) { PamNotificationCredentials.token(context, it) } ?: return
            var added = false
            val waiting = transaction(context) { queue ->
                // Checked again under the lock: a sign-out either removes this receipt or is seen here.
                val wanted = (sent[receipt.identity] ?: 0L) < receipt.sequence && receipt.accounts.all { PamNotificationCredentials.has(context, it) }
                if (wanted) added = queue.add(receipt)
                wanted
            }
            // The same push again: only a process that died before scheduling left it without a job.
            if (added || (waiting && context.getSystemService(JobScheduler::class.java).getPendingJob(JOB_ID) == null)) schedule(context)
        } catch (_: Exception) {
            // The receipt is best effort: the app reports it again when opened.
        }
    }

    /** Signed-out accounts leave the queue at once; the others keep theirs. */
    fun credentialsChanged(context: Context) {
        try {
            transaction(context) { queue -> queue.retain { PamNotificationCredentials.has(context, it) } }
        } catch (_: Exception) {
            // The job checks the credential again before every request.
        }
    }

    // KTX edit(commit=true) returns Unit; the job may run in another process life, so the write must have landed.
    @SuppressLint("UseKtx")
    private fun <T> transaction(context: Context, work: (PushDeliveryQueue) -> T): T = synchronized(queueLock) {
        val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val previous = preferences.getString(QUEUE, null)
        val queue = PushDeliveryQueue.from(previous)
        val result = work(queue)
        val next = queue.json()
        if (next != previous && (previous != null || queue.size > 0)) {
            check(preferences.edit().putString(QUEUE, next).commit()) { "Push delivery persistence failed" }
        }
        result
    }

    private fun schedule(context: Context) {
        synchronized(runLock) {
            // A running job re-reads the queue before it ends.
            if (active != null || scheduled) return
            scheduled = true
        }
        val accepted = runCatching {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            // Expedited: starts at once while its quota lasts. Refused or older Android: a regular job.
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                runCatching { scheduler.schedule(job(context, expedited = true)) }.getOrNull() == JobScheduler.RESULT_SUCCESS) ||
                scheduler.schedule(job(context, expedited = false)) == JobScheduler.RESULT_SUCCESS
        }.getOrDefault(false)
        if (!accepted) synchronized(runLock) { scheduled = false }
    }

    internal fun job(context: Context, expedited: Boolean): JobInfo =
        JobInfo.Builder(JOB_ID, ComponentName(context, PushDeliveryJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            .apply { if (expedited && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setExpedited(true) }
            .build()

    fun started(run: PamPushTokenRegistration.Cancellation) = synchronized(runLock) {
        active = run
        scheduled = false
    }

    fun stopped(run: PamPushTokenRegistration.Cancellation) = synchronized(runLock) {
        if (active === run) active = null
    }

    /** Sends the queue. True when something is left for Android to retry with its own backoff. */
    fun drain(context: Context, run: PamPushTokenRegistration.Cancellation): Boolean {
        while (true) {
            val receipt = transaction(context) { queue ->
                val next = if (run.stopped.get()) null else queue.begin(System.currentTimeMillis())
                // Same lock as received(): a push is either seen here or schedules a new job.
                if (next == null) stopped(run)
                next
            } ?: return run.stopped.get()
            // Signed out since the push: nothing is sent, least of all with another account's token.
            val signedOut = NotificationEndpoint.missingCredential(receipt.endpoint, receipt.variables) { PamNotificationCredentials.token(context, it) }
            val status = if (signedOut) 401 else send(context, receipt, run)
            val retry = PushDeliveryQueue.retryable(status)
            transaction(context) { queue ->
                if (!retry) {
                    queue.settle(receipt)
                    if (status in 200..299) sent[receipt.identity] = maxOf(sent[receipt.identity] ?: 0L, receipt.sequence)
                } else {
                    if (run.stopped.get()) queue.release(receipt)
                    stopped(run)
                }
            }
            if (retry) return true
        }
    }

    private fun request(context: Context, receipt: PushReceipt, run: PamPushTokenRegistration.Cancellation): Int = try {
        NotificationEndpoint.sendForResult(
            context,
            receipt.endpoint,
            receipt.requestVariables(),
            beforeSend = { !run.stopped.get() },
            connectionObserver = run::observe,
        ).status
    } catch (_: IOException) {
        0
    } catch (_: Exception) {
        // Stopped before sending, or an endpoint that can never be sent.
        if (run.stopped.get()) 0 else 400
    }

    /** Test hook: a new process. */
    internal fun forget(context: Context) {
        synchronized(queueLock) {
            sent.clear()
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit(commit = true) { clear() }
        }
        synchronized(runLock) {
            active = null
            scheduled = false
        }
        send = ::request
    }

    internal fun queued(context: Context): Int = synchronized(queueLock) {
        PushDeliveryQueue.from(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(QUEUE, null)).size
    }
}

/** Android owns waiting for the network and the retry backoff. */
class PushDeliveryJob : JobService() {
    private val main = Handler(Looper.getMainLooper())
    private var run: PamPushTokenRegistration.Cancellation? = null

    override fun onStartJob(params: JobParameters): Boolean {
        run?.let(::cancel)
        val current = PamPushTokenRegistration.Cancellation()
        run = current
        PamPushDelivery.started(current)
        try {
            PamPushDelivery.worker.execute {
                val retry = try {
                    PamPushDelivery.drain(applicationContext, current)
                } catch (_: Exception) {
                    PamPushDelivery.stopped(current)
                    true
                }
                finish(params, current, retry)
            }
        } catch (_: RejectedExecutionException) {
            PamPushDelivery.stopped(current)
            finish(params, current, retry = true)
        }
        return true
    }

    private fun finish(params: JobParameters, current: PamPushTokenRegistration.Cancellation, retry: Boolean) {
        main.post {
            if (run === current && !current.stopped.get()) {
                run = null
                jobFinished(params, retry)
            }
        }
    }

    private fun cancel(current: PamPushTokenRegistration.Cancellation) {
        current.stop()
        PamPushDelivery.stopped(current)
        run = null
    }

    /** The queue is on disk: Android starts the job again when its conditions hold. */
    override fun onStopJob(params: JobParameters): Boolean {
        run?.let(::cancel)
        return true
    }

    override fun onDestroy() {
        run?.let(::cancel)
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
