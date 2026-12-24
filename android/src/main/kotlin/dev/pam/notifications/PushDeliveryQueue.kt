package dev.pam.notifications

import org.json.JSONArray
import org.json.JSONObject

/**
 * One receipt waiting to be sent (PushRenderingRule::deliveredEndpoint()).
 * [variables] holds only the push data the endpoint uses, never the message,
 * and no credential: the account's token is read when the request is made.
 */
internal data class PushReceipt(
    val identity: String,
    val sequence: Long,
    val endpoint: JSONObject,
    val variables: Map<String, String>,
    val attempts: Int = 0,
    val queuedAt: Long = 0,
    /** Accounts whose credential the endpoint uses; signing one out drops the receipt. */
    val accounts: List<String> = emptyList(),
) {
    companion object {
        private const val MAX_VARIABLES = 4_096
        private val BUILT_IN = setOf("uuid", "now", "action_id")

        /** The receipt [rule] asks for this push, or null when it wants none. */
        fun from(rule: JSONObject, variables: Map<String, String>, now: Long, credentials: (String) -> String?): PushReceipt? {
            val spec = rule.optJSONObject("delivered") ?: return null
            val endpoint = spec.optJSONObject("endpoint") ?: return null
            val keyTemplate = spec.optString("key")
            val sequenceTemplate = spec.optString("sequence")
            if (!filled(NotificationTemplate.names(keyTemplate + sequenceTemplate), variables)) return null

            val merged = sequenceTemplate.isNotEmpty()
            val sequence = if (merged) {
                NotificationTemplate.render(sequenceTemplate, variables).trim().toLongOrNull()?.takeIf { it > 0 } ?: return null
            } else {
                1L
            }
            val names = strings(endpoint).flatMap(NotificationTemplate::names).distinct()
            val known = if (merged) variables + ("sequence" to sequence.toString()) else variables
            if (!filled(names, known) || NotificationEndpoint.missingCredential(endpoint, variables, credentials)) return null

            if (NotificationEndpoint.dotSegments(NotificationTemplate.render(endpoint.optString("url"), known))) return null

            val used = (names + names.flatMap(NotificationTemplate::credentialFields))
                .filter { it in variables && !(merged && it == "sequence") }
                .associateWith(variables::getValue)
            if (used.entries.sumOf { it.key.length + it.value.length } > MAX_VARIABLES) return null
            // Two accounts of this device, or two endpoints, never merge.
            val accounts = names.map { NotificationTemplate.credentialAccount(it, variables) }.filter(String::isNotEmpty)
                .map(PamNotificationCredentials::normalize).distinct().sorted()
            val key = if (merged) NotificationTemplate.render(keyTemplate, variables) else variables["_id"].orEmpty()
            val identity = JSONArray(listOf(endpoint.optString("url"), JSONArray(accounts), key)).toString()

            return PushReceipt(PamNotificationCredentials.slot(identity), sequence, endpoint, used, queuedAt = now, accounts = accounts)
        }

        /** True when the push carries a value for every data field in [names]. */
        private fun filled(names: List<String>, variables: Map<String, String>): Boolean = names.all { name ->
            !variables[name].isNullOrBlank() || (name !in variables && name in BUILT_IN) ||
                name.startsWith("storage:") || NotificationTemplate.credentialFields(name).isNotEmpty()
        }

        private fun strings(value: Any?): List<String> = when (value) {
            is JSONObject -> value.keys().asSequence().toList().flatMap { strings(value.get(it)) }
            is JSONArray -> (0 until value.length()).flatMap { strings(value.get(it)) }
            is String -> listOf(value)
            else -> emptyList()
        }

        fun fromJson(json: JSONObject): PushReceipt? = runCatching {
            val stored = json.getJSONObject("variables")
            PushReceipt(
                identity = json.getString("identity"),
                sequence = json.getLong("sequence"),
                endpoint = json.getJSONObject("endpoint"),
                variables = stored.keys().asSequence().toList().associateWith(stored::getString),
                attempts = json.getInt("attempts"),
                queuedAt = json.getLong("queuedAt"),
                accounts = json.getJSONArray("accounts").let { list -> (0 until list.length()).map(list::getString) },
            )
        }.getOrNull()
    }

    /** What the endpoint templates see: {sequence} is the highest one merged. */
    fun requestVariables(): Map<String, String> = mapOf("sequence" to sequence.toString()) + variables

    fun toJson(): JSONObject = JSONObject()
        .put("identity", identity)
        .put("sequence", sequence)
        .put("endpoint", endpoint)
        .put("variables", JSONObject(variables))
        .put("attempts", attempts)
        .put("queuedAt", queuedAt)
        .put("accounts", JSONArray(accounts))
}

/** Bounded queue of receipts, one per subject. Not thread-safe: PamPushDelivery holds the lock. */
internal class PushDeliveryQueue private constructor(private val receipts: LinkedHashMap<String, PushReceipt>) {
    val size: Int get() = receipts.size

    /** False when an equal or higher sequence of the subject already waits. */
    fun add(receipt: PushReceipt): Boolean {
        val waiting = receipts[receipt.identity]
        if (waiting != null && waiting.sequence >= receipt.sequence) return false
        receipts.remove(receipt.identity)
        receipts[receipt.identity] = receipt
        while (receipts.size > MAX_RECEIPTS) receipts.remove(receipts.keys.first())
        return true
    }

    /** Reserves an attempt of the least tried receipt, so one that keeps failing never holds the others. */
    fun begin(now: Long): PushReceipt? {
        receipts.values.removeAll { now - it.queuedAt > MAX_AGE_MS || it.queuedAt - now > MAX_AGE_MS || it.attempts >= MAX_ATTEMPTS }
        val next = receipts.values.minByOrNull(PushReceipt::attempts) ?: return null
        return next.copy(attempts = next.attempts + 1).also { receipts[it.identity] = it }
    }

    /** The server answered for good: a higher sequence that arrived meanwhile stays. */
    fun settle(sent: PushReceipt) {
        if ((receipts[sent.identity] ?: return).sequence <= sent.sequence) receipts.remove(sent.identity)
    }

    /** Android stopped the job before an answer: the attempt does not count. */
    fun release(sent: PushReceipt) {
        val waiting = receipts[sent.identity] ?: return
        if (waiting.sequence == sent.sequence) receipts[sent.identity] = waiting.copy(attempts = (waiting.attempts - 1).coerceAtLeast(0))
    }

    /** Forgets the receipts of accounts that no longer [signedIn]. */
    fun retain(signedIn: (String) -> Boolean) {
        receipts.values.removeAll { receipt -> !receipt.accounts.all(signedIn) }
    }

    fun json(): String = JSONArray().also { list -> receipts.values.forEach { list.put(it.toJson()) } }.toString()

    companion object {
        const val MAX_RECEIPTS = 128
        const val MAX_ATTEMPTS = 6
        const val MAX_AGE_MS = 24 * 60 * 60 * 1_000L

        fun from(json: String?): PushDeliveryQueue {
            val list = runCatching { JSONArray(json ?: "[]") }.getOrDefault(JSONArray())
            val receipts = LinkedHashMap<String, PushReceipt>()
            for (index in 0 until list.length()) {
                list.optJSONObject(index)?.let(PushReceipt::fromJson)?.let { receipts[it.identity] = it }
            }
            return PushDeliveryQueue(receipts)
        }

        /** No answer, timeout, rate limit and server errors; anything else is final. */
        fun retryable(status: Int): Boolean = status <= 0 || status == 408 || status == 425 || status == 429 || status >= 500
    }
}
