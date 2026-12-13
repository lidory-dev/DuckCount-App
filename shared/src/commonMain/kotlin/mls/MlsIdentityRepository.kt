package mls

import authenticationUtils.SessionKeeper
import authenticationUtils.getAuthenticatedUserUuid
import authenticationUtils.getRootKey
import database.data.local.dao.IdentityConflictDao
import database.data.local.entity.IdentityConflictEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import push.WakeList
import uniffi.lib_duckcount.MlsClient
import uniffi.lidory_crypto_core.MlsException
import uniffi.lidory_crypto_core.MlsStore
import util.EmptyResult
import util.Result
import vault.VaultRepository

/**
 * The signed-in user's MLS client, opened with the identity their vault holds.
 *
 * The vault is the source of truth for that identity, the device only a copy of it:
 * a log-out wipes the local database and a reinstall loses it, while every peer has
 * pinned the key it carries. So the client is always opened from the vault, restoring
 * the backed-up key when there is one, and backing up the device's key the first time
 * there is none.
 *
 * The same goes for the identities the user pinned for their contacts, which the vault
 * holds too and which go back into the client before anything gets hold of it. Building a
 * channel or joining one pins whatever identity the key package or the Welcome carries, and
 * all of it goes through this client, so one opened without its pins, as a log-out leaves
 * it, would let the server decide who each contact is, the one thing pinning is for. So does the
 * copy this device keeps of every pin, see [PinCopyStore], which the vault's cannot be, holding
 * contacts alone: those the user pinned in a group before sending them a request, say.
 *
 * One client is opened per process and kept for the rest of it. That is required, not
 * merely cheaper (opening one derives its storage key with Argon2id): two clients over
 * the same store would interleave writes the library only serialises within one client.
 * It is also enough, since ending a session restarts the process, so a client never
 * outlives the user it was opened for.
 */
class MlsIdentityRepository(
    private val mlsStore: MlsStore,
    private val vaultRepository: VaultRepository,
    private val identityConflictDao: IdentityConflictDao,
    private val wakeList: WakeList,
    private val pinCopyStore: PinCopyStore,
) : SessionKeeper {
    private val mutex = Mutex()

    private var opened: MlsClient? = null

    /**
     * The user's MLS client, opening it on the first call.
     *
     * The first call reads the vault, and writes to it on an account that never backed
     * an identity up. A failure leaves nothing cached, so the next call starts over.
     */
    suspend fun client(): Result<MlsClient, MlsIdentityError> =
        mutex.withLock {
            opened?.let { Result.Success(it) } ?: open()
        }

    private suspend fun open(): Result<MlsClient, MlsIdentityError> {
        val client = when (val identity = openIdentity()) {
            is Result.Success -> identity.data
            is Result.Error -> return identity
        }

        val restored = checkPins(client = client)

        if (restored is Result.Error) {
            // Not kept, since nothing may use it without its pins. The next attempt opens it
            // again and restores them again.
            client.close()

            return Result.Error(restored.error)
        }

        opened = client

        return Result.Success(client)
    }

    /** Opens the client with the identity the vault holds, or with the device's own. */
    private suspend fun openIdentity(): Result<MlsClient, MlsIdentityError> {
        val userUuid = getAuthenticatedUserUuid()
            ?: return Result.Error(MlsIdentityError.MissingSession)

        val rootKey = getRootKey() ?: return Result.Error(MlsIdentityError.MissingSession)

        val stored = when (val read = vaultRepository.getMlsSignatureKey()) {
            is Result.Success -> read.data
            is Result.Error -> return Result.Error(MlsIdentityError.Vault(read.error))
        }

        if (stored != null) {
            val backup = MlsSignatureKeyBackup.parse(plaintext = stored)
                ?: return Result.Error(MlsIdentityError.Crypto)

            val client = openClient {
                MlsClient.restore(
                    userUuid = userUuid,
                    secret = rootKey,
                    store = mlsStore,
                    signaturePrivateKey = backup.privateKey,
                    signaturePublicKey = backup.publicKey,
                )
            } ?: return Result.Error(MlsIdentityError.Crypto)

            return Result.Success(client)
        }

        // Nothing backed up yet, so the identity this device holds becomes the account's,
        // generated on the spot if it holds none either.
        val client = openClient {
            MlsClient(userUuid = userUuid, secret = rootKey, store = mlsStore)
        } ?: return Result.Error(MlsIdentityError.Crypto)

        val backup = MlsSignatureKeyBackup(
            privateKey = client.signaturePrivateKey(),
            publicKey = client.signaturePublicKey(),
        )

        val write = vaultRepository.setMlsSignatureKey(signatureKey = backup.serialize())

        if (write is Result.Error) {
            // Not kept: a client whose identity exists on this device alone is one the
            // next log-out destroys. The key stays in the local store, so the next attempt
            // opens the same one and backs it up.
            client.close()

            return Result.Error(MlsIdentityError.Vault(write.error))
        }

        return Result.Success(client)
    }

    /**
     * Runs [block] with a client for what touches nothing but this device, deleting a group's stored
     * state, say. [client] reads the vault to open, so it fails with no server, where this works from
     * what the device stores itself, the identity every earlier open left there: the client already
     * open if there is one, or else one opened for [block] alone. Held under [mutex] and closed after
     * it, so that no other client opens beside it, and never handed out: it holds no pins, which
     * nothing that deletes needs.
     *
     * Throws whatever [block] throws.
     */
    suspend fun withLocalClient(block: suspend (MlsClient) -> Unit): EmptyResult<MlsIdentityError> =
        mutex.withLock {
            opened?.let { client ->
                block(client)

                return@withLock Result.Success(Unit)
            }

            val userUuid = getAuthenticatedUserUuid() ?: return@withLock Result.Error(MlsIdentityError.MissingSession)

            val rootKey = getRootKey() ?: return@withLock Result.Error(MlsIdentityError.MissingSession)

            val client = openClient { MlsClient(userUuid = userUuid, secret = rootKey, store = mlsStore) }
                ?: return@withLock Result.Error(MlsIdentityError.Crypto)

            try {
                block(client)
            } finally {
                client.close()
            }

            Result.Success(Unit)
        }

    /**
     * Checks the pins [client] holds against the copy this device keeps of every pin, with the
     * identity the vault holds for each of the user's contacts and former contacts where the copy
     * holds none, see [vault.ContactBook.pins], and puts
     * back whatever the client lacks, see [checkPinsAgainst]: after a log-out, every one of them.
     * Before anything else gets hold of the client, as the library asks.
     *
     * On every open rather than once, which costs a vault read and nothing else: pinning a key
     * already pinned changes nothing, and there is then no state saying the pins are back that could
     * disagree with the store they live in.
     *
     * A user whose identity is in doubt keeps the pin they have, and is blocked, see
     * [IdentityConflictEntity], which stops them waking the user there and then, see [WakeList].
     */
    private suspend fun checkPins(client: MlsClient): EmptyResult<MlsIdentityError> {
        val vaultPins = when (val read = vaultRepository.getContactBook()) {
            is Result.Success -> read.data.pins
            is Result.Error -> return Result.Error(MlsIdentityError.Vault(read.error))
        }

        val userUuid = client.userUuid()
        val kept = pinCopyStore.read(userUuid = userUuid)
        val cleared = pinCopyStore.readCleared(userUuid = userUuid)

        val check = try {
            client.checkPinsAgainst(kept = kept, vaultPins = vaultPins, cleared = cleared)
        } catch (_: MlsException) {
            return Result.Error(MlsIdentityError.Crypto)
        }

        if (check.copy.keys != kept.keys) pinCopyStore.write(userUuid = userUuid, pins = check.copy)

        reportConflicts(check.conflicting)

        return Result.Success(Unit)
    }

    /**
     * Adds to the copy this device keeps of every pin, see [PinCopyStore], the pins the client open
     * in this process holds and the copy lacks, see [copyPinsInto]: those made since it opened. What
     * every sync of the user's contacts ends with, and the end of a session begins with, see [keep].
     * A user whose identity is in doubt is blocked, as at an open, see [checkPins]. Nothing at all
     * with no client open, and nothing should the client or the copy fail: the next open takes them
     * in.
     */
    suspend fun copyPins() {
        mutex.withLock {
            val client = opened ?: return

            try {
                val userUuid = client.userUuid()
                val kept = pinCopyStore.read(userUuid = userUuid)
                val check = client.copyPinsInto(kept = kept)

                if (check.copy.keys != kept.keys) pinCopyStore.write(userUuid = userUuid, pins = check.copy)

                reportConflicts(check.conflicting)
            } catch (_: MlsException) {
                // See above.
            } catch (_: IllegalStateException) {
                // A device locked, see above.
            }
        }
    }

    /**
     * Pins [signatureKey] for [peerUuid] in place of the key pinned for them, the user having found
     * it theirs after a key-change alert, comparing safety numbers with them, see
     * [group.GroupKeyAlerts], everywhere this device keeps a pin, in this order: the key cleared is
     * kept aside and the copy takes the new one, see [PinCopyStore], then the library clears the
     * old pin and pins the new one, see [MlsClient.clearIdentityPin], and the block a conflict over
     * them put up is lifted, see [IdentityConflictEntity]. A process that dies between the first two
     * has the next open finish the second, see [checkPinsAgainst]. The vault's pin is the caller's,
     * see [database.data.repository.ContactRepository.repin].
     *
     * Returns the key cleared, null when none was pinned, or why the client did not open or its
     * storage failed. Throws [IllegalStateException] when the device is locked.
     */
    suspend fun repin(peerUuid: String, signatureKey: ByteArray): Result<ByteArray?, MlsIdentityError> {
        val client = when (val opening = client()) {
            is Result.Success -> opening.data
            is Result.Error -> return opening
        }

        return mutex.withLock {
            try {
                val pinned = client.pinnedSignatureKeyFor(peerUuid = peerUuid)
                val userUuid = client.userUuid()

                if (pinned == null || !pinned.contentEquals(signatureKey)) {
                    val cleared = pinCopyStore.readCleared(userUuid = userUuid)
                    val clearedForPeer = cleared[peerUuid].orEmpty().filterNot { it.contentEquals(signatureKey) } +
                        listOfNotNull(pinned)

                    pinCopyStore.writeCleared(userUuid = userUuid, cleared = cleared + (peerUuid to clearedForPeer))
                    pinCopyStore.write(userUuid = userUuid, pins = pinCopyStore.read(userUuid = userUuid) + (peerUuid to signatureKey))

                    withContext(Dispatchers.IO) {
                        client.clearIdentityPin(userUuid = peerUuid)
                        client.pinIdentity(userUuid = peerUuid, signatureKey = signatureKey)
                    }
                }

                identityConflictDao.delete(peerUuid = peerUuid)
                wakeList.rebuild()

                Result.Success(pinned)
            } catch (_: MlsException) {
                Result.Error(MlsIdentityError.Crypto)
            }
        }
    }

    /**
     * The keys the user cleared the pins of, by the user each was pinned for, see [repin]: what a
     * backup to the vault may replace there, see [vault.ContactBook.with]. Empty with no session.
     */
    suspend fun clearedPins(): Map<String, List<ByteArray>> {
        val userUuid = getAuthenticatedUserUuid() ?: return emptyMap()

        return pinCopyStore.readCleared(userUuid = userUuid)
    }

    /** Copies the pins of the session ending, see [copyPins]. */
    override suspend fun keep() = copyPins()

    override fun forget(userUuid: String) {
        try {
            pinCopyStore.clear(userUuid = userUuid)
        } catch (_: IllegalStateException) {
            // Never throws, see SessionKeeper.
        }
    }

    /** Blocks each of [peerUuids], whose identity is in doubt, see [IdentityConflictEntity]. */
    private suspend fun reportConflicts(peerUuids: Set<String>) {
        if (peerUuids.isEmpty()) return

        peerUuids.forEach { identityConflictDao.insert(IdentityConflictEntity(peerUuid = it)) }

        wakeList.rebuild()
    }

    /**
     * Runs [open] off the main thread, which the library blocks on its storage and on
     * deriving the storage key, or returns null when the library refuses.
     */
    private suspend fun openClient(open: () -> MlsClient): MlsClient? =
        withContext(Dispatchers.IO) {
            try {
                open()
            } catch (_: MlsException) {
                null
            }
        }
}

