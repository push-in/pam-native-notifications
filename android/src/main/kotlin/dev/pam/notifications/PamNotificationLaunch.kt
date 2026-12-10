package dev.pam.notifications

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.content.edit
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Authenticates the `pam.notification.*` extras of the intents that open the
 * app from a notification.
 *
 * Those intents target the host's launcher activity, which is exported (and
 * browsable when the app declares deep links): any installed app, or a web
 * page through an `intent:` link, can start it with extras of its choosing.
 * Every launch intent this plugin puts in a notification is therefore signed
 * with an HMAC-SHA256 over all of its `pam.notification.*` extras, keyed with
 * a random per-install secret kept in the app's private storage. The host
 * listener verifies the signature before it reads any of them and drops the
 * extras of an intent that does not verify.
 */
internal object PamNotificationLaunch {
    const val OPENED = "pam.notification.opened"
    const val ID = "pam.notification.id"
    const val TITLE = "pam.notification.title"
    const val BODY = "pam.notification.body"
    const val DATA = "pam.notification.data"
    const val DEEP_LINK = "pam.notification.deepLink"
    /** Present (true) only on a scheduled notification shown late because the device was off. */
    const val MISSED = "pam.notification.missed"
    const val SIGNATURE = "pam.notification.signature"
    private const val PREFIX = "pam.notification."
    private const val KEY_BYTES = 32
    private const val MAX_SIGNATURE_CHARS = 128
    private const val HEX = "0123456789abcdef"

    private enum class Type(val tag: Int) { TEXT('s'.code), FLAG('z'.code), NUMBER('i'.code) }

    /** Every extra a signed launch may carry, with its type. Any other extra invalidates the launch. */
    private val TYPES: Map<String, Type> = mapOf(
        OPENED to Type.FLAG,
        ID to Type.TEXT,
        TITLE to Type.TEXT,
        BODY to Type.TEXT,
        DATA to Type.TEXT,
        DEEP_LINK to Type.TEXT,
        MISSED to Type.FLAG,
        PamNotificationButtons.EXTRA_OPEN_BUTTON to Type.TEXT,
        PamNotificationButtons.EXTRA_OPEN_ENDPOINT to Type.TEXT,
        PamNotificationButtons.EXTRA_DISMISS_CONVERSATION to Type.TEXT,
        PamNotificationButtons.EXTRA_DISMISS_TAG to Type.TEXT,
        PamNotificationButtons.EXTRA_DISMISS_ID to Type.NUMBER,
    )

    internal fun interface KeySource {
        fun key(context: Context): ByteArray
    }

    /** Per-install signing key; replaced in JVM tests, which have no SharedPreferences. */
    @Volatile
    internal var keySource: KeySource = PreferencesKey

    /**
     * Puts [extras] (String, Boolean or Int values; [OPENED] is added) on
     * [launch] together with their signature.
     */
    fun attach(context: Context, launch: Intent, extras: Map<String, Any>): Intent {
        val signed = extras + (OPENED to true)
        val signature = sign(keySource.key(context), signed)
        signed.forEach { (name, value) ->
            when (value) {
                is String -> launch.putExtra(name, value)
                is Boolean -> launch.putExtra(name, value)
                is Int -> launch.putExtra(name, value)
            }
        }
        launch.putExtra(SIGNATURE, signature)
        return launch
    }

    /**
     * True when [intent] is a notification open signed by this install.
     * Otherwise every `pam.notification.*` extra is removed from it, so a
     * forged open reaches neither PHP nor an action endpoint.
     */
    fun opened(context: Context, intent: Intent): Boolean {
        val extras = intent.extras ?: return false
        val names = extras.keySet().filter { it.startsWith(PREFIX) }
        if (names.isEmpty()) return false
        val values = read(extras, names)
        val signature = extras.getString(SIGNATURE)
        val valid = values != null && values[OPENED] == true && signature != null &&
            runCatching { valid(keySource.key(context), values, signature) }.getOrDefault(false)
        if (!valid) names.forEach(intent::removeExtra)
        return valid
    }

    /** The launch extras with their declared types, or null if one is unknown or of another type. */
    private fun read(extras: Bundle, names: List<String>): Map<String, Any>? {
        val values = HashMap<String, Any>()
        for (name in names) {
            if (name == SIGNATURE) continue
            values[name] = when (TYPES[name] ?: return null) {
                Type.TEXT -> extras.getString(name) ?: return null
                // A typed getter returns the default for a value of another type:
                // two different defaults tell a real value from a mismatch.
                Type.FLAG -> extras.getBoolean(name, false).takeIf { it == extras.getBoolean(name, true) } ?: return null
                Type.NUMBER -> extras.getInt(name, 0).takeIf { it == extras.getInt(name, 1) } ?: return null
            }
        }
        return values
    }

    internal fun sign(key: ByteArray, extras: Map<String, Any>): String = hex(mac(key, canonical(extras)))

    internal fun valid(key: ByteArray, extras: Map<String, Any>, signature: String): Boolean {
        val given = unhex(signature) ?: return false
        return MessageDigest.isEqual(mac(key, canonical(extras)), given)
    }

    /**
     * Count, then the length-prefixed name, type tag and value of every extra
     * in name order: two different sets of extras never share an encoding.
     */
    internal fun canonical(extras: Map<String, Any>): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(extras.size)
            for (name in extras.keys.sorted()) {
                val type = requireNotNull(TYPES[name]) { "Unknown notification launch extra $name" }
                val value = when (val raw = extras.getValue(name)) {
                    is String -> raw.takeIf { type == Type.TEXT }
                    is Boolean -> (if (raw) "1" else "0").takeIf { type == Type.FLAG }
                    is Int -> raw.toString().takeIf { type == Type.NUMBER }
                    else -> null
                }
                requireNotNull(value) { "Notification launch extra $name has the wrong type" }
                writeText(out, name)
                out.writeByte(type.tag)
                writeText(out, value)
            }
        }
        return bytes.toByteArray()
    }

    private fun writeText(out: DataOutputStream, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    private fun mac(key: ByteArray, message: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(message)
        }

    internal fun newKey(): ByteArray = ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes)

    internal fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        bytes.forEach { byte ->
            append(HEX[(byte.toInt() shr 4) and 0xf])
            append(HEX[byte.toInt() and 0xf])
        }
    }

    internal fun unhex(text: String): ByteArray? {
        if (text.isEmpty() || text.length % 2 != 0 || text.length > MAX_SIGNATURE_CHARS) return null
        val bytes = ByteArray(text.length / 2)
        for (index in bytes.indices) {
            val high = Character.digit(text[index * 2], 16)
            val low = Character.digit(text[index * 2 + 1], 16)
            if (high < 0 || low < 0) return null
            bytes[index] = ((high shl 4) or low).toByte()
        }
        return bytes
    }

    /** A 256-bit random key, created on first use in a private preferences file. */
    private object PreferencesKey : KeySource {
        private const val FILE = "pam-native-notification-launch"
        private const val ENTRY = "hmac-sha256"
        private val lock = Any()

        @Volatile
        private var cached: ByteArray? = null

        override fun key(context: Context): ByteArray {
            cached?.let { return it }
            synchronized(lock) {
                cached?.let { return it }
                val preferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
                val key = preferences.getString(ENTRY, null)?.let(::unhex)?.takeIf { it.size == KEY_BYTES }
                    ?: newKey().also { created -> preferences.edit(commit = true) { putString(ENTRY, hex(created)) } }
                cached = key
                return key
            }
        }
    }
}
