package mls

import uniffi.lidory_crypto_core.InviteeKeyPackage

/** What a key package says of whom it is for: their user UUID and signature key, see [keyPackageKeyOf]. */
internal class KeyPackageKey(val userUuid: String, val signatureKey: ByteArray)

/**
 * Whom [keyPackage], an MLS KeyPackage message as the server hands it out, is for and the signature
 * key its leaf holds, or null when it is no such message: the key a contact's phone uses now, which
 * the user verifies before trusting it, see `channel.ChannelKeyAlerts`.
 *
 * Read with nothing checked, its signature included: the key is only shown for the user to compare
 * its safety number with the contact's, and pinned once they matched, after which the library holds
 * every key package and Welcome of theirs to it, refusing any other key, a key package read wrong
 * included.
 *
 * RFC 9420, §6 and §10, as mls-rs writes them: the protocol version and the wire format,
 * `mls_key_package` being 5, as 16-bit integers, then the key package's version and cipher suite as
 * 16-bit integers, its init key, and its leaf: an encryption key, the signature key, and a
 * credential, `basic`, 1, as a 16-bit integer, holding the UUID. Every key a vector, see [TlsReader].
 */
internal fun keyPackageKeyOf(keyPackage: ByteArray): KeyPackageKey? {
    val message = TlsReader(keyPackage)

    if (message.number(2) != MLS_10 || message.number(2) != KEY_PACKAGE) return null

    if (message.number(2) != MLS_10) return null

    message.number(2) ?: return null
    message.vector() ?: return null
    message.vector() ?: return null

    val signatureKey = message.vector() ?: return null

    if (message.number(2) != BASIC_CREDENTIAL) return null

    val identity = message.vector() ?: return null

    return KeyPackageKey(userUuid = identity.decodeToString(), signatureKey = signatureKey)
}

/** The signature key the key package of [userUuid] among these holds, when it is theirs, see [keyPackageKeyOf]. */
internal fun List<InviteeKeyPackage>.signatureKeyOf(userUuid: String): ByteArray? =
    firstOrNull { it.userUuid == userUuid }
        ?.let { keyPackageKeyOf(it.keyPackage) }
        ?.takeIf { it.userUuid == userUuid }
        ?.signatureKey

private const val MLS_10 = 1L
private const val KEY_PACKAGE = 5L
private const val BASIC_CREDENTIAL = 1L
