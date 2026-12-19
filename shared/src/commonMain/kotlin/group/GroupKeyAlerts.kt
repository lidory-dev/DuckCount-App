package group

import authenticationUtils.getAuthenticatedUserUuid
import contact.ContactSyncError
import database.data.local.dao.ContactDao
import database.data.local.dao.GroupDao
import database.data.local.dao.KeyAlertDao
import database.data.local.dao.UserDao
import database.data.local.entity.GroupEntity
import database.data.local.entity.GroupKeyAlertEntity
import database.data.repository.ContactRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import message.ResendScheduler
import mls.MlsIdentityError
import mls.MlsIdentityRepository
import mls.deleteGroupOf
import mls.holdsGroup
import mls.inspectGroupInfoOf
import mls.isRetryable
import mls.pinnedSignatureKeyFor
import mls.rosterOf
import mls.safetyNumberForKeyOf
import mls.safetyNumberWith
import uniffi.lib_duckcount.MlsClient
import uniffi.lidory_crypto_core.MlsException
import util.EmptyResult
import util.Error
import util.NetworkError
import util.Result
import vault.VaultError
import kotlin.io.encoding.Base64

/** A key-change alert in a group, as the user is shown it, see [GroupKeyAlerts]. */
data class GroupKeyAlert(
    val groupUuid: String,

    /** Whom the key is for, see [GroupKeyAlertEntity.memberUuid]. */
    val memberUuid: String,

    /** Their name, or null while this device has yet to read it. */
    val memberName: String?,

    /** Whether the user created the group, who removes the member rather than leave it, see [GroupKeyAlerts.reject]. */
    val isCreator: Boolean,
)

/**
 * A group the user is locked out of, their key having changed since a device of theirs was last in
 * it, see [database.data.local.entity.LockedOutGroupEntity], as they are shown it: its creator, by
 * name, or null while this device has yet to read it, lets them in again, unless the user is its
 * creator, [isCreator], whom nobody can.
 */
data class GroupLockOut(val groupUuid: String, val creatorName: String?, val isCreator: Boolean)

/** What there is to verify of the key a key-change alert is about, see [GroupKeyAlerts.keyToVerify]. */
sealed interface KeyToVerify {

    /**
     * The safety number of the user and [memberUuid] under the key the group, or the channel, holds
     * for them, twelve groups of five digits, for the user to compare with the one their device
     * shows for the user, see [uniffi.lib_duckcount.MlsClient.safetyNumber]: the two match only
     * when that key is theirs. [wasVerified] when the user had marked the number under the key
     * pinned for them verified, compared with them already, see [contact.SafetyNumbers]: a key that
     * changed since says that somebody stands between them, unless they lost their phone.
     */
    data class Found(val memberUuid: String, val safetyNumber: String, val wasVerified: Boolean) : KeyToVerify

    /**
     * The key the group, or the channel, holds for [memberUuid] is the one this device pins for them
     * now, though not the one it pinned when the alert was raised: the user verified it since,
     * settling this alert, which something kept from finishing, or another one naming them. So is a
     * group whose key can no longer be read, see [NothingToVerify], once this device pins another
     * key for them than it did then, see [GroupKeyAlertEntity.pinnedAtAlert]: a key the user verified
     * since. There are no new digits to compare, and the user settles the alert, see
     * [GroupKeyAlerts.finish]: where its MLS state is gone, deleted by a settling of this alert cut
     * short, say, the group is rejoined, the member's leaf held to that key; held still, it reads the
     * refused Commit again, taken under that key or raising a fresh alert.
     */
    data class Trusted(val memberUuid: String) : KeyToVerify

    /**
     * Nothing yet: the key is read from a GroupInfo another member's device publishes once asked,
     * which it has yet to, see [GroupApi.requestRejoin]. The user asks again later. None comes for a
     * Commit nobody took, one giving its committer another key: there is nothing to verify once the
     * group moved past its epoch, see [NothingToVerify].
     */
    data object Waiting : KeyToVerify

    /**
     * There is no key to verify: the key a GroupInfo of the epoch the refused Commit makes holds is
     * the one this device pinned when the Commit was refused, see [GroupKeyAlertEntity.pinnedAtAlert];
     * or none can be read, no GroupInfo of that epoch being had any more, the group having moved past
     * it, or the group's MLS state being gone, while this device pins for the member the key it
     * pinned then, or none, see [Trusted]. The pin stays: the user leaves the group, or its creator
     * removes the member, see [GroupKeyAlerts.reject], which a creator whose device lost the group's
     * MLS state cannot.
     */
    data object NothingToVerify : KeyToVerify
}

/** What kept a key-change alert from being read or settled, see [GroupKeyAlerts] and `channel.ChannelKeyAlerts`. */
sealed interface KeyAlertError : Error {

    /** There is no such alert, settled already. */
    data object NoAlert : KeyAlertError

    /** Nobody is signed in. */
    data object NoSession : KeyAlertError

    /** The user's MLS client could not be opened. */
    data class Identity(val error: MlsIdentityError) : KeyAlertError

    /** The user's own storage failed. Nothing was settled. */
    data object Storage : KeyAlertError

    /** The server could not be reached, or refused the call. */
    data class Network(val error: NetworkError) : KeyAlertError

    /**
     * The vault's copy of the pin could not be replaced, which is written first: nothing changed,
     * the device pinning the key it did, and the alert stays, for the user to confirm again.
     */
    data class Contacts(val error: ContactSyncError) : KeyAlertError

    /**
     * The key to verify is no longer the one whose safety number the user compared, or, to finish
     * without digits, no longer one this device pins: the group's changed since. Nothing was
     * settled; the user compares the new number.
     */
    data object KeyChanged : KeyAlertError

    /** There is no key to pin, see [KeyToVerify.NothingToVerify]. Nothing was settled. */
    data object NothingToVerify : KeyAlertError

    /**
     * The vault's rejoin record of the group could not be updated, see
     * [MemberProfileRepository.readmit]: the key is pinned, and the group not deleted yet, for the
     * user to finish, see [KeyToVerify.Trusted], which tries again.
     */
    data class Vault(val error: VaultError) : KeyAlertError

    /** Leaving the group failed, see [GroupLeaver]. */
    data class Leave(val error: GroupLeaveError) : KeyAlertError

    /** The creator's removal of the member could not be made, see [GroupMembershipChanger.replaceUnderGroupsLock]. */
    data class Membership(val error: GroupMembershipError) : KeyAlertError

    /** The device locked, and nothing this device stores could be read. Nothing was settled. */
    data object DeviceLocked : KeyAlertError
}

/**
 * Settles the key-change alerts of the user's groups, see [GroupKeyAlertEntity]: a Commit holding
 * a member under another key than the one this device pinned for them, which [GroupSync] read no
 * further, refusing it, see the `# Key-change alerts` documentation of
 * [MlsClient.clearIdentityPin].
 *
 * 1. The key the group holds for them is read, see [keyToVerify]. A member a Commit held to their
 *    leaf, their update or their removal of somebody departed, is in this device's tree under it.
 *    One the creator's Commit seats is not, nor one it removes and seats again under another key,
 *    whom the tree holds under the key pinned as it was refused, see
 *    [GroupKeyAlertEntity.pinnedAtAlert]. Their key is read from a GroupInfo of the epoch the
 *    Commit makes that another member signed, which the members' devices publish once asked, see
 *    [GroupApi.requestRejoin]: of that epoch, and signed by a member this device's tree holds other
 *    than them, which ties the key to the Commit, the server serving only GroupInfos members signed.
 * 2. The user compares the safety number of that key with the one the member's device shows, in
 *    person or on a call they trust.
 * 3. The digits match, the key is theirs, see [confirm]: it is pinned anew everywhere a pin lives,
 *    the vault first, then the copy this device keeps with the key cleared kept aside, and the
 *    library, and the block a conflict over them put up lifted, see [ContactRepository.repin] and
 *    [MlsIdentityRepository.repin], before the group's MLS state is deleted for the group sync to rejoin
 *    it from a GroupInfo of the epoch the server is at, no earlier than the one the Commit makes,
 *    see [GroupRejoiner]: the rejoin holds every leaf to the pins. The member is held against it
 *    no more, in the floor this device keeps and in the vault's record, see [RejoinFloors.keepFor]
 *    and [MemberProfileRepository.readmit]: the Commit may be the creator's adding them back, which
 *    this device refused and so never took, its tree holding them as removed. A pin holds across
 *    every group, so every other alert naming the member goes, see
 *    [KeyAlertDao.deleteOtherAlertsNaming], for the Commit each held to be read again under the new
 *    pin; and any other group whose tree still holds the key cleared raises the same alert at that
 *    member's next Commit there. A key the device pins already, though it did not as the Commit was
 *    refused, is settled the same way, without digits, see [finish], and so is a group whose key can
 *    no longer be read once the device pins another key for the member than it did then, where its
 *    MLS state is gone. One still held reads the refused Commit again instead, taken under that key
 *    or raising a fresh alert.
 * 4. They do not, see [reject]: somebody stands between the two users, and the pin stays. The user
 *    leaves the group, see [GroupLeaver]. Its creator, who cannot leave it, removes the member
 *    instead, with a Commit for the epoch their device stayed in, which the server stores in place of
 *    the one refused, see [GroupMembershipChanger.replaceUnderGroupsLock]: every other member's
 *    device, which took the one replaced, rejoins the group then, see [GroupSync], what its user
 *    wrote since that Commit lost to everybody, sealed under keys of the epochs reverted, which
 *    nobody holds any more, and which the creator is told before they remove the member; one that
 *    refused it too reads the replacement, its alert dropped once the server no longer lists the
 *    Commit it was raised for.
 *
 * Under [withGroupsLock], as the group sync is, which reads and writes the same, but for leaving,
 * which takes it itself.
 *
 * [userUuid] is [getAuthenticatedUserUuid], [alert], [alertAsFlow], [deleteAlert] and
 * [deleteOtherAlerts] are those of [KeyAlertDao], [group] is [GroupDao.get], [displayName] is [UserDao.getDisplayNameAsFlow],
 * [verifiedSafetyNumber] is [ContactDao.get]'s, [client] and [repin] are those of
 * [MlsIdentityRepository], [repinInVault] is [ContactRepository.repin], [listGroups],
 * [listGroupInfos], [groupInfoOf] and [requestRejoin] are those of [GroupApi], [keepRejoinFloor] is
 * [RejoinFloors.keepFor], [readmitInVault] is [MemberProfileRepository.readmit], [forgetForRejoin]
 * is [GroupDao.forgetForRejoin], [leave] is
 * [GroupLeaver.leave] and [removeMember] is [GroupMembershipChanger.replaceUnderGroupsLock], or what
 * a test stands in for any of them. [resendScheduler] books the sync that reads a group again, see
 * [confirm] and [finish].
 */
class GroupKeyAlerts internal constructor(
    private val userUuid: () -> String?,
    private val alert: suspend (groupUuid: String) -> GroupKeyAlertEntity?,
    private val alertAsFlow: (groupUuid: String) -> Flow<GroupKeyAlertEntity?>,
    private val deleteAlert: suspend (groupUuid: String) -> Unit,
    private val deleteOtherAlerts: suspend (memberUuid: String, groupUuid: String) -> Unit,
    private val group: suspend (groupUuid: String) -> GroupEntity?,
    private val displayName: (userUuid: String) -> Flow<String?>,
    private val verifiedSafetyNumber: suspend (userUuid: String) -> String?,
    private val client: suspend () -> Result<MlsClient, MlsIdentityError>,
    private val repin: suspend (peerUuid: String, signatureKey: ByteArray) -> Result<ByteArray?, MlsIdentityError>,
    private val repinInVault: suspend (
        userUuid: String,
        cleared: ByteArray,
        pinned: ByteArray,
    ) -> EmptyResult<ContactSyncError>,
    private val listGroups: suspend () -> Result<List<GroupDto>, NetworkError>,
    private val listGroupInfos: suspend (groupUuid: String) -> Result<List<GroupInfoPublisherDto>, NetworkError>,
    private val groupInfoOf: suspend (groupUuid: String, publisherUuid: String) -> Result<GroupInfoDto, NetworkError>,
    private val requestRejoin: suspend (groupUuid: String) -> EmptyResult<NetworkError>,
    private val keepRejoinFloor: suspend (groupUuid: String, minEpoch: Long, readmitted: String) -> Unit,
    private val readmitInVault: suspend (groupUuid: String, ownerUuid: String, memberUuid: String) -> EmptyResult<VaultError>,
    private val forgetForRejoin: suspend (groupUuid: String) -> Unit,
    private val leave: suspend (groupUuid: String) -> Result<Unit, GroupLeaveError>,
    private val removeMember: suspend (
        groupUuid: String,
        userUuids: Set<String>,
    ) -> Result<MembershipChangeOutcome, GroupMembershipError>,
    private val resendScheduler: ResendScheduler,
    private val isLockedOutAsFlow: (groupUuid: String) -> Flow<Boolean> = { flowOf(false) },
) {
    constructor(
        keyAlertDao: KeyAlertDao,
        groupDao: GroupDao,
        userDao: UserDao,
        contactDao: ContactDao,
        mlsIdentityRepository: MlsIdentityRepository,
        contactRepository: ContactRepository,
        groupApi: GroupApi,
        rejoinFloors: RejoinFloors,
        memberProfileRepository: MemberProfileRepository,
        groupLeaver: GroupLeaver,
        groupMembershipChanger: GroupMembershipChanger,
        resendScheduler: ResendScheduler,
    ) : this(
        userUuid = ::getAuthenticatedUserUuid,
        alert = keyAlertDao::getGroupAlert,
        alertAsFlow = keyAlertDao::getGroupAlertAsFlow,
        deleteAlert = keyAlertDao::deleteGroupAlert,
        deleteOtherAlerts = keyAlertDao::deleteOtherAlertsNaming,
        group = groupDao::get,
        displayName = userDao::getDisplayNameAsFlow,
        verifiedSafetyNumber = { userUuid -> contactDao.get(userUuid = userUuid)?.verifiedSafetyNumber },
        client = mlsIdentityRepository::client,
        repin = mlsIdentityRepository::repin,
        repinInVault = contactRepository::repin,
        listGroups = groupApi::getGroups,
        listGroupInfos = groupApi::listGroupInfos,
        groupInfoOf = groupApi::groupInfoOf,
        requestRejoin = groupApi::requestRejoin,
        keepRejoinFloor = { groupUuid, minEpoch, readmitted ->
            rejoinFloors.keepFor(groupUuid = groupUuid, minEpoch = minEpoch, readmitted = readmitted)
        },
        readmitInVault = memberProfileRepository::readmit,
        forgetForRejoin = groupDao::forgetForRejoin,
        leave = groupLeaver::leave,
        removeMember = groupMembershipChanger::replaceUnderGroupsLock,
        resendScheduler = resendScheduler,
        isLockedOutAsFlow = groupDao::isLockedOutAsFlow,
    )

    /** The key-change alert of the group [groupUuid], or null while it has none, again whenever that changes. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(groupUuid: String): Flow<GroupKeyAlert?> =
        alertAsFlow(groupUuid).flatMapLatest { alert ->
            alert ?: return@flatMapLatest flowOf(null)

            val selfUuid = userUuid()
            val isCreator = group(groupUuid)?.ownerUuid?.let { it == selfUuid } == true

            displayName(alert.memberUuid).map { memberName ->
                GroupKeyAlert(
                    groupUuid = groupUuid,
                    memberUuid = alert.memberUuid,
                    memberName = memberName,
                    isCreator = isCreator,
                )
            }
        }

    /** The lock-out of the user from the group [groupUuid], or null while there is none, again whenever that changes. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeLockOut(groupUuid: String): Flow<GroupLockOut?> =
        isLockedOutAsFlow(groupUuid).flatMapLatest { isLockedOut ->
            if (!isLockedOut) return@flatMapLatest flowOf(null)

            val creatorUuid = group(groupUuid)?.ownerUuid ?: return@flatMapLatest flowOf(null)
            val isCreator = creatorUuid == userUuid()

            displayName(creatorUuid).map { creatorName ->
                GroupLockOut(groupUuid = groupUuid, creatorName = creatorName, isCreator = isCreator)
            }
        }

    /**
     * What there is to verify of the key the alert of the group [groupUuid] is about, see
     * [KeyToVerify] and [GroupKeyAlerts]: asking the members' devices for a GroupInfo when the key is
     * to be read from one none published yet.
     */
    suspend fun keyToVerify(groupUuid: String): Result<KeyToVerify, KeyAlertError> = unlessLocked {
        withGroupsLock {
            val held = when (val reading = held(groupUuid = groupUuid)) {
                is Result.Success -> reading.data
                is Result.Error -> return@withGroupsLock reading
            }

            val read = when (val reading = keyOf(held = held, asks = true)) {
                is Result.Success -> reading.data
                is Result.Error -> return@withGroupsLock reading
            }

            when (read) {
                KeyRead.Waiting -> Result.Success(KeyToVerify.Waiting)

                is KeyRead.Unread -> if (read.isRepinnedSince(held.alert)) {
                    Result.Success(KeyToVerify.Trusted(memberUuid = held.alert.memberUuid))
                } else {
                    Result.Success(KeyToVerify.NothingToVerify)
                }

                is KeyRead.Found -> if (read.wasPinnedAtAlert(held.alert)) {
                    Result.Success(KeyToVerify.NothingToVerify)
                } else if (read.isPinned) {
                    Result.Success(KeyToVerify.Trusted(memberUuid = held.alert.memberUuid))
                } else try {
                    val memberUuid = held.alert.memberUuid
                    val pinnedNumber = held.client.safetyNumberWith(peerUuid = memberUuid)

                    Result.Success(
                        KeyToVerify.Found(
                            memberUuid = memberUuid,
                            safetyNumber = held.client.safetyNumberForKeyOf(peerUuid = memberUuid, signatureKey = read.key),
                            wasVerified = pinnedNumber != null && pinnedNumber == verifiedSafetyNumber(memberUuid),
                        ),
                    )
                } catch (_: MlsException) {
                    Result.Error(KeyAlertError.Storage)
                }
            }
        }
    }

    /**
     * Settles the alert of the group [groupUuid] as the user found the key genuine, comparing
     * [safetyNumber], see [KeyToVerify.Found], with the member: the key is pinned anew everywhere,
     * every other alert naming the member goes, then the group's MLS state is deleted, for the group
     * sync to rejoin it, see [GroupKeyAlerts]. Refused when the key the group holds now is not the one
     * [safetyNumber] is made of, see [KeyAlertError.KeyChanged], or is the one pinned as the Commit
     * was refused, see [KeyToVerify.NothingToVerify].
     *
     * The vault's pin is replaced first, the one write that needs the server: refused, nothing is
     * changed, see [KeyAlertError.Contacts]. Whatever fails after it leaves the alert where it is,
     * for the user to confirm again, which finishes it, or to finish, see [KeyToVerify.Trusted]: the
     * key the group holds being pinned by then, its safety number is the one the user compared. The
     * next sync rejoins the group, which the caller runs, and so does a request for a GroupInfo that
     * failed. A group whose key can no longer be read is settled as [finish] settles it: once the pin
     * is no longer the one of the alert, see [KeyToVerify.Trusted], rejoined with no digits to compare
     * where its MLS state is gone, deleted by such a confirmation already, say, and read again from
     * the refused Commit where it is still held; refused otherwise.
     */
    suspend fun confirm(groupUuid: String, safetyNumber: String): EmptyResult<KeyAlertError> = unlessLocked {
        withGroupsLock {
            val held = when (val reading = held(groupUuid = groupUuid)) {
                is Result.Success -> reading.data
                is Result.Error -> return@withGroupsLock reading
            }

            val memberUuid = held.alert.memberUuid

            val read = when (val reading = keyOf(held = held, asks = false)) {
                is Result.Success -> when (val data = reading.data) {
                    is KeyRead.Unread -> return@withGroupsLock settleUnread(held = held, read = data)

                    else -> (data as? KeyRead.Found)?.takeUnless { it.wasPinnedAtAlert(held.alert) }
                        ?: return@withGroupsLock Result.Error(KeyAlertError.NothingToVerify)
                }

                is Result.Error -> return@withGroupsLock reading
            }

            val shown = try {
                held.client.safetyNumberForKeyOf(peerUuid = memberUuid, signatureKey = read.key)
            } catch (_: MlsException) {
                return@withGroupsLock Result.Error(KeyAlertError.Storage)
            }

            if (shown != safetyNumber) return@withGroupsLock Result.Error(KeyAlertError.KeyChanged)

            if (!read.isPinned) {
                read.pinned?.let { cleared ->
                    repinInVault(memberUuid, cleared, read.key).let {
                        if (it is Result.Error) return@withGroupsLock Result.Error(KeyAlertError.Contacts(it.error))
                    }
                }

                repin(memberUuid, read.key).let {
                    if (it is Result.Error) return@withGroupsLock Result.Error(KeyAlertError.Identity(it.error))
                }
            }

            rejoin(held = held)
        }
    }

    /**
     * Settles the alert of the group [groupUuid] whose key this device pins already, though it did
     * not as the Commit was refused, see [KeyToVerify.Trusted], as [confirm] does once the key is
     * pinned, without digits. One whose key can no longer be read, once this device pins another key
     * for the member than it did then, is rejoined where its MLS state is gone; still held, its alert
     * goes and a sync is booked at once, which reads the refused Commit again, taken under the key
     * pinned now or raising a fresh alert. Refused when the key the group holds is not pinned,
     * see [KeyAlertError.KeyChanged], or was pinned as the Commit was refused, or none can be read
     * and the pin is the one of then, see [KeyToVerify.NothingToVerify].
     */
    suspend fun finish(groupUuid: String): EmptyResult<KeyAlertError> = unlessLocked {
        withGroupsLock {
            val held = when (val reading = held(groupUuid = groupUuid)) {
                is Result.Success -> reading.data
                is Result.Error -> return@withGroupsLock reading
            }

            val read = when (val reading = keyOf(held = held, asks = false)) {
                is Result.Success -> when (val data = reading.data) {
                    is KeyRead.Unread -> return@withGroupsLock settleUnread(held = held, read = data)

                    else -> (data as? KeyRead.Found)?.takeUnless { it.wasPinnedAtAlert(held.alert) }
                        ?: return@withGroupsLock Result.Error(KeyAlertError.NothingToVerify)
                }

                is Result.Error -> return@withGroupsLock reading
            }

            if (!read.isPinned) return@withGroupsLock Result.Error(KeyAlertError.KeyChanged)

            rejoin(held = held)
        }
    }

    /**
     * Settles the alert of the group [groupUuid] as the user found the key not genuine, or had none
     * to verify, see [KeyToVerify.NothingToVerify]: the pin stays, and the user leaves the group, or,
     * its creator, removes the member, see [GroupKeyAlerts], which reverts the refused Commit and
     * every one after it, and loses what the other members wrote since. The alert goes once that is
     * done. The removal is built in the group's MLS state: a creator whose device lost it, though the
     * database still names it, is answered [KeyAlertError.Storage], and the alert stays.
     */
    suspend fun reject(groupUuid: String): EmptyResult<KeyAlertError> = unlessLocked {
        val selfUuid = userUuid() ?: return@unlessLocked Result.Error(KeyAlertError.NoSession)
        val alert = alert(groupUuid) ?: return@unlessLocked Result.Error(KeyAlertError.NoAlert)
        val held = group(groupUuid) ?: return@unlessLocked Result.Error(KeyAlertError.NoAlert)

        if (held.ownerUuid != selfUuid) {
            return@unlessLocked when (val left = leave(groupUuid)) {
                is Result.Success -> Result.Success(deleteAlert(groupUuid))
                is Result.Error -> Result.Error(KeyAlertError.Leave(left.error))
            }
        }

        withGroupsLock {
            when (val lost = isStateLost(group = held)) {
                is Result.Success -> if (lost.data) return@withGroupsLock Result.Error(KeyAlertError.Storage)
                is Result.Error -> return@withGroupsLock lost
            }

            when (val removal = removeMember(groupUuid, setOf(alert.memberUuid))) {
                is Result.Success -> Result.Success(deleteAlert(groupUuid))
                is Result.Error -> Result.Error(KeyAlertError.Membership(removal.error))
            }
        }
    }

    /**
     * Settles the alert of [held], whose key [read] could not read, once this device pins another key
     * for the member than it did as the Commit was refused, see [KeyToVerify.Trusted]: a group whose
     * MLS state is gone is rejoined, see [rejoin]. One still held has the alert go, and a sync booked
     * at once, which reads the refused Commit again: taken where it holds the member under the key
     * pinned now, a fresh alert recording that key otherwise. Refused while the pin is the one of
     * then, see [KeyToVerify.NothingToVerify]. Under [withGroupsLock].
     */
    private suspend fun settleUnread(held: HeldAlert, read: KeyRead.Unread): EmptyResult<KeyAlertError> {
        if (!read.isRepinnedSince(held.alert)) return Result.Error(KeyAlertError.NothingToVerify)

        if (read.isStateGone) return rejoin(held = held)

        deleteAlert(held.group.uuid)

        resendScheduler.resendAfter(seconds = 0)

        return Result.Success(Unit)
    }

    /**
     * Has the group of [held], whose alert's member this device pins the key the group holds for
     * now, or, its MLS state gone, another key than as the Commit was refused, rejoined, see
     * [GroupKeyAlerts]: every other alert naming the member goes, the vault's rejoin record holds the
     * rejoin against them no more, the rejoin floor is kept past the refused Commit's epoch, without
     * them among the members removed, the MLS state deleted and forgotten, the alert with it, and a
     * GroupInfo asked for. Each step is one a settling cut short after it takes again: the floor is
     * only ever raised, and a state deleted already stays so. Under [withGroupsLock].
     */
    private suspend fun rejoin(held: HeldAlert): EmptyResult<KeyAlertError> {
        val groupUuid = held.group.uuid
        val memberUuid = held.alert.memberUuid

        deleteOtherAlerts(memberUuid, groupUuid)

        readmitInVault(groupUuid, held.group.ownerUuid, memberUuid).let {
            if (it is Result.Error) return Result.Error(KeyAlertError.Vault(it.error))
        }

        keepRejoinFloor(groupUuid, held.alert.epoch + 1, memberUuid)

        try {
            held.client.deleteGroupOf(mlsGroupId = held.mlsGroupId)
        } catch (_: MlsException) {
            return Result.Error(KeyAlertError.Storage)
        }

        forgetForRejoin(groupUuid)

        // The sync asks again should this fail, see GroupSync.askAgain.
        requestRejoin(groupUuid)

        return Result.Success(Unit)
    }

    /** Whether the library lost the MLS state of [group], which the database names, or why that could not be told. */
    private suspend fun isStateLost(group: GroupEntity): Result<Boolean, KeyAlertError> {
        val mlsGroupId = group.mlsGroupId ?: return Result.Success(false)

        return when (val opened = client()) {
            is Result.Success -> Result.Success(!opened.data.holdsGroup(mlsGroupId = mlsGroupId))
            is Result.Error -> Result.Error(KeyAlertError.Identity(opened.error))
        }
    }

    /** The alert of the group [groupUuid] with what reading its key takes, or why there is none to read. */
    private suspend fun held(groupUuid: String): Result<HeldAlert, KeyAlertError> {
        val alert = alert(groupUuid) ?: return Result.Error(KeyAlertError.NoAlert)
        val held = group(groupUuid)?.takeIf { !it.isLeft } ?: return Result.Error(KeyAlertError.NoAlert)
        val mlsGroupId = held.mlsGroupId ?: return Result.Error(KeyAlertError.NoAlert)

        val client = when (val opened = client()) {
            is Result.Success -> opened.data
            is Result.Error -> return Result.Error(KeyAlertError.Identity(opened.error))
        }

        return Result.Success(HeldAlert(alert = alert, group = held, mlsGroupId = mlsGroupId, client = client))
    }

    /**
     * The key the group of [held] holds for the member its alert names, see [GroupKeyAlerts]: from
     * this device's tree where it holds them under another key than the one pinned as the Commit was
     * refused, see [GroupKeyAlertEntity.pinnedAtAlert], or else from a GroupInfo of the epoch the
     * refused Commit makes that a member of that tree other than them signed, the members' devices
     * asked for one when [asks] and none was published yet. None when the group's MLS state is gone,
     * or no GroupInfo of that epoch can be had any more, see [KeyRead.Unread].
     */
    private suspend fun keyOf(held: HeldAlert, asks: Boolean): Result<KeyRead, KeyAlertError> {
        val memberUuid = held.alert.memberUuid
        val epoch = held.alert.epoch + 1

        val pinned = try {
            held.client.pinnedSignatureKeyFor(peerUuid = memberUuid)
        } catch (_: MlsException) {
            return Result.Error(KeyAlertError.Storage)
        }

        val members = try {
            held.client.rosterOf(mlsGroupId = held.mlsGroupId).members
        } catch (_: MlsException.GroupNotFound) {
            return Result.Success(KeyRead.Unread(pinned = pinned, isStateGone = true))
        } catch (_: MlsException) {
            return Result.Error(KeyAlertError.Storage)
        }

        fun readOf(key: ByteArray) = KeyRead.Found(key = key, pinned = pinned)

        members.firstOrNull { it.userUuid == memberUuid && !(it.signatureKey contentEquals held.alert.pinnedAtAlert) }
            ?.let { return Result.Success(readOf(it.signatureKey)) }

        val signers = members.associate { it.userUuid to it.signatureKey } - memberUuid

        val publishers = when (val listed = listGroupInfos(held.group.uuid)) {
            is Result.Success -> listed.data
            Result.Error(NetworkError.NOT_FOUND) -> emptyList()
            is Result.Error -> return Result.Error(KeyAlertError.Network(listed.error))
        }

        for (publisher in publishers.filter { it.epoch == epoch && it.publisherUuid in signers }) {
            val published = when (val fetched = groupInfoOf(held.group.uuid, publisher.publisherUuid)) {
                is Result.Success -> fetched.data
                Result.Error(NetworkError.NOT_FOUND) -> continue
                is Result.Error -> return Result.Error(KeyAlertError.Network(fetched.error))
            }

            val groupInfo = runCatching { Base64.Default.decode(published.groupInfo) }.getOrNull() ?: continue

            val contents = try {
                held.client.inspectGroupInfoOf(groupInfo = groupInfo, groupUuid = held.group.uuid, vouchedMembers = signers)
            } catch (exception: MlsException) {
                if (exception.isRetryable()) return Result.Error(KeyAlertError.Storage) else continue
            }

            if (contents.epoch.toLong() != epoch || contents.signerUserUuid !in signers) continue

            val key = contents.members.firstOrNull { it.userUuid == memberUuid }?.signatureKey ?: continue

            return Result.Success(readOf(key))
        }

        val serverEpoch = when (val listed = listGroups()) {
            is Result.Success -> listed.data.firstOrNull { it.uuid == held.group.uuid }?.keyGeneration
            is Result.Error -> return Result.Error(KeyAlertError.Network(listed.error))
        }

        // The server serves GroupInfos of the epoch the group is in alone.
        if (serverEpoch == null || serverEpoch != epoch) {
            return Result.Success(KeyRead.Unread(pinned = pinned, isStateGone = false))
        }

        if (asks) {
            requestRejoin(held.group.uuid).let { if (it is Result.Error) return Result.Error(KeyAlertError.Network(it.error)) }
        }

        return Result.Success(KeyRead.Waiting)
    }
}

/**
 * Runs [block], or answers [KeyAlertError.DeviceLocked] when the device locked: what this device
 * stores is read with keys a locked device cannot use, which throws an [IllegalStateException].
 */
internal suspend fun <T> unlessLocked(block: suspend () -> Result<T, KeyAlertError>): Result<T, KeyAlertError> =
    try {
        block()
    } catch (exception: CancellationException) {
        throw exception
    } catch (_: IllegalStateException) {
        Result.Error(KeyAlertError.DeviceLocked)
    }

/** A group's key-change alert, [alert], with the group, its MLS state [mlsGroupId] and the client holding it. */
private class HeldAlert(
    val alert: GroupKeyAlertEntity,
    val group: GroupEntity,
    val mlsGroupId: ByteArray,
    val client: MlsClient,
)

/** What reading the key a key-change alert is about came to, see [GroupKeyAlerts.keyOf]. */
private sealed interface KeyRead {

    /**
     * The group holds the member under [key], and this device pins [pinned] for them: the same once
     * the user pinned it anew. A GroupInfo may hold the key pinned as the Commit was refused, which
     * [wasPinnedAtAlert] tells apart; the tree's is read only when it is another.
     */
    class Found(val key: ByteArray, val pinned: ByteArray?) : KeyRead {
        val isPinned: Boolean
            get() = pinned != null && key.contentEquals(pinned)

        /** Whether [key] is the one this device pinned as [alert]'s Commit was refused, see [GroupKeyAlertEntity.pinnedAtAlert]. */
        fun wasPinnedAtAlert(alert: GroupKeyAlertEntity): Boolean = alert.pinnedAtAlert?.contentEquals(key) == true
    }

    data object Waiting : KeyRead

    /**
     * No key can be read: no GroupInfo of the epoch the refused Commit makes can be had any more, or
     * the group's MLS state is gone, [isStateGone], though the database names it still, a settling
     * of the alert having deleted it and stopped before it forgot it, see [GroupKeyAlerts.rejoin].
     * This device pins [pinned] for the member.
     */
    class Unread(val pinned: ByteArray?, val isStateGone: Boolean) : KeyRead {

        /**
         * Whether [pinned] is a key, other than the one this device pinned as [alert]'s Commit was
         * refused, see [GroupKeyAlertEntity.pinnedAtAlert]: one the user verified since.
         */
        fun isRepinnedSince(alert: GroupKeyAlertEntity): Boolean =
            pinned != null && alert.pinnedAtAlert?.contentEquals(pinned) != true
    }
}
