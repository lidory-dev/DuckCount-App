package mls

import eu.anifantakis.lib.ksafe.KSafe
import eu.anifantakis.lib.ksafe.KSafeEncryptedProtection
import eu.anifantakis.lib.ksafe.KSafeWriteMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import uniffi.lib_duckcount.MlsClient
import uniffi.lidory_crypto_core.MlsException
import uniffi.lidory_crypto_core.PinnedIdentity
import kotlin.io.encoding.Base64

/**
 * The copy this device keeps of every identity pin its MLS store holds, by user UUID, see
 * [MlsIdentityRepository]: kept outside that store, so that a store that lost pins, as every log-out
 * empties it, or was rolled back, gets them back as the client opens, see
 * [uniffi.lib_duckcount.MlsClient.checkPinCopy].
 */
interface PinCopyStore {

    /** The copy kept for the user [userUuid], empty when none is. */
    suspend fun read(userUuid: String): Map<String, ByteArray>

    /** Replaces the copy kept for the user [userUuid] with [pins]. */
    suspend fun write(userUuid: String, pins: Map<String, ByteArray>)

    /** Forgets the copy kept for the user [userUuid], whose account is gone. */
    fun clear(userUuid: String)
}

/**
 * [PinCopyStore] in the vault, one entry per user, written as a JSON object of Base64 keys.
 *
 * Kept past the end of a session, whatever ends it, the copy being what the user's next log-in on
 * this device puts the pins back from, and dropped only with the account, see
 * [account.AccountDeletion]. Its entries are sealed under a key the device's keystore holds, so a
 * backup of the device restored on another one brings none back.
 */
class VaultPinCopyStore(private val vault: KSafe) : PinCopyStore {

    override suspend fun read(userUuid: String): Map<String, ByteArray> {
        val stored = vault.get<String?>(keyOf(userUuid), defaultValue = null) ?: return emptyMap()

        val entries = runCatching { Json.decodeFromString(JsonObject.serializer(), stored) }.getOrNull()
            ?: return emptyMap()

        return entries.mapNotNull { (peerUuid, encoded) ->
            val key = (encoded as? JsonPrimitive)?.contentOrNull
                ?.let { runCatching { Base64.Default.decode(it) }.getOrNull() }
                ?: return@mapNotNull null

            peerUuid to key
        }.toMap()
    }

    override suspend fun write(userUuid: String, pins: Map<String, ByteArray>) {
        val json = JsonObject(pins.mapValues { (_, key) -> JsonPrimitive(Base64.Default.encode(key)) })

        vault.put(
            key = keyOf(userUuid),
            value = json.toString(),
            mode = KSafeWriteMode.Encrypted(
                protection = KSafeEncryptedProtection.DEFAULT,
                requireUnlockedDevice = true,
            ),
        )
    }

    override fun clear(userUuid: String) {
        vault.deleteDirect(key = keyOf(userUuid))
    }

    private fun keyOf(userUuid: String) = "$PIN_COPY_PREFIX$userUuid"
}

/** What the vault entry of each user's [VaultPinCopyStore] is named after, their UUID following. */
private const val PIN_COPY_PREFIX = "mlsPinCopy."

/**
 * What comparing the pins a client holds with their copy came to, see [checkPinsAgainst] and
 * [copyPinsInto]: the [copy] to keep from now on, and the users whose identity is in doubt,
 * [conflicting], the client and a copy holding two keys for them.
 */
internal class PinCheck(val copy: Map<String, ByteArray>, val conflicting: Set<String>)

/**
 * Checks the pins this client holds against [kept], the copy this device keeps of every pin, see
 * [PinCopyStore], with [vaultPins], the key the vault holds for each of the user's contacts, where
 * [kept] holds none, and puts back whatever the client lacks, see [MlsClient.checkPinCopy]: after a
 * log-out, every one of them. The copy returned takes in the pins the client holds and [kept] lacked:
 * at the first check after the update to the pin map, every pin the store holds.
 *
 * A user the client holds another key for than the copy, or the vault another key for than [kept],
 * keeps the pin they have, and is among [PinCheck.conflicting]. A UUID not in the one form the
 * library takes is left out: refused, it would have the whole copy refused with it. Nothing is ever
 * cleared: the app clears no pin, see [MlsClient.clearIdentityPin].
 *
 * Throws [MlsException] when the client's storage fails.
 */
internal suspend fun MlsClient.checkPinsAgainst(
    kept: Map<String, ByteArray>,
    vaultPins: Map<String, ByteArray>,
): PinCheck {
    val conflicting = mutableSetOf<String>()
    val copy = kept.filterKeys { it.isCanonicalUuid() }.toMutableMap()

    vaultPins.filterKeys { it.isCanonicalUuid() }.forEach { (peerUuid, signatureKey) ->
        val copied = copy.getOrPut(peerUuid) { signatureKey }

        if (!copied.contentEquals(signatureKey)) conflicting += peerUuid
    }

    val check = withContext(Dispatchers.IO) {
        checkPinCopy(
            copy = copy.map { (peerUuid, signatureKey) -> PinnedIdentity(peerUuid, signatureKey) },
            cleared = emptyList(),
        )
    }

    conflicting += check.mismatchedUserUuids

    check.uncopiedPins.forEach { pin -> copy.getOrPut(pin.userUuid) { pin.signatureKey } }

    return PinCheck(copy = copy, conflicting = conflicting)
}

/**
 * Adds to [kept], the copy this device keeps of every pin, the pins this client holds and [kept]
 * lacks: those made since it opened, see [MlsIdentityRepository.copyPins]. A user the client holds
 * another key for than [kept], whose pin it lost and made anew, keeps the copy's key there, and is
 * among [PinCheck.conflicting].
 *
 * Throws [MlsException] when the client's storage fails.
 */
internal suspend fun MlsClient.copyPinsInto(kept: Map<String, ByteArray>): PinCheck {
    val copy = kept.toMutableMap()
    val conflicting = mutableSetOf<String>()

    withContext(Dispatchers.IO) { pinnedIdentities() }.forEach { pin ->
        val copied = copy.getOrPut(pin.userUuid) { pin.signatureKey }

        if (!copied.contentEquals(pin.signatureKey)) conflicting += pin.userUuid
    }

    return PinCheck(copy = copy, conflicting = conflicting)
}

/**
 * Whether this is a UUID in the one form the library takes, hyphenated and lowercase: any other is
 * refused, see [MlsClient.checkPinCopy].
 */
private fun String.isCanonicalUuid(): Boolean = CANONICAL_UUID.matches(this)

private val CANONICAL_UUID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
