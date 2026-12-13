package mls

import kotlinx.coroutines.runBlocking
import uniffi.lib_duckcount.MlsClient
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val USER = "22222222-2222-2222-2222-222222222222"
private const val ALICE = "11111111-1111-1111-1111-111111111111"
private const val BOB = "33333333-3333-3333-3333-333333333333"
private const val CAROL = "44444444-4444-4444-4444-444444444444"
private const val DAVE = "dddddddd-dddd-dddd-dddd-dddddddddddd"

/**
 * The copy this device keeps of every pin, see [PinCopyStore], checked against the pins of an MLS
 * client the library itself makes, as [MlsIdentityRepository] does as the client opens.
 */
class PinCopyTest {

    private val secret = ByteArray(32) { 7 }
    private val store = InMemoryMlsStore()
    private val user = MlsClient(userUuid = USER, secret = secret, store = store)

    private val alice = keyOf(ALICE)
    private val bob = keyOf(BOB)
    private val carol = keyOf(CAROL)

    /** The first open after the update keeps no copy yet: every pin the store holds becomes it. */
    @Test
    fun `an empty copy takes every pin the store holds`() = runBlocking<Unit> {
        user.pinIdentity(userUuid = ALICE, signatureKey = alice)
        user.pinIdentity(userUuid = BOB, signatureKey = bob)

        val check = user.checkPinsAgainst(kept = emptyMap(), vaultPins = emptyMap())

        assertEquals(setOf(ALICE, BOB), check.copy.keys)
        assertContentEquals(alice, check.copy[ALICE])
        assertTrue(check.conflicting.isEmpty())
    }

    /** A log-out empties the store: the copy puts back every pin, contacts or not. */
    @Test
    fun `a store a log-out emptied gets every pin back from the copy`() = runBlocking<Unit> {
        val back = loggedBackIn()

        val check = back.checkPinsAgainst(kept = mapOf(ALICE to alice, CAROL to carol), vaultPins = mapOf(BOB to bob))

        assertContentEquals(alice, back.pinnedSignatureKey(userUuid = ALICE))
        assertContentEquals(bob, back.pinnedSignatureKey(userUuid = BOB))
        assertContentEquals(carol, back.pinnedSignatureKey(userUuid = CAROL))
        assertEquals(setOf(ALICE, BOB, CAROL), check.copy.keys)
        assertTrue(check.conflicting.isEmpty())
    }

    /** The store holding another key than the copy keeps its pin, and the user is told. */
    @Test
    fun `a pin that differs from the copy stays and is a conflict`() = runBlocking<Unit> {
        user.pinIdentity(userUuid = ALICE, signatureKey = alice)

        val check = user.checkPinsAgainst(kept = mapOf(ALICE to carol, BOB to bob), vaultPins = emptyMap())

        assertEquals(setOf(ALICE), check.conflicting)
        assertContentEquals(alice, user.pinnedSignatureKey(userUuid = ALICE))
        assertContentEquals(bob, user.pinnedSignatureKey(userUuid = BOB))
        assertContentEquals(carol, check.copy[ALICE])
    }

    /** The device's copy wins over the vault's, which only fills what it lacks. */
    @Test
    fun `the vault's key for a contact disagreeing with the copy is a conflict`() = runBlocking<Unit> {
        val back = loggedBackIn()

        val check = back.checkPinsAgainst(kept = mapOf(ALICE to alice), vaultPins = mapOf(ALICE to bob))

        assertEquals(setOf(ALICE), check.conflicting)
        assertContentEquals(alice, back.pinnedSignatureKey(userUuid = ALICE))
    }

    /** One UUID the library would refuse must not have the whole copy refused with it. */
    @Test
    fun `a UUID in another form is left out of the copy`() = runBlocking<Unit> {
        val back = loggedBackIn()

        val check = back.checkPinsAgainst(kept = mapOf(DAVE.uppercase() to alice, BOB to bob), vaultPins = emptyMap())

        assertEquals(setOf(BOB), check.copy.keys)
        assertNull(back.pinnedSignatureKey(userUuid = DAVE))
        assertContentEquals(bob, back.pinnedSignatureKey(userUuid = BOB))
    }

    /** The pins made since the client opened join the copy, see [MlsIdentityRepository.copyPins]. */
    @Test
    fun `pins made since the open are copied`() = runBlocking<Unit> {
        user.pinIdentity(userUuid = ALICE, signatureKey = alice)
        user.pinIdentity(userUuid = BOB, signatureKey = bob)

        val check = user.copyPinsInto(kept = mapOf(ALICE to alice))

        assertEquals(setOf(ALICE, BOB), check.copy.keys)
        assertTrue(check.conflicting.isEmpty())
    }

    /** A pin lost and made anew to another key keeps the copy's, and is a conflict. */
    @Test
    fun `a pin made anew to another key than the copy's is a conflict`() = runBlocking<Unit> {
        user.pinIdentity(userUuid = ALICE, signatureKey = carol)

        val check = user.copyPinsInto(kept = mapOf(ALICE to alice))

        assertEquals(setOf(ALICE), check.conflicting)
        assertContentEquals(alice, check.copy[ALICE])
    }

    /**
     * The user found a new key theirs after a key-change alert, see [MlsIdentityRepository.repin]: a
     * store rolled back to the key cleared has it cleared again and the copy's pinned instead, and the
     * vault still holding the key cleared, its write having failed, is no conflict.
     */
    @Test
    fun `a key cleared comes back neither in the store nor as a conflict from the vault`() = runBlocking<Unit> {
        user.pinIdentity(userUuid = ALICE, signatureKey = alice)

        val check = user.checkPinsAgainst(
            kept = mapOf(ALICE to carol),
            vaultPins = mapOf(ALICE to alice),
            cleared = mapOf(ALICE to listOf(alice)),
        )

        assertTrue(check.conflicting.isEmpty())
        assertContentEquals(carol, user.pinnedSignatureKey(userUuid = ALICE))
        assertContentEquals(carol, check.copy[ALICE])
    }

    /** A key cleared and pinned again since is no longer kept aside: the copy's key is checked as any. */
    @Test
    fun `a key cleared that the copy holds again is not cleared`() = runBlocking<Unit> {
        user.pinIdentity(userUuid = ALICE, signatureKey = alice)

        val check = user.checkPinsAgainst(kept = mapOf(ALICE to alice), vaultPins = emptyMap(), cleared = mapOf(ALICE to listOf(alice)))

        assertTrue(check.conflicting.isEmpty())
        assertContentEquals(alice, user.pinnedSignatureKey(userUuid = ALICE))
    }

    /** The user's client once a log-out emptied its store, its key restored from the vault. */
    private fun loggedBackIn(): MlsClient = MlsClient.restore(
        userUuid = USER,
        secret = secret,
        store = InMemoryMlsStore(),
        signaturePrivateKey = user.signaturePrivateKey(),
        signaturePublicKey = user.signaturePublicKey(),
    )

    private fun keyOf(userUuid: String): ByteArray =
        MlsClient(userUuid = userUuid, secret = secret, store = InMemoryMlsStore()).signaturePublicKey()
}
