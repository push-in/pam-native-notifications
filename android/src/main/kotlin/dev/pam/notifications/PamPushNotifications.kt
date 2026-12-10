package dev.pam.notifications

import androidx.core.content.edit
import dev.pam.nativeapp.modules.*

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import dev.pam.nativeapp.protocol.WireMap
import dev.pam.nativeapp.protocol.WireValue
import java.util.ArrayDeque
import org.json.JSONArray
import org.json.JSONObject

public object PamPushNotifications {
    private val lock = Any()
    private val events = ArrayDeque<ByteArray>()
    /** Queued events kept in memory only (pushes a rule already rendered), by identity. */
    private val memoryOnly = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<ByteArray, Boolean>())
    private var waiter: ModuleCompletion? = null
    private var preferences: SharedPreferences? = null

    /** The tap that started this runtime, exported to PHP before it boots. */
    private var launchToken: String? = null
    private var launchPayload: ByteArray? = null
    private var launchExported = false

    @JvmStatic
    public fun attach(context: Context) {
        synchronized(lock) {
            if (preferences != null) return
            preferences = context.applicationContext.getSharedPreferences(
                PREFERENCES_NAME,
                Context.MODE_PRIVATE,
            )
            val stored = runCatching {
                JSONArray(preferences?.getString(PREFERENCES_EVENTS, "[]") ?: "[]")
            }.getOrDefault(JSONArray())
            for (index in 0 until stored.length()) {
                val encoded = stored.optString(index)
                val payload = runCatching {
                    Base64.decode(encoded, Base64.NO_WRAP)
                }.getOrNull() ?: continue
                if (payload.isNotEmpty()) events.addLast(payload)
            }
            if (events.size > MAX_QUEUED_EVENTS) {
                while (events.size > MAX_QUEUED_EVENTS) events.removeFirst()
                persistLocked()
            }
        }
    }

    /**
     * `PushNotifications::persistRenderedEvents()`: also keep pushes that a
     * rule already rendered in the durable queue (default off: they stay in
     * memory, so a push rendered with the app closed costs no disk write and
     * a later process does not replay it).
     */
    internal fun persistRendered(context: Context, persist: Boolean) {
        attach(context)
        synchronized(lock) { preferences?.edit { putBoolean(PREFERENCES_PERSIST_RENDERED, persist) } }
    }

    @JvmStatic
    public fun reportReceived(
        id: String,
        title: String = "",
        body: String = "",
        dataJson: String = "{}",
        deepLink: String = "",
    ) {
        report(1, id, title, body, dataJson, deepLink)
    }

    /** Reports a received push that a PushRendering rule already displayed natively. */
    @JvmStatic
    public fun reportRendered(
        id: String,
        title: String = "",
        body: String = "",
        dataJson: String = "{}",
        deepLink: String = "",
    ) {
        report(1, id, title, body, dataJson, deepLink, rendered = true)
    }

    @JvmStatic
    public fun reportOpened(
        id: String,
        title: String = "",
        body: String = "",
        dataJson: String = "{}",
        deepLink: String = "",
    ) {
        reportOpened(id, title, body, dataJson, deepLink, missed = false)
    }

    /** [missed]: a scheduled notification shown late because the device was off. */
    internal fun reportOpened(id: String, title: String, body: String, dataJson: String, deepLink: String, missed: Boolean) {
        deliver(encode(2, id, title, body, dataJson, deepLink, rendered = false, launch = "", missed = missed))
    }

    /**
     * The notification tap that cold-starts the runtime. Called from
     * `HostEvents.initialIntent`, on the main thread before PHP boots: the
     * event is exported as [LAUNCH_ENV] for
     * `PushNotifications::takeLaunchNotification()` and queued as before for
     * `listen()`. Whichever path takes it first consumes the other.
     */
    @JvmStatic
    public fun captureLaunch(
        id: String,
        title: String = "",
        body: String = "",
        dataJson: String = "{}",
        deepLink: String = "",
    ) {
        captureLaunch(id, title, body, dataJson, deepLink, missed = false)
    }

    internal fun captureLaunch(id: String, title: String, body: String, dataJson: String, deepLink: String, missed: Boolean) {
        val token = java.util.UUID.randomUUID().toString()
        val payload = encode(2, id, title, body, dataJson, deepLink, rendered = false, launch = token, missed = missed)
        synchronized(lock) {
            launchToken = token
            launchPayload = payload
            exportLaunchLocked(Base64.encodeToString(payload, Base64.NO_WRAP))
        }
        deliver(payload)
    }

    /**
     * A runtime that starts without a notification tap exports nothing
     * (a previous runtime of this process may have left one unconsumed).
     */
    @JvmStatic
    public fun clearLaunch() {
        synchronized(lock) {
            launchToken = null
            launchPayload = null
            exportLaunchLocked("")
        }
    }

    /** `consumeLaunchNotification`: PHP took the launch tap synchronously. */
    internal fun consumeLaunch(token: String) {
        synchronized(lock) {
            if (token.isEmpty() || token != launchToken) return
            val payload = launchPayload
            if (payload != null && events.removeIf { it === payload }) persistLocked()
            launchToken = null
            launchPayload = null
            exportLaunchLocked("")
        }
    }

    internal fun next(completion: ModuleCompletion) {
        val event = synchronized(lock) {
            require(waiter == null) { "Only one push listener can wait at a time" }
            if (events.isEmpty()) {
                waiter = completion
                null
            } else {
                events.removeFirst().also {
                    if (!memoryOnly.remove(it)) persistLocked()
                    launchDeliveredLocked(it)
                }
            }
        }
        if (event != null) completion.complete(ModuleResultStatus.SUCCESS, event)
    }

    internal fun close(message: String) {
        val pending = synchronized(lock) {
            val value = waiter
            waiter = null
            value
        }
        pending?.complete(ModuleResultStatus.FAILURE, message.toByteArray())
    }

    internal fun prepareReload() {
        synchronized(lock) {
            waiter = null
        }
    }

    private fun report(
        event: Int,
        id: String,
        title: String,
        body: String,
        dataJson: String,
        deepLink: String,
        rendered: Boolean = false,
    ) {
        val durable = !rendered || preferences?.getBoolean(PREFERENCES_PERSIST_RENDERED, false) == true
        deliver(encode(event, id, title, body, dataJson, deepLink, rendered, launch = ""), durable)
    }

    private fun encode(
        event: Int,
        id: String,
        title: String,
        body: String,
        dataJson: String,
        deepLink: String,
        rendered: Boolean,
        launch: String,
        missed: Boolean = false,
    ): ByteArray {
        val values = mutableMapOf<String, WireValue>(
            "event" to WireValue.Integer(event.toLong()),
            "id" to WireValue.Text(id.take(512)),
            "title" to WireValue.Text(title.take(4_096)),
            "body" to WireValue.Text(body.take(16_384)),
            "data" to WireValue.Text(
                runCatching { JSONObject(dataJson.take(MAX_DATA_BYTES)).toString() }
                    .getOrDefault("{}"),
            ),
            "deepLink" to WireValue.Text(deepLink.take(8_192)),
            "rendered" to WireValue.Flag(rendered),
        )
        if (launch.isNotEmpty()) values["launch"] = WireValue.Text(launch)
        if (missed) values["missed"] = WireValue.Flag(true)
        return WireMap.encode(values)
    }

    private fun deliver(payload: ByteArray, durable: Boolean = true) {
        val pending = synchronized(lock) {
            val value = waiter
            if (value == null) {
                var evictedDurable = false
                if (events.size >= MAX_QUEUED_EVENTS) evictedDurable = !memoryOnly.remove(events.removeFirst())
                events.addLast(payload)
                if (!durable) memoryOnly.add(payload)
                if (durable || evictedDurable) persistLocked()
            } else {
                waiter = null
                launchDeliveredLocked(payload)
            }
            value
        }
        pending?.complete(ModuleResultStatus.SUCCESS, payload)
    }

    /** The listener received the launch tap: PHP must not take it again. */
    private fun launchDeliveredLocked(payload: ByteArray) {
        if (launchPayload == null || payload !== launchPayload) return
        launchToken = null
        launchPayload = null
        exportLaunchLocked("")
    }

    /**
     * Process environment, read by PHP's getenv(). Set before PHP boots and
     * emptied once consumed, so a later PHP request (hot reload, crash
     * recovery) does not see it. bionic replaces only this entry's pointer
     * (the old string is never freed), which a concurrent getenv tolerates.
     */
    private fun exportLaunchLocked(value: String) {
        // Normal launches never touch the environment.
        if (value.isEmpty() && !launchExported) return
        launchExported = value.isNotEmpty()
        runCatching { android.system.Os.setenv(LAUNCH_ENV, value, true) }
    }

    private fun persistLocked() {
        val storage = preferences ?: return
        val encoded = JSONArray()
        events.forEach { payload ->
            if (payload !in memoryOnly) encoded.put(Base64.encodeToString(payload, Base64.NO_WRAP))
        }
        storage.edit { putString(PREFERENCES_EVENTS, encoded.toString()) }
    }

    /** `PushNotifications::LAUNCH_ENV`. */
    public const val LAUNCH_ENV: String = "PAM_NATIVE_NOTIFICATIONS_LAUNCH"
    private const val MAX_QUEUED_EVENTS = 64
    private const val MAX_DATA_BYTES = 256 * 1024
    private const val PREFERENCES_EVENTS = "events"
    private const val PREFERENCES_PERSIST_RENDERED = "persistRendered"
    private const val PREFERENCES_NAME = "pam-native-push"
}
