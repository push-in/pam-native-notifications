package dev.pam.notifications

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import org.json.JSONObject

/**
 * Local notifications scheduled with a delay, kept until they fire or are
 * cancelled.
 *
 * Android drops every alarm of an app when the device restarts (and on a
 * force stop), so `Notifications::schedule()` alone would lose them. Each
 * pending one is recorded in a private preferences file: [restore] arms the
 * future ones again and, after a restart, shows once (flagged `missed`) the
 * ones whose time passed while the device was off.
 */
internal object PamScheduledNotifications {
    /** Intent extra: when the alarm was due (epoch ms). Only alarms carry it. */
    const val EXTRA_TRIGGER_AT = "triggerAt"

    /** Intent extra: true when the notification was due while the device was off. */
    const val EXTRA_MISSED = "missed"

    private const val FILE = "pam-native-notification-schedule"
    private val lock = Any()

    internal data class Entry(
        val id: String,
        val triggerAt: Long,
        val title: String,
        val body: String,
        val importance: Int,
        val data: String,
        val deepLink: String,
    ) {
        fun json(): String = JSONObject()
            .put("triggerAt", triggerAt)
            .put("title", title)
            .put("body", body)
            .put("importance", importance)
            .put("data", data)
            .put("deepLink", deepLink)
            .toString()

        /** The intent that shows this notification through [NotificationReceiver]. */
        fun intent(context: Context): Intent =
            Intent(context, NotificationReceiver::class.java).apply {
                putExtra("id", id)
                putExtra("title", title)
                putExtra("body", body)
                putExtra("importance", importance)
                putExtra("data", data)
                putExtra("deepLink", deepLink)
            }

        /** What the alarm delivers: [delivered] tells this alarm from a newer one of the id. */
        fun alarmIntent(context: Context): Intent = intent(context).putExtra(EXTRA_TRIGGER_AT, triggerAt)

        fun missedIntent(context: Context): Intent = intent(context).putExtra(EXTRA_MISSED, true)

        companion object {
            /** Null for a value this version cannot read (it is then dropped). */
            fun parse(id: String, json: String): Entry? = runCatching {
                val values = JSONObject(json)
                Entry(
                    id = id,
                    triggerAt = values.getLong("triggerAt"),
                    title = values.optString("title"),
                    body = values.optString("body"),
                    importance = values.optInt("importance", 2),
                    data = values.optString("data"),
                    deepLink = values.optString("deepLink"),
                )
            }.getOrNull()
        }
    }

    /** What [restore] does with the recorded entries at [now]. */
    internal data class Plan(val arm: List<Entry>, val missed: List<Entry>)

    /**
     * Future entries are armed again. Past ones are shown as missed only
     * [afterBoot]: the restart dropped their alarm. Otherwise (app update,
     * app start) their alarm may still be on its way (Doze defers
     * `setAndAllowWhileIdle`), and showing them here would show them twice.
     */
    internal fun plan(entries: Collection<Entry>, now: Long, afterBoot: Boolean): Plan {
        val (future, past) = entries.sortedBy { it.triggerAt }.partition { it.triggerAt > now }
        return Plan(future, if (afterBoot) past else emptyList())
    }

    /** Where entries are kept, how alarms are set and how a missed one is shown; replaced in JVM tests. */
    internal interface Platform {
        /** Every recorded value, by id. */
        fun entries(context: Context): Map<String, String>
        fun write(context: Context, id: String, json: String)
        fun remove(context: Context, ids: Collection<String>)
        fun arm(context: Context, entry: Entry)
        fun disarm(context: Context, id: String)
        fun showMissed(context: Context, entry: Entry)
    }

    @Volatile
    internal var platform: Platform = AndroidPlatform

    /** Records [entry] (replacing one with the same id) and sets its alarm. */
    fun schedule(context: Context, entry: Entry) {
        synchronized(lock) {
            platform.write(context, entry.id, entry.json())
            platform.arm(context, entry)
        }
    }

    /** Forgets [id] and cancels its alarm. */
    fun cancel(context: Context, id: String) {
        synchronized(lock) {
            platform.remove(context, listOf(id))
            platform.disarm(context, id)
        }
    }

    /**
     * The alarm of [id] due at [triggerAt] fired. A newer schedule() of the
     * same id (another time) stays recorded.
     */
    fun delivered(context: Context, id: String, triggerAt: Long) {
        synchronized(lock) {
            val stored = platform.entries(context)[id]?.let { Entry.parse(id, it) }
            if (stored == null || stored.triggerAt == triggerAt) platform.remove(context, listOf(id))
        }
    }

    /**
     * Arms the recorded alarms again; [afterBoot], also shows the ones that
     * came due while the device was off, once.
     */
    fun restore(context: Context, afterBoot: Boolean, now: Long = System.currentTimeMillis()) {
        val missed = synchronized(lock) {
            val entries = ArrayList<Entry>()
            val unreadable = ArrayList<String>()
            for ((id, value) in platform.entries(context)) {
                val entry = Entry.parse(id, value)
                if (entry == null) unreadable += id else entries += entry
            }
            val plan = plan(entries, now, afterBoot)
            plan.arm.forEach { platform.arm(context, it) }
            val forget = unreadable + plan.missed.map { it.id }
            if (forget.isNotEmpty()) platform.remove(context, forget)
            plan.missed
        }
        missed.forEach { platform.showMissed(context, it) }
    }

    private object AndroidPlatform : Platform {
        override fun entries(context: Context): Map<String, String> =
            preferences(context).all.mapNotNull { (id, value) -> (value as? String)?.let { id to it } }.toMap()

        override fun write(context: Context, id: String, json: String) {
            preferences(context).edit(commit = true) { putString(id, json) }
        }

        override fun remove(context: Context, ids: Collection<String>) {
            preferences(context).edit(commit = true) { ids.forEach(::remove) }
        }

        override fun arm(context: Context, entry: Entry) {
            alarms(context).setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                entry.triggerAt,
                pending(context, entry.id, entry.alarmIntent(context)),
            )
        }

        override fun disarm(context: Context, id: String) {
            // PendingIntent equality ignores extras: this matches the armed one.
            alarms(context).cancel(pending(context, id, Intent(context, NotificationReceiver::class.java)))
        }

        override fun showMissed(context: Context, entry: Entry) {
            NotificationReceiver().onReceive(context, entry.missedIntent(context))
        }

        private fun pending(context: Context, id: String, intent: Intent): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                id.hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        private fun alarms(context: Context): AlarmManager = context.getSystemService(AlarmManager::class.java)

        private fun preferences(context: Context) =
            context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    }
}

/**
 * Restores the scheduled local notifications after a restart
 * (`BOOT_COMPLETED`) and after an app update (`MY_PACKAGE_REPLACED`).
 * Not exported: only the system delivers these broadcasts to it.
 */
class ScheduledNotificationsRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val afterBoot = when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> true
            Intent.ACTION_MY_PACKAGE_REPLACED -> false
            else -> return
        }
        val result = goAsync()
        Thread({
            try {
                PamScheduledNotifications.restore(context.applicationContext, afterBoot)
            } finally {
                result.finish()
            }
        }, "pam-notifications-restore").start()
    }
}
