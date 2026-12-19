package mls

import uniffi.lib_duckcount.MlsClient
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

private const val ALICE = "11111111-1111-1111-1111-111111111111"

/** Whom [keyPackageKeyOf] reads key packages the library itself makes to be for, and under which key. */
class KeyPackageKeyTest {

    private val alice = MlsClient(userUuid = ALICE, secret = ByteArray(32) { 1 }, store = InMemoryMlsStore())

    @Test
    fun `a one-time key package is read as its maker's under their signature key`() {
        val read = assertNotNull(keyPackageKeyOf(alice.inviteeKeyPackage().keyPackage))

        assertEquals(ALICE, read.userUuid)
        assertContentEquals(alice.signaturePublicKey(), read.signatureKey)
    }

    @Test
    fun `a last-resort key package is read the same`() {
        val read = assertNotNull(keyPackageKeyOf(alice.inviteeKeyPackage(isLastResort = true).keyPackage))

        assertEquals(ALICE, read.userUuid)
        assertContentEquals(alice.signaturePublicKey(), read.signatureKey)
    }

    @Test
    fun `what is no key package is read as nothing`() {
        val keyPackage = alice.inviteeKeyPackage().keyPackage

        assertNull(keyPackageKeyOf(ByteArray(0)))
        assertNull(keyPackageKeyOf(keyPackage.copyOfRange(0, 12)))
        assertNull(keyPackageKeyOf(keyPackage.copyOf().also { it[3] = 4 }))
    }
}
