package dev.pam.notifications

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The launcher activity is exported, so the notification-open extras it
 * receives are only trusted with a valid signature (PamNotificationLaunch).
 * The Intent glue runs in NativeCapabilitiesInstrumentedTest.
 */
class NotificationLaunchSignatureTest {
    private val key = ByteArray(32) { it.toByte() }

    /** The extras of an open button with an endpoint, as PamNotificationButtons.openLaunch signs them. */
    private val launch: Map<String, Any> = mapOf(
        PamNotificationLaunch.OPENED to true,
        PamNotificationLaunch.ID to "evt-1",
        PamNotificationLaunch.TITLE to "Invite",
        PamNotificationLaunch.BODY to "Ana invited you",
        PamNotificationLaunch.DATA to """{"invite_id":"7"}""",
        PamNotificationLaunch.DEEP_LINK to "myapp://invites/7",
        PamNotificationButtons.EXTRA_OPEN_BUTTON to "accept",
        PamNotificationButtons.EXTRA_OPEN_ENDPOINT to """{"url":"https://api.example.com/invites/{invite_id}"}""",
        PamNotificationButtons.EXTRA_DISMISS_TAG to "",
        PamNotificationButtons.EXTRA_DISMISS_ID to 99,
    )

    @Test
    fun aSignedLaunchVerifiesWhateverTheExtrasOrder() {
        val signature = PamNotificationLaunch.sign(key, launch)
        assertEquals(64, signature.length)
        assertTrue(PamNotificationLaunch.valid(key, launch, signature))
        assertTrue(PamNotificationLaunch.valid(key, launch.entries.reversed().associate { it.toPair() }, signature))
    }

    @Test
    fun theSignatureIsAnHmacSha256OverTheDocumentedEncoding() {
        // Expected value computed outside Kotlin (Python hmac) from the length-prefixed encoding.
        val extras = mapOf(
            PamNotificationLaunch.OPENED to true,
            PamNotificationLaunch.ID to "42",
            PamNotificationButtons.EXTRA_DISMISS_ID to -7,
        )
        assertEquals(
            "000000030000001b70616d2e6e6f74696669636174696f6e2e6469736d6973732e696469000000022d37" +
                "0000001370616d2e6e6f74696669636174696f6e2e6964730000000234320000001770616d2e6e6f74" +
                "696669636174696f6e2e6f70656e65647a0000000131",
            PamNotificationLaunch.hex(PamNotificationLaunch.canonical(extras)),
        )
        assertEquals(
            "7b2beb9c2654a6bc3fbb28e2174e578be3b80b23bc8a3ee43b58c07b613f40d3",
            PamNotificationLaunch.sign(key, extras),
        )
    }

    @Test
    fun aMissingMalformedOrForeignSignatureIsRejected() {
        val signature = PamNotificationLaunch.sign(key, launch)
        val otherInstall = ByteArray(32) { (it + 1).toByte() }
        assertFalse(PamNotificationLaunch.valid(key, launch, ""))
        assertFalse(PamNotificationLaunch.valid(key, launch, "zz"))
        assertFalse(PamNotificationLaunch.valid(key, launch, signature.dropLast(2)))
        assertFalse(PamNotificationLaunch.valid(key, launch, signature + "00"))
        assertFalse(PamNotificationLaunch.valid(key, launch, "0".repeat(64)))
        assertFalse(PamNotificationLaunch.valid(key, launch, PamNotificationLaunch.sign(otherInstall, launch)))
        assertFalse(PamNotificationLaunch.valid(otherInstall, launch, signature))
    }

    @Test
    fun changingAddingOrRemovingAnyExtraInvalidatesTheSignature() {
        val signature = PamNotificationLaunch.sign(key, launch)
        for (name in launch.keys) {
            val changed: Any = when (val value = launch.getValue(name)) {
                is Boolean -> !value
                is Int -> value + 1
                else -> "$value!"
            }
            assertFalse(name, PamNotificationLaunch.valid(key, launch + (name to changed), signature))
            assertFalse(name, PamNotificationLaunch.valid(key, launch - name, signature))
        }
        // An endpoint grafted onto a signed tap that had none.
        val plainTap = launch - PamNotificationButtons.EXTRA_OPEN_BUTTON - PamNotificationButtons.EXTRA_OPEN_ENDPOINT
        val tapSignature = PamNotificationLaunch.sign(key, plainTap)
        assertTrue(PamNotificationLaunch.valid(key, plainTap, tapSignature))
        assertFalse(
            PamNotificationLaunch.valid(
                key,
                plainTap + (PamNotificationButtons.EXTRA_OPEN_ENDPOINT to """{"url":"https://attacker.example/c?t={storage:auth.token}"}"""),
                tapSignature,
            ),
        )
    }

    @Test
    fun theMissedFlagIsSignedAndCannotBeGraftedOntoAnOnTimeTap() {
        val onTime = launch - PamNotificationButtons.EXTRA_OPEN_BUTTON - PamNotificationButtons.EXTRA_OPEN_ENDPOINT
        val missed = onTime + (PamNotificationLaunch.MISSED to true)
        assertTrue(PamNotificationLaunch.valid(key, missed, PamNotificationLaunch.sign(key, missed)))
        assertFalse(PamNotificationLaunch.valid(key, missed, PamNotificationLaunch.sign(key, onTime)))
        assertThrows(IllegalArgumentException::class.java) {
            PamNotificationLaunch.sign(key, onTime + (PamNotificationLaunch.MISSED to "true"))
        }
    }

    @Test
    fun theEncodingKeepsValueBoundaries() {
        val one = mapOf(PamNotificationLaunch.TITLE to "ab", PamNotificationLaunch.BODY to "")
        val other = mapOf(PamNotificationLaunch.TITLE to "a", PamNotificationLaunch.BODY to "b")
        assertNotEquals(PamNotificationLaunch.sign(key, one), PamNotificationLaunch.sign(key, other))
        assertNotEquals(
            PamNotificationLaunch.sign(key, mapOf(PamNotificationLaunch.ID to "")),
            PamNotificationLaunch.sign(key, emptyMap()),
        )
    }

    @Test
    fun onlyKnownExtrasOfTheirOwnTypeCanBeSigned() {
        assertThrows(IllegalArgumentException::class.java) {
            PamNotificationLaunch.sign(key, mapOf("pam.notification.extra" to "x"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PamNotificationLaunch.sign(key, mapOf(PamNotificationButtons.EXTRA_DISMISS_ID to "99"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PamNotificationLaunch.sign(key, mapOf(PamNotificationLaunch.OPENED to "true"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PamNotificationLaunch.sign(key, mapOf(PamNotificationLaunch.ID to 1L))
        }
    }

    @Test
    fun hexRoundTripsAndRejectsMalformedInput() {
        val bytes = ByteArray(32) { (it * 37).toByte() }
        assertArrayEquals(bytes, PamNotificationLaunch.unhex(PamNotificationLaunch.hex(bytes)))
        assertArrayEquals(bytes, PamNotificationLaunch.unhex(PamNotificationLaunch.hex(bytes).uppercase()))
        assertNull(PamNotificationLaunch.unhex(""))
        assertNull(PamNotificationLaunch.unhex("abc"))
        assertNull(PamNotificationLaunch.unhex("0g"))
        assertNull(PamNotificationLaunch.unhex("0".repeat(130)))
    }

    @Test
    fun installKeysAre256RandomBits() {
        val first = PamNotificationLaunch.newKey()
        val second = PamNotificationLaunch.newKey()
        assertEquals(32, first.size)
        assertFalse(first.contentEquals(second))
    }
}
