package channel

import contact.ContactSyncError
import database.data.local.dao.ContactDao
import database.data.local.dao.IdentityConflictDao
import database.data.local.dao.KeyAlertDao
import database.data.local.dao.UserDao
import database.data.local.entity.ChannelKeyAlertEntity
import database.data.local.entity.ContactKeyChangeEntity
import database.data.local.entity.IdentityConflictEntity
import database.data.repository.ContactRepository
import group.KeyAlertError
import group.KeyToVerify
import group.unlessLocked
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import mls.KeyPackageApi
import mls.MlsIdentityError
import mls.MlsIdentityRepository
import mls.keyPackageKeyOf
import mls.pinnedSignatureKeyFor
import mls.rosterOf
import mls.safetyNumberForKeyOf
import mls.safetyNumberWith
import push.WakeList
import uniffi.lib_duckcount.MlsClient
import uniffi.lidory_crypto_core.MlsException
import util.EmptyResult
import util.NetworkError
import util.Result
import kotlin.io.encoding.Base64

/** A key-change alert in the channel to a peer, as the user is shown it, see [ChannelKeyAlerts]. */
data class ChannelKeyAlert(
    val peerUuid: String,

    /** Their name, or null while this device has yet to read it. */
    val peerName: String?,
)

/**
 * Settles the key-change alerts of the user's channels, see [ChannelKeyAlertEntity]: the peer's
 * update of their own leaf refused for holding another key than the one this device pinned for
 * them, which the direct-message sync read no further, see [message.DirectMessageSync], as the
 * `# Key-change alerts` documentation of [MlsClient.clearIdentityPin] has it.
 *
 * Their key is in the channel's tree, the update holding them to their leaf, see [keyToVerify],
 * whose safety number the user compares with the one their device shows. Found theirs, see
 * [confirm], it is pinned anew everywhere a pin lives, as for a group, see
 * [MlsIdentityRepository.repin], and the alert goes, the channel kept: the update held passes the
 * pin then, and the direct-message sync reads it and everything the peer sent after it. Every group
 * alert naming the peer goes with it, see [KeyAlertDao.deleteAlertsNaming], for the Commit each held
 * to be read again under the new pin. A key the device pins already, though it did not as the update
 * was refused, is settled the same way, without digits, see [finish]. Found not,
 * see [reject], the pin stays, the channel is deleted, see [DirectChannelRepository.forget], and the
 * peer is blocked, see [IdentityConflictEntity]: somebody stands between the two users. An alert
 * naming no group the channel holds counts as none, see [KeyAlertDao.getChannelAlert]: one naming a
 * group it dropped holds nothing back, so there is nothing to show or settle, and one raised in the
 * group of a contact request is shown once the channel holds that group.
 *
 * The same goes for a contact whose key changed outside any channel this device holds with them,
 * see [ContactKeyChangeEntity]: their invitation to a new channel refused, or a key package of theirs
 * as the user added them to a group. Their key is read from a key package of theirs, the one refused
 * or, for an invitation, the next the server hands out, see [contactKeyOf]. Found theirs, it is
 * pinned anew as above, and the direct-message sync reads what they sent, joining the channel their
 * invitation was for, under the new pin; found not, they are blocked as above.
 *
 * [alert], [alertAsFlow] and [deleteAlerts] are [KeyAlertDao.getChannelAlert],
 * [KeyAlertDao.getChannelAlertAsFlow] and [KeyAlertDao.deleteAlertsNaming], [displayName] is
 * [UserDao.getDisplayNameAsFlow], [verifiedSafetyNumber] is [ContactDao.get]'s, [client] and [repin]
 * are those of [MlsIdentityRepository], [repinInVault] is [ContactRepository.repin], [forget] is
 * [DirectChannelRepository.forget] and [block] records an [IdentityConflictEntity],
 * [contactKeyChange], [contactKeyChangeAsFlow], [keepContactKey] and [deleteContactKeyChange] are
 * [KeyAlertDao.getContactKeyChange], [KeyAlertDao.getContactKeyChangeAsFlow],
 * [KeyAlertDao.setContactKeyChangeKey] and [KeyAlertDao.deleteContactKeyChange], and
 * [consumeKeyPackage] is [KeyPackageApi.consumeKeyPackage]'s, or what a test stands in for any of them.
 */
class ChannelKeyAlerts internal constructor(
    private val alert: suspend (peerUuid: String) -> ChannelKeyAlertEntity?,
    private val alertAsFlow: (peerUuid: String) -> Flow<ChannelKeyAlertEntity?>,
    private val deleteAlerts: suspend (peerUuid: String) -> Unit,
    private val displayName: (userUuid: String) -> Flow<String?>,
    private val verifiedSafetyNumber: suspend (userUuid: String) -> String?,
    private val client: suspend () -> Result<MlsClient, MlsIdentityError>,
    private val repin: suspend (peerUuid: String, signatureKey: ByteArray) -> Result<ByteArray?, MlsIdentityError>,
    private val repinInVault: suspend (
        userUuid: String,
        cleared: ByteArray,
        pinned: ByteArray,
    ) -> EmptyResult<ContactSyncError>,
    private val forget: suspend (client: MlsClient, peerUuid: String) -> Unit,
    private val block: suspend (peerUuid: String) -> Unit,
    private val contactKeyChange: suspend (peerUuid: String) -> ContactKeyChangeEntity? = { null },
    private val contactKeyChangeAsFlow: (peerUuid: String) -> Flow<ContactKeyChangeEntity?> = { flowOf(null) },
    private val keepContactKey: suspend (peerUuid: String, signatureKey: ByteArray) -> Unit = { _, _ -> },
    private val deleteContactKeyChange: suspend (peerUuid: String) -> Unit = {},
    private val consumeKeyPackage: suspend (peerUuid: String) -> Result<String, NetworkError> = {
        Result.Error(NetworkError.NOT_FOUND)
    },
) {
    constructor(
        keyAlertDao: KeyAlertDao,
        userDao: UserDao,
        contactDao: ContactDao,
        identityConflictDao: IdentityConflictDao,
        mlsIdentityRepository: MlsIdentityRepository,
        contactRepository: ContactRepository,
        directChannelRepository: DirectChannelRepository,
        wakeList: WakeList,
        keyPackageApi: KeyPackageApi,
    ) : this(
        alert = keyAlertDao::getChannelAlert,
        alertAsFlow = keyAlertDao::getChannelAlertAsFlow,
        deleteAlerts = keyAlertDao::deleteAlertsNaming,
        displayName = userDao::getDisplayNameAsFlow,
        verifiedSafetyNumber = { userUuid -> contactDao.get(userUuid = userUuid)?.verifiedSafetyNumber },
        client = mlsIdentityRepository::client,
        repin = mlsIdentityRepository::repin,
        repinInVault = contactRepository::repin,
        forget = directChannelRepository::forget,
        block = { peerUuid ->
            identityConflictDao.insert(IdentityConflictEntity(peerUuid = peerUuid))
            wakeList.rebuild()
        },
        contactKeyChange = keyAlertDao::getContactKeyChange,
        contactKeyChangeAsFlow = keyAlertDao::getContactKeyChangeAsFlow,
        keepContactKey = keyAlertDao::setContactKeyChangeKey,
        deleteContactKeyChange = keyAlertDao::deleteContactKeyChange,
        consumeKeyPackage = { peerUuid ->
            when (val consumed = keyPackageApi.consumeKeyPackage(userUuid = peerUuid)) {
                is Result.Success -> Result.Success(consumed.data.keyPackage)
                is Result.Error -> consumed
            }
        },
    )

    /**
     * The key-change alert of the channel to [peerUuid], or of their key outside any channel, see
     * [ContactKeyChangeEntity], or null while there is neither, again whenever that changes.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(peerUuid: String): Flow<ChannelKeyAlert?> =
        combine(alertAsFlow(peerUuid), contactKeyChangeAsFlow(peerUuid)) { alert, change -> alert != null || change != null }
            .distinctUntilChanged()
            .flatMapLatest { hasAlert ->
                if (!hasAlert) return@flatMapLatest flowOf(null)

                displayName(peerUuid).map { ChannelKeyAlert(peerUuid = peerUuid, peerName = it) }
            }

    /** What there is to verify of the key the alert of the channel to [peerUuid] is about, see [KeyToVerify]. */
    suspend fun keyToVerify(peerUuid: String): Result<KeyToVerify, KeyAlertError> = unlessLocked {
        contactChangeOf(peerUuid)?.let { return@unlessLocked contactKeyToVerify(change = it) }

        val held = when (val reading = held(peerUuid = peerUuid)) {
            is Result.Success -> reading.data
            is Result.Error -> return@unlessLocked reading
        }

        val read = when (val reading = keyOf(held = held, peerUuid = peerUuid)) {
            is Result.Success -> reading.data?.takeUnless { it.wasPinnedAtAlert(held.alert) }
                ?: return@unlessLocked Result.Success(KeyToVerify.NothingToVerify)

            is Result.Error -> return@unlessLocked reading
        }

        if (read.isPinned) return@unlessLocked Result.Success(KeyToVerify.Trusted(memberUuid = peerUuid))

        val key = read.key

        try {
            val pinnedNumber = held.client.safetyNumberWith(peerUuid = peerUuid)

            Result.Success(
                KeyToVerify.Found(
                    memberUuid = peerUuid,
                    safetyNumber = held.client.safetyNumberForKeyOf(peerUuid = peerUuid, signatureKey = key),
                    wasVerified = pinnedNumber != null && pinnedNumber == verifiedSafetyNumber(peerUuid),
                ),
            )
        } catch (_: MlsException) {
            Result.Error(KeyAlertError.Storage)
        }
    }

    /**
     * Settles the alert of the channel to [peerUuid] as the user found the key genuine, comparing
     * [safetyNumber] with them: the key is pinned anew everywhere, then the alert goes, with every
     * group alert naming them, the channel kept, for the direct-message sync to read the update it
     * held and everything after it, see [ChannelKeyAlerts]. Refused when the key the channel holds is
     * not the one [safetyNumber] is made of, or is the one pinned as the update was refused. The
     * vault's pin is replaced first: refused, nothing is changed, and anything failing after it
     * leaves the alert, for the user to confirm again, or to finish, see [KeyToVerify.Trusted].
     */
    suspend fun confirm(peerUuid: String, safetyNumber: String): EmptyResult<KeyAlertError> = unlessLocked {
        contactChangeOf(peerUuid)?.let { return@unlessLocked confirmContactKey(change = it, safetyNumber = safetyNumber) }

        val held = when (val reading = held(peerUuid = peerUuid)) {
            is Result.Success -> reading.data
            is Result.Error -> return@unlessLocked reading
        }

        val read = when (val reading = keyOf(held = held, peerUuid = peerUuid)) {
            is Result.Success -> reading.data?.takeUnless { it.wasPinnedAtAlert(held.alert) }
                ?: return@unlessLocked Result.Error(KeyAlertError.NothingToVerify)

            is Result.Error -> return@unlessLocked reading
        }

        val shown = try {
            held.client.safetyNumberForKeyOf(peerUuid = peerUuid, signatureKey = read.key)
        } catch (_: MlsException) {
            return@unlessLocked Result.Error(KeyAlertError.Storage)
        }

        if (shown != safetyNumber) return@unlessLocked Result.Error(KeyAlertError.KeyChanged)

        if (!read.isPinned) {
            read.pinned?.let { cleared ->
                repinInVault(peerUuid, cleared, read.key).let {
                    if (it is Result.Error) return@unlessLocked Result.Error(KeyAlertError.Contacts(it.error))
                }
            }

            repin(peerUuid, read.key).let {
                if (it is Result.Error) return@unlessLocked Result.Error(KeyAlertError.Identity(it.error))
            }
        }

        deleteAlerts(peerUuid)

        Result.Success(Unit)
    }

    /**
     * Settles the alert of the channel to [peerUuid] whose key this device pins already, though it
     * did not as the update was refused, see [KeyToVerify.Trusted], as [confirm] does once the key is
     * pinned, without digits. Refused when the key the channel holds is not pinned, see
     * [KeyAlertError.KeyChanged], or was pinned as the update was refused.
     */
    suspend fun finish(peerUuid: String): EmptyResult<KeyAlertError> = unlessLocked {
        contactChangeOf(peerUuid)?.let { return@unlessLocked finishContactKey(change = it) }

        val held = when (val reading = held(peerUuid = peerUuid)) {
            is Result.Success -> reading.data
            is Result.Error -> return@unlessLocked reading
        }

        val read = when (val reading = keyOf(held = held, peerUuid = peerUuid)) {
            is Result.Success -> reading.data?.takeUnless { it.wasPinnedAtAlert(held.alert) }
                ?: return@unlessLocked Result.Error(KeyAlertError.NothingToVerify)

            is Result.Error -> return@unlessLocked reading
        }

        if (!read.isPinned) return@unlessLocked Result.Error(KeyAlertError.KeyChanged)

        deleteAlerts(peerUuid)

        Result.Success(Unit)
    }

    /**
     * Settles the alert of the channel to [peerUuid] as the user found the key not genuine, or had
     * none to verify: the pin stays, the channel is deleted, and the peer blocked, see
     * [ChannelKeyAlerts].
     */
    suspend fun reject(peerUuid: String): EmptyResult<KeyAlertError> = unlessLocked {
        val client = if (contactChangeOf(peerUuid) != null) {
            when (val opened = client()) {
                is Result.Success -> opened.data
                is Result.Error -> return@unlessLocked Result.Error(KeyAlertError.Identity(opened.error))
            }
        } else {
            when (val reading = held(peerUuid = peerUuid)) {
                is Result.Success -> reading.data.client
                is Result.Error -> return@unlessLocked reading
            }
        }

        block(peerUuid)

        forget(client, peerUuid)

        deleteContactKeyChange(peerUuid)

        Result.Success(Unit)
    }

    /**
     * The change of [peerUuid]'s key recorded outside any channel, see [ContactKeyChangeEntity],
     * when their channel waits on no alert of its own, which is settled first.
     */
    private suspend fun contactChangeOf(peerUuid: String): ContactKeyChangeEntity? =
        if (alert(peerUuid) == null) contactKeyChange(peerUuid) else null

    /** What there is to verify of the key [change] is about, see [keyToVerify]. */
    private suspend fun contactKeyToVerify(change: ContactKeyChangeEntity): Result<KeyToVerify, KeyAlertError> {
        val client = when (val opened = client()) {
            is Result.Success -> opened.data
            is Result.Error -> return Result.Error(KeyAlertError.Identity(opened.error))
        }

        val read = when (val reading = contactKeyOf(change = change, client = client)) {
            is Result.Success -> reading.data
            is Result.Error -> return reading
        }

        if (read.isPinned) return Result.Success(KeyToVerify.Trusted(memberUuid = change.peerUuid))

        return try {
            val pinnedNumber = client.safetyNumberWith(peerUuid = change.peerUuid)

            Result.Success(
                KeyToVerify.Found(
                    memberUuid = change.peerUuid,
                    safetyNumber = client.safetyNumberForKeyOf(peerUuid = change.peerUuid, signatureKey = read.key),
                    wasVerified = pinnedNumber != null && pinnedNumber == verifiedSafetyNumber(change.peerUuid),
                ),
            )
        } catch (_: MlsException) {
            Result.Error(KeyAlertError.Storage)
        }
    }

    /**
     * Settles [change] as the user found the key genuine, comparing [safetyNumber] with the contact,
     * as [confirm] settles a channel's alert: the vault's pin replaced first, then this device's,
     * then every alert naming them goes, what they sent read again.
     */
    private suspend fun confirmContactKey(change: ContactKeyChangeEntity, safetyNumber: String): EmptyResult<KeyAlertError> {
        val client = when (val opened = client()) {
            is Result.Success -> opened.data
            is Result.Error -> return Result.Error(KeyAlertError.Identity(opened.error))
        }

        val read = when (val reading = contactKeyOf(change = change, client = client)) {
            is Result.Success -> reading.data
            is Result.Error -> return reading
        }

        val shown = try {
            client.safetyNumberForKeyOf(peerUuid = change.peerUuid, signatureKey = read.key)
        } catch (_: MlsException) {
            return Result.Error(KeyAlertError.Storage)
        }

        if (shown != safetyNumber) return Result.Error(KeyAlertError.KeyChanged)

        if (!read.isPinned) {
            read.pinned?.let { cleared ->
                repinInVault(change.peerUuid, cleared, read.key).let {
                    if (it is Result.Error) return Result.Error(KeyAlertError.Contacts(it.error))
                }
            }

            repin(change.peerUuid, read.key).let {
                if (it is Result.Error) return Result.Error(KeyAlertError.Identity(it.error))
            }
        }

        deleteAlerts(change.peerUuid)

        return Result.Success(Unit)
    }

    /** Settles [change], whose key this device pins already, see [KeyToVerify.Trusted], as [finish] does. */
    private suspend fun finishContactKey(change: ContactKeyChangeEntity): EmptyResult<KeyAlertError> {
        val client = when (val opened = client()) {
            is Result.Success -> opened.data
            is Result.Error -> return Result.Error(KeyAlertError.Identity(opened.error))
        }

        val read = when (val reading = contactKeyOf(change = change, client = client)) {
            is Result.Success -> reading.data
            is Result.Error -> return reading
        }

        if (!read.isPinned) return Result.Error(KeyAlertError.KeyChanged)

        deleteAlerts(change.peerUuid)

        return Result.Success(Unit)
    }

    /**
     * The key [change] is about, with the one this device pins for its contact: the one a key package
     * of theirs held as it was recorded, or else the next one the server hands out, kept for the
     * settling to pin the very key the user compared. One not for them, or not a key package, is the
     * server's doing.
     */
    private suspend fun contactKeyOf(change: ContactKeyChangeEntity, client: MlsClient): Result<ChannelKey, KeyAlertError> {
        val key = change.signatureKey ?: when (val consumed = consumeKeyPackage(change.peerUuid)) {
            is Result.Success -> {
                val read = runCatching { Base64.Default.decode(consumed.data) }.getOrNull()
                    ?.let(::keyPackageKeyOf)
                    ?.takeIf { it.userUuid == change.peerUuid }
                    ?: return Result.Error(KeyAlertError.Network(NetworkError.UNPROCESSABLE_ENTITY))

                keepContactKey(change.peerUuid, read.signatureKey)

                read.signatureKey
            }

            is Result.Error -> return Result.Error(KeyAlertError.Network(consumed.error))
        }

        return try {
            Result.Success(ChannelKey(key = key, pinned = client.pinnedSignatureKeyFor(peerUuid = change.peerUuid)))
        } catch (_: MlsException) {
            Result.Error(KeyAlertError.Storage)
        }
    }

    /** The alert of the channel to [peerUuid] with the client holding it, or why there is none. */
    private suspend fun held(peerUuid: String): Result<HeldChannelAlert, KeyAlertError> {
        val alert = alert(peerUuid) ?: return Result.Error(KeyAlertError.NoAlert)

        return when (val opened = client()) {
            is Result.Success -> Result.Success(HeldChannelAlert(alert = alert, client = opened.data))
            is Result.Error -> Result.Error(KeyAlertError.Identity(opened.error))
        }
    }

    /**
     * The key the group of [held] holds for [peerUuid], their update having been held to their leaf,
     * with the one pinned for them, the same once the user pinned it anew, or once their update gave
     * them another key, which the tree does not hold then; or null when it no longer holds them.
     */
    private suspend fun keyOf(held: HeldChannelAlert, peerUuid: String): Result<ChannelKey?, KeyAlertError> =
        try {
            val members = held.client.rosterOf(mlsGroupId = held.alert.mlsGroupId).members
            val pinned = held.client.pinnedSignatureKeyFor(peerUuid = peerUuid)

            Result.Success(
                members.firstOrNull { it.userUuid == peerUuid }?.let { ChannelKey(key = it.signatureKey, pinned = pinned) },
            )
        } catch (_: MlsException.GroupNotFound) {
            Result.Success(null)
        } catch (_: MlsException) {
            Result.Error(KeyAlertError.Storage)
        }
}

/** A channel's key-change alert, [alert], with the client holding its group. */
private class HeldChannelAlert(val alert: ChannelKeyAlertEntity, val client: MlsClient)

/** The [key] a channel holds for its peer, and the one this device pins for them, [pinned]. */
private class ChannelKey(val key: ByteArray, val pinned: ByteArray?) {
    val isPinned: Boolean
        get() = pinned != null && key.contentEquals(pinned)

    /** Whether [key] is the one this device pinned as [alert]'s update was refused, see [ChannelKeyAlertEntity.pinnedAtAlert]. */
    fun wasPinnedAtAlert(alert: ChannelKeyAlertEntity): Boolean = alert.pinnedAtAlert?.contentEquals(key) == true
}
