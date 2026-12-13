package mls

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.lib_duckcount.CommitPolicy
import uniffi.lib_duckcount.MlsClient
import uniffi.lib_duckcount.MlsGroup
import uniffi.lib_duckcount.WelcomeInspection
import uniffi.lidory_crypto_core.AddMembersOutput
import uniffi.lidory_crypto_core.GroupCreation
import uniffi.lidory_crypto_core.GroupInfoContents
import uniffi.lidory_crypto_core.GroupRejoin
import uniffi.lidory_crypto_core.InviteeKeyPackage
import uniffi.lidory_crypto_core.MemberInfo
import uniffi.lidory_crypto_core.MlsException
import uniffi.lidory_crypto_core.ProcessedMessage
import uniffi.lidory_crypto_core.VouchedMember
import kotlin.io.encoding.Base64

/** What reading a message out of a channel came to, see [readChannelMessage]. */
internal sealed interface ChannelMessageReading {

    /**
     * The plaintext of an application message, from the member MLS authenticated as its sender, and
     * whether they signed it with the key pinned for them, false for anybody this device has not
     * chosen to trust, sent in [epoch] of the group, which they were at then.
     */
    class Read(
        val senderUserUuid: String,
        val payload: ByteArray,
        val isSenderPinned: Boolean,
        val epoch: Long,
    ) : ChannelMessageReading

    /**
     * The peer's update of their own leaf, taken: [committerUserUuid] renewed it, which took the
     * group to [epoch], and takes them there once they apply it, which a lost answer puts off. Whether
     * a key is pinned for them, [isCommitterPinned]: the update is refused when another one is, so a
     * pin is theirs. Nothing else to act on, the channel holding the same two members.
     */
    class Update(
        val committerUserUuid: String,
        val isCommitterPinned: Boolean,
        val epoch: Long,
    ) : ChannelMessageReading

    /**
     * The peer's update of their own leaf, built in [epoch], refused for their leaf holding another
     * key than the one this device pinned for them, [peerUuid], [pinned], see
     * [MlsException.IdentityKeyMismatch]: a key-change alert, see `channel.ChannelKeyAlerts`. Nothing
     * was stored, and the message can be read once the user pins the key their leaf holds.
     *
     * A plain class rather than a data class: its byte array would compare by identity.
     */
    class KeyChanged(val peerUuid: String, val epoch: Long, val pinned: ByteArray?) : ChannelMessageReading

    /**
     * The message will never be read: it is malformed, it is a Commit other than the peer's update
     * of their own leaf or a Proposal, the group it belongs to is not on this device, or reading it
     * would grow that group past the most a group may store, its sender having skipped too many
     * messages.
     */
    data object Unreadable : ChannelMessageReading

    /**
     * The user's own storage failed before anything was stored, so the same message can
     * be read again later.
     */
    data object Retry : ChannelMessageReading
}

/**
 * Reads the message a peer sent to the group [mlsGroupId], see [MlsGroup.processChannelMessage]: an
 * application message, or the peer's update of their own leaf, which renews it and takes the group
 * to the next epoch, see [channel.ChannelLeafRenewal].
 *
 * Reading consumes the message: MLS deletes the key that decrypts it as soon as the new
 * state is stored, so a message that was read has to be acted on, or kept, by the caller.
 *
 * Anything else, any other Commit, a resync from outside the group or a Proposal, is unreadable, and
 * refused before it can change the group. Every group a message is read in is shared with one peer
 * and never changes members, and which group that is, its sender names: the roster [joinGroupFrom]
 * checked would otherwise be theirs to change. The user's groups of several members are the
 * exception this device holds, whose creator changes them, which the group sync reads in instead,
 * see [processGroupMessageIn], and which a direct message naming one is never read in: the
 * direct-message sync checks and reads under [group.withGroupJoinLock], which a group is joined and
 * saved as one of them under, see [message.DirectMessageSync].
 *
 * So is a peer's update holding another key than the one pinned for them, refused for that, see
 * [MlsException.IdentityKeyMismatch], which nothing else they send would show: a key-change alert,
 * see [ChannelMessageReading.KeyChanged].
 */
internal suspend fun MlsClient.readChannelMessage(
    mlsGroupId: ByteArray,
    message: ByteArray,
): ChannelMessageReading {
    val processed = try {
        withGroup(mlsGroupId = mlsGroupId) { group ->
            group.processChannelMessage(message = message)
        }
    } catch (exception: MlsException) {
        return when {
            exception.isRetryable() -> ChannelMessageReading.Retry

            exception is MlsException.IdentityKeyMismatch -> {
                val epoch = commitEpochOf(message = message) ?: return ChannelMessageReading.Unreadable

                val pinned = try {
                    pinnedSignatureKeyFor(peerUuid = exception.v1)
                } catch (_: MlsException) {
                    return ChannelMessageReading.Retry
                }

                ChannelMessageReading.KeyChanged(peerUuid = exception.v1, epoch = epoch, pinned = pinned)
            }

            else -> ChannelMessageReading.Unreadable
        }
    }

    return when (processed) {
        is ProcessedMessage.ApplicationMessage -> ChannelMessageReading.Read(
            senderUserUuid = processed.senderUserUuid,
            payload = processed.payload,
            isSenderPinned = processed.isSenderPinned,
            epoch = checkNotNull(privateMessageEpochOf(message = message)) {
                "Every application message the library reads is a PrivateMessage."
            },
        )

        is ProcessedMessage.Commit -> {
            // Never absent, the library says, the peer still in the channel once it is applied.
            val committerUuid = processed.committerUserUuid ?: return ChannelMessageReading.Unreadable

            ChannelMessageReading.Update(
                committerUserUuid = committerUuid,
                isCommitterPinned = isPinned(peerUuid = committerUuid),
                epoch = processed.epoch.toLong(),
            )
        }

        // Never returned for a channel, see MlsGroup.processChannelMessage.
        is ProcessedMessage.Proposal, ProcessedMessage.Ignored -> ChannelMessageReading.Unreadable
    }
}

/**
 * Whether a key is pinned for [peerUuid], for a peer whose update was just taken, see
 * [ChannelMessageReading.Update]. False when the pin could not be read: the update is taken all
 * the same, and the peer goes unnoted, as for an unpinned one.
 */
private suspend fun MlsClient.isPinned(peerUuid: String): Boolean =
    try {
        pinnedSignatureKeyFor(peerUuid = peerUuid) != null
    } catch (_: MlsException) {
        false
    }

/**
 * Encrypts [payload] for the members of the group [mlsGroupId].
 *
 * It throws [MlsException] like every other operation on a group, and [isRetryable] tells
 * a storage failure from a group that is unusable for good.
 */
internal suspend fun MlsClient.encryptApplicationMessage(
    mlsGroupId: ByteArray,
    payload: ByteArray,
): ByteArray = withGroup(mlsGroupId = mlsGroupId) { group ->
    group.encryptApplicationMessage(payload = payload)
}

/**
 * The content key of an epoch of a group of several members, see [MlsGroup.contentKey]: what
 * everything written in the group in [epoch] is sealed under, the generation of the group's keys
 * numbered as the epoch is, 32 bytes.
 */
internal class EpochKey(val epoch: Long, val key: ByteArray)

/** What a message waiting in a group of several members came to, see [processGroupMessageIn]. */
internal class ProcessedGroupMessage(
    val processed: ProcessedMessage,

    /**
     * Every member the group holds once the message is processed, the user included, as its tree
     * holds them, see [MemberInfo], when it was a Commit the user is still in the group after; null
     * for anything else.
     */
    val membersAfterCommit: List<MemberInfo>?,

    /**
     * The content key of the epoch the Commit took the group to, derived as it was applied, when
     * it was a Commit the user is still in the group after; null for anything else. Derived then or
     * never: MLS gives the key of the epoch the group is in alone, see [MlsGroup.contentKey].
     */
    val keyAfterCommit: EpochKey?,
)

/**
 * Processes [message], one waiting for the user in the group of several members [mlsGroupId], the
 * one the server holds as [groupUuid], under [policy], see [MlsGroup.processIncomingMessage]: a
 * Commit is taken from the group's creator, and from any other member only when it removes exactly
 * the members the server stored it as removing, those who departed, and does nothing else, or,
 * stored with nobody departed, renews their own leaf and does nothing else, see
 * [group.GroupSync.renewLeaves]; a Proposal from nobody. Anything else changing the group is
 * refused with [MlsException.UnauthorizedChange], and stores nothing. A Commit from a member whose
 * leaf holds another signature key than the one this device pinned for them is refused with
 * [MlsException.IdentityKeyMismatch] naming them.
 *
 * Messages are processed in the order the server lists them, as a Commit read out of order is
 * refused, and leaves the group behind.
 *
 * Throws [MlsException] like every other operation on a group.
 */
internal suspend fun MlsClient.processGroupMessageIn(
    mlsGroupId: ByteArray,
    message: ByteArray,
    groupUuid: String,
    policy: CommitPolicy,
): ProcessedGroupMessage = withGroup(mlsGroupId = mlsGroupId) { group ->
    val processed = group.processIncomingMessage(message = message, policy = policy)

    val isStillIn = processed is ProcessedMessage.Commit && !processed.removedSelf

    // Read from the same copy, the tree the Commit left and the epoch it took the group to, before
    // anything else can reach it.
    ProcessedGroupMessage(
        processed = processed,
        membersAfterCommit = if (isStillIn) group.members() else null,
        keyAfterCommit = if (isStillIn) group.epochKey(groupUuid = groupUuid) else null,
    )
}

/**
 * The content key of the epoch the group [mlsGroupId], the one the server holds as [groupUuid], is
 * in, see [EpochKey]: what a group just created or joined seals under, and what a group whose key
 * this device did not keep as it reached that epoch derives still.
 */
internal suspend fun MlsClient.epochKeyIn(mlsGroupId: ByteArray, groupUuid: String): EpochKey =
    withGroup(mlsGroupId = mlsGroupId) { group -> group.epochKey(groupUuid = groupUuid) }

/**
 * The keys of a Commit of the user's pending in a group, see [commitKeysIn]: [current], the key of
 * the epoch it was built in, [epoch], and [next], the key of the epoch it leads to, one past it.
 */
internal class CommitKeys(val epoch: Long, val current: ByteArray, val next: ByteArray)

/**
 * The keys of the Commit of the user's pending in the group [mlsGroupId], the one the server holds
 * as [groupUuid], see [CommitKeys]: what the request storing it carries for the generation it leads
 * to, the link back to the key before and the user's copy of the key after, see
 * [MlsGroup.contentKeyAfterPendingCommit]. Nothing is stored, and the Commit stays pending.
 */
internal suspend fun MlsClient.commitKeysIn(mlsGroupId: ByteArray, groupUuid: String): CommitKeys =
    withGroup(mlsGroupId = mlsGroupId) { group ->
        CommitKeys(
            epoch = group.epoch().toLong(),
            current = group.contentKey(groupUuid = groupUuid),
            next = group.contentKeyAfterPendingCommit(groupUuid = groupUuid),
        )
    }

/** Who is in a group, as far as changing its members goes, see [rosterOf]. */
internal class GroupRoster(
    /**
     * Every member, the user included, as the group's tree holds them: who their credentials name,
     * and the key each signs with there, see [MemberInfo].
     */
    val members: List<MemberInfo>,

    /** The epoch the group is in. */
    val epoch: Long,

    /** Whether a Commit of the user's is pending in it: built, and neither applied nor discarded. */
    val hasPendingCommit: Boolean,
) {
    /** Every member, the user included, as their credentials name them. */
    val memberUuids: List<String>
        get() = members.map { it.userUuid }
}

/**
 * Who is in the group [mlsGroupId], by its tree rather than by anything the server said, see
 * [GroupRoster].
 */
internal suspend fun MlsClient.rosterOf(mlsGroupId: ByteArray): GroupRoster =
    withGroup(mlsGroupId = mlsGroupId) { group ->
        GroupRoster(
            members = group.members(),
            epoch = group.epoch().toLong(),
            hasPendingCommit = group.hasPendingCommit(),
        )
    }

/**
 * Builds the Commit adding the owners of [invitees] to the group [mlsGroupId], and the one Welcome
 * that lets them all in, carrying [welcomePayload] to each of them, see [MlsGroup.addMembers]. The
 * Commit stays pending until [applyPendingCommitIn] or [discardPendingCommitIn].
 */
internal suspend fun MlsClient.addMembersTo(
    mlsGroupId: ByteArray,
    invitees: List<InviteeKeyPackage>,
    welcomePayload: ByteArray,
): AddMembersOutput = withGroup(mlsGroupId = mlsGroupId) { group ->
    group.addMembers(invitees = invitees, welcomePayload = welcomePayload)
}

/**
 * Builds the Commit removing [userUuids] from the group [mlsGroupId], see
 * [MlsGroup.removeMembers]. It stays pending until [applyPendingCommitIn] or
 * [discardPendingCommitIn].
 */
internal suspend fun MlsClient.removeMembersFrom(mlsGroupId: ByteArray, userUuids: List<String>): ByteArray =
    withGroup(mlsGroupId = mlsGroupId) { group -> group.removeMembers(userUuids = userUuids) }

/**
 * Builds a Commit in the group [mlsGroupId] that changes none of its members, see
 * [MlsGroup.update], renewing the user's own leaf: the update due in every group the user is in,
 * see [group.GroupSync.renewLeaves], and the replacement of a Commit nobody could apply, when there
 * is nobody to remove with it, see [group.GroupSync]. It stays pending until [applyPendingCommitIn]
 * or [discardPendingCommitIn].
 */
internal suspend fun MlsClient.updateIn(mlsGroupId: ByteArray): ByteArray =
    withGroup(mlsGroupId = mlsGroupId) { group -> group.update() }

/** What applying a Commit of the user's left a group as, see [applyPendingCommitIn]. */
internal class AppliedCommit(
    /** Every member the group holds then, the user included, as its tree holds them, see [MemberInfo]. */
    val members: List<MemberInfo>,

    /** The content key of the epoch it took the group to, see [EpochKey]. */
    val key: EpochKey,
)

/**
 * Applies the Commit of the user's pending in the group [mlsGroupId], the one the server holds as
 * [groupUuid], once the server took it, and returns what the group is then, see [AppliedCommit].
 */
internal suspend fun MlsClient.applyPendingCommitIn(mlsGroupId: ByteArray, groupUuid: String): AppliedCommit =
    withGroup(mlsGroupId = mlsGroupId) { group ->
        group.applyPendingCommit()

        AppliedCommit(members = group.members(), key = group.epochKey(groupUuid = groupUuid))
    }

/**
 * Discards the Commit of the user's pending in the group [mlsGroupId]: the server refused it, or it
 * was never sent. The group stays in the epoch it is in.
 */
internal suspend fun MlsClient.discardPendingCommitIn(mlsGroupId: ByteArray) =
    withGroup(mlsGroupId = mlsGroupId) { group -> group.clearPendingCommit() }

/** An update of the user's own leaf in a channel, see [channelUpdateIn]: [commit], built in [epoch]. */
internal class ChannelUpdate(val epoch: Long, val commit: ByteArray)

/**
 * Builds an update of the user's own leaf in the channel [mlsGroupId], see [MlsGroup.update], and
 * returns it, or null when the channel is past [latestEpoch], the latest epoch to build it in, if
 * any, see [channel.ChannelLeafRenewal]. It stays pending until [applyChannelUpdateIn] or
 * [discardPendingCommitIn].
 *
 * A Commit already pending is discarded first: none goes out but one recorded beforehand, see
 * [database.data.local.entity.PendingChannelUpdateEntity], and this is only built where none is.
 */
internal suspend fun MlsClient.channelUpdateIn(mlsGroupId: ByteArray, latestEpoch: Long?): ChannelUpdate? =
    withGroup(mlsGroupId = mlsGroupId) { group ->
        val epoch = group.epoch().toLong()

        if (latestEpoch != null && epoch > latestEpoch) return@withGroup null

        if (group.hasPendingCommit()) group.clearPendingCommit()

        ChannelUpdate(epoch = epoch, commit = group.update())
    }

/**
 * Applies the update of the user's pending in the channel [mlsGroupId], once the server stored it,
 * see [channelUpdateIn].
 */
internal suspend fun MlsClient.applyChannelUpdateIn(mlsGroupId: ByteArray) =
    withGroup(mlsGroupId = mlsGroupId) { group -> group.applyPendingCommit() }

/**
 * Whether a Commit of the user's is pending in the group [mlsGroupId], or null when this device no
 * longer holds the group.
 */
internal suspend fun MlsClient.hasPendingCommitIn(mlsGroupId: ByteArray): Boolean? =
    try {
        withGroup(mlsGroupId = mlsGroupId) { group -> group.hasPendingCommit() }
    } catch (_: MlsException.GroupNotFound) {
        null
    }

/**
 * Deletes a group this device has no further use for.
 *
 * A failure is not reported: whatever made the group useless has already happened, and a
 * group left behind holds nothing a peer can still reach. Only one the user was removed from, or
 * left, is in the way of anything, the Welcome adding them back, and is deleted again before that
 * is read, see [deleteGroupOf].
 */
internal suspend fun MlsClient.deleteGroupQuietly(mlsGroupId: ByteArray) {
    try {
        deleteGroupOf(mlsGroupId = mlsGroupId)
    } catch (_: MlsException) {
        // See above.
    }
}

/**
 * Deletes the group [mlsGroupId], one already deleted staying as it is, see
 * [MlsClient.deleteGroup].
 *
 * Throws [MlsException] when the user's storage fails, which leaves the group held: what a group
 * the user was removed from, or left, is deleted with before they are let back in, the state
 * still held refusing every Welcome to it, see [MlsClient.inspectWelcome].
 */
internal suspend fun MlsClient.deleteGroupOf(mlsGroupId: ByteArray) {
    withGroupLock(mlsGroupId = mlsGroupId) {
        withContext(Dispatchers.IO) {
            deleteGroup(mlsGroupId = mlsGroupId)
        }
    }
}

/**
 * Deletes the secrets of the user's key packages that expired long enough ago that no
 * Welcome can still need them, and of the last-resort ones retired long enough ago, see
 * [MlsClient.pruneKeyPackages].
 *
 * A failure is not reported: whatever is not deleted now, the next prune deletes.
 */
internal suspend fun MlsClient.pruneKeyPackagesQuietly() {
    withContext(Dispatchers.IO) {
        try {
            pruneKeyPackages()
        } catch (_: MlsException) {
            // See above.
        }
    }
}

/**
 * Builds a group holding the user and [invitee], and returns it with the Welcome that lets
 * them in.
 *
 * Its id is a channel's, derived from a nonce the library draws, which no group the server
 * holds can have, see [joinGroupFrom].
 *
 * One of the two operations [withGroup] cannot cover, its id being known to nobody until
 * it returns, so it carries its own dispatcher. Callers that build a group for a peer take
 * [withPeerLock] around the whole check-then-act instead, which is what keeps two of these
 * from running for the same peer.
 */
internal suspend fun MlsClient.createGroupWith(invitee: InviteeKeyPackage): GroupCreation =
    withContext(Dispatchers.IO) {
        createGroup(groupUuid = null, invitees = listOf(invitee), welcomePayload = null)
    }

/**
 * Builds the group the server is to hold under [groupUuid], holding the user and every one of
 * [invitees], and returns it with the one Welcome that lets them all in, carrying [welcomePayload]
 * to each of them.
 *
 * What a group the user creates is built with, as [createGroupWith] builds a channel. Its id is
 * derived from [groupUuid], which is what its invitees join it as, see [inspectGroupWelcome]. There
 * is no group to lock until this returns, as there, so it carries its own dispatcher, and what
 * stands in for the group lock around it is [group.withGroupsLock], held by the creation for the
 * whole of it.
 */
internal suspend fun MlsClient.createGroupOf(
    groupUuid: String,
    invitees: List<InviteeKeyPackage>,
    welcomePayload: ByteArray,
): GroupCreation =
    withContext(Dispatchers.IO) {
        createGroup(groupUuid = groupUuid, invitees = invitees, welcomePayload = welcomePayload)
    }

/**
 * Reads the Welcome to the group of several members the server lists as [groupUuid], [welcome],
 * for who wrote it, who else is in the group and what it hands over, and stores nothing, see
 * [MlsClient.inspectWelcome].
 *
 * What a group the user was added to is trusted or refused on before [joinGroupOf] stores it: a
 * group once stored is never joined again, deleted or not, so a Welcome joined only to be refused,
 * or left waiting, would leave its group unjoinable here. A Welcome to any group but [groupUuid]
 * is refused as well, the library deriving the group's id from its UUID, which no channel or
 * contact request can have. Any member can derive it too, and create a group of their own under
 * [groupUuid], whose Welcome this would read as one to that group: [welcome] is to be the one the
 * server wrote with the group, see [group.GroupSync]. The members' identities are checked against
 * those pinned for them, so a writer this device pinned is the one who signed it.
 *
 * Throws [MlsException] as the join does for a Welcome that is no way in, or when storage fails.
 */
internal suspend fun MlsClient.inspectGroupWelcome(welcome: ByteArray, groupUuid: String): WelcomeInspection =
    withContext(Dispatchers.IO) {
        inspectWelcome(welcome = welcome, expectedGroupUuid = groupUuid)
    }

/**
 * A group joined from a Welcome, see [joinGroupOf] and [joinGroupFrom]: its MLS id, [mlsGroupId],
 * and whether the Welcome was sealed to the user's last-resort key package, [isFromLastResort],
 * which outlives the join, so that the user's leaf is to be renewed at once, see
 * [group.GroupSync.renewLeaves] and [channel.ChannelLeafRenewal].
 */
internal class JoinedGroup(val mlsGroupId: ByteArray, val isFromLastResort: Boolean)

/**
 * Joins the group of several members the server lists as [groupUuid], from the Welcome [welcome],
 * and returns it, see [JoinedGroup], pinning nobody.
 *
 * What a group the user was added to is joined with, as [joinGroupFrom] joins a channel, once
 * [inspectGroupWelcome] found it worth joining. The join is refused unless the Welcome is to
 * [groupUuid], as the inspection checked, and the group holds exactly the user and
 * [expectedMembers], the members that inspection read in the Welcome's tree, which whoever wrote
 * it signed. Not those the server lists: that list is today's, the tree the one of the epoch the
 * Welcome opens, and a member who left the group since, or deleted their account, is gone from
 * the one and still in the other until the creator's device next syncs and removes them, see
 * [group.GroupSync].
 *
 * Those this device pinned an identity for are checked against it, the others left unpinned:
 * theirs is whatever key package the server served whoever wrote the Welcome, which is not
 * something to take its word for, and nothing here is read from them.
 *
 * Carries its own dispatcher, there being no group to lock until the join has stored it, as for
 * [joinGroupFrom], and what stands in for the group lock around it is [group.withGroupsLock],
 * held by the group sync for the whole of it.
 */
internal suspend fun MlsClient.joinGroupOf(
    welcome: ByteArray,
    groupUuid: String,
    expectedMembers: List<String>,
): JoinedGroup =
    withContext(Dispatchers.IO) {
        val join = joinGroup(
            welcome = welcome,
            expectedGroupUuid = groupUuid,
            expectedMembers = expectedMembers,
            pinMembers = false,
        )

        JoinedGroup(mlsGroupId = join.mlsGroupId, isFromLastResort = join.fromLastResort)
    }

/**
 * Joins the group [welcome] was sealed for, and returns it, see [JoinedGroup], pinning [peerUuid]
 * when [pinPeer] says this device already trusts them, and leaving that to [pinPeerIn] otherwise.
 *
 * A join that pins stores the group before it writes the pin, see [MlsClient.joinGroup], so its
 * storage failing can leave the group joined and its Welcome spent, refused ever after. The Welcome
 * is read first, see [MlsClient.inspectWelcome], and such a join is recovered under the id it
 * names, the peer pinned from the group as [pinPeerIn] does, and whether it was sealed to the user's
 * last-resort key package as it says.
 *
 * [peerUuid] is who the server says sent the Welcome, which it knows from their session.
 * The join is refused unless the group holds exactly the user and [peerUuid], so a
 * Welcome from one user cannot make a channel to another, or seat anybody else in it, and
 * unless its id is a channel's, see [createGroupWith]: a Welcome given the id of a group the
 * server holds, which every member of that group reads, would otherwise be stored under it,
 * and leave that group refused as already joined, see [inspectGroupWelcome].
 *
 * The other operation [withGroup] cannot cover: the id is only known once the join has
 * stored it, which is also why the id a caller was *told* the group has is worth nothing
 * next to the one this returns.
 */
internal suspend fun MlsClient.joinGroupFrom(
    welcome: ByteArray,
    peerUuid: String,
    pinPeer: Boolean,
): JoinedGroup {
    val inspected = if (pinPeer) {
        withContext(Dispatchers.IO) { inspectWelcome(welcome = welcome, expectedGroupUuid = null) }
    } else {
        null
    }

    return try {
        withContext(Dispatchers.IO) {
            val join = joinGroup(
                welcome = welcome,
                expectedGroupUuid = null,
                expectedMembers = listOf(peerUuid),
                pinMembers = pinPeer,
            )

            JoinedGroup(mlsGroupId = join.mlsGroupId, isFromLastResort = join.fromLastResort)
        }
    } catch (exception: MlsException.StorageFailed) {
        if (inspected == null || !holdsGroup(mlsGroupId = inspected.mlsGroupId)) throw exception

        pinPeerIn(mlsGroupId = inspected.mlsGroupId, peerUuid = peerUuid)

        JoinedGroup(mlsGroupId = inspected.mlsGroupId, isFromLastResort = inspected.fromLastResort)
    }
}

/**
 * A GroupInfo of a group of several members this device holds, see [rejoinGroupInfoIn]: [groupInfo],
 * as the library serialised it, of [epoch], the epoch the group was in as it was exported.
 */
internal class ExportedGroupInfo(val epoch: Long, val groupInfo: ByteArray)

/**
 * The GroupInfo of the epoch the group of several members [mlsGroupId] is in, see
 * [MlsGroup.rejoinGroupInfo], with that epoch, read from the same copy of the group: what a member
 * whose device a log-out emptied rejoins the group from, see [rejoinGroupOf], which another
 * member's device exports for them once the server says they asked for one, see
 * [group.GroupRejoiner]. It travels unsealed, and holds the group's tree, its members' user UUIDs
 * and public keys, and nothing anybody could read the group with.
 */
internal suspend fun MlsClient.rejoinGroupInfoIn(mlsGroupId: ByteArray): ExportedGroupInfo =
    withGroup(mlsGroupId = mlsGroupId) { group ->
        ExportedGroupInfo(epoch = group.epoch().toLong(), groupInfo = group.rejoinGroupInfo())
    }

/**
 * Rejoins the group of several members the server lists as [groupUuid] from outside it, from
 * [groupInfo], a GroupInfo another member exported for [expectedEpoch], see [rejoinGroupInfoIn],
 * and returns its id, the Commit to send and the epoch it takes the group to, see
 * [MlsClient.rejoinGroup]: the resync of the user's own leaf, for a group a log-out took the MLS
 * state of, see [group.GroupRejoiner].
 *
 * Refused unless the GroupInfo was signed by a member this device pinned, by one it pinned nothing
 * for under the key [vouchedMembers] holds for them, by user UUID, or by the user, see
 * [MlsException.UntrustedGroupInfo], and is of [groupUuid] and [expectedEpoch], with a tree holding
 * the user, under the signature key this device holds, and exactly [expectedMembers] besides, the
 * members the server lists and those departed whom no Commit removed yet; nothing is deleted then.
 * Refused too below [minEpoch], or the floor the record of the group's deletion holds, and when the
 * GroupInfo's signer or anybody its tree holds is among [removedMembers], see [MlsClient.rejoinGroup]:
 * a GroupInfo of an epoch that ended, replayed, or one a removed member made.
 * Past those checks, whatever this device held of the group is deleted, and the state built stored
 * at once, in the epoch the Commit makes and with nothing pending: mls-rs builds a Commit from
 * outside a group already applied.
 *
 * Carries its own dispatcher, as [joinGroupOf] does, and what stands in for the group lock around
 * it is [group.withGroupsLock], held by the group sync for the whole of it, and
 * [group.withGroupJoinLock], held until the database names the group.
 */
internal suspend fun MlsClient.rejoinGroupOf(
    groupInfo: ByteArray,
    groupUuid: String,
    expectedEpoch: Long,
    minEpoch: Long,
    expectedMembers: List<String>,
    removedMembers: List<String>,
    vouchedMembers: Map<String, ByteArray>,
): GroupRejoin =
    withContext(Dispatchers.IO) {
        rejoinGroup(
            groupInfo = groupInfo,
            expectedGroupUuid = groupUuid,
            expectedEpoch = expectedEpoch.toULong(),
            minEpoch = minEpoch.toULong(),
            expectedMembers = expectedMembers,
            removedMembers = removedMembers,
            vouchedMembers = vouchedMembers.map { (userUuid, signatureKey) ->
                VouchedMember(userUuid = userUuid, signatureKey = signatureKey)
            },
        )
    }

/**
 * What the GroupInfo [groupInfo] of the group the server holds as [groupUuid] says of its members,
 * see [MlsClient.inspectGroupInfo], its signer trusted as a rejoin trusts them, those pinned under
 * their pin and the others under the key [vouchedMembers] holds for them, by user UUID: for the key
 * a key-change alert is about, see [group.GroupKeyAlerts]. Nothing is stored, and the keys it holds
 * are only its signer's word until the user verifies them.
 *
 * Throws [MlsException], [MlsException.UntrustedGroupInfo] for a signer not trusted so.
 */
internal suspend fun MlsClient.inspectGroupInfoOf(
    groupInfo: ByteArray,
    groupUuid: String,
    vouchedMembers: Map<String, ByteArray>,
): GroupInfoContents =
    withContext(Dispatchers.IO) {
        inspectGroupInfo(
            groupInfo = groupInfo,
            expectedGroupUuid = groupUuid,
            vouchedMembers = vouchedMembers.map { (userUuid, signatureKey) ->
                VouchedMember(userUuid = userUuid, signatureKey = signatureKey)
            },
        )
    }

/**
 * The safety number of the user and [peerUuid] under [signatureKey], whatever key is pinned for them,
 * see [MlsClient.safetyNumberForKey]: what the user compares with the one [peerUuid]'s device shows
 * to tell the key a key-change alert is about is theirs, see [group.GroupKeyAlerts].
 *
 * Throws [MlsException.InvalidCredential] for a UUID not in canonical form.
 */
internal suspend fun MlsClient.safetyNumberForKeyOf(peerUuid: String, signatureKey: ByteArray): String =
    withContext(Dispatchers.IO) { safetyNumberForKey(peerUserUuid = peerUuid, peerSignatureKey = signatureKey) }

/**
 * Whether the group [mlsGroupId] is still stored on this device.
 *
 * Only a group found missing says no: one that could not be read for any other reason is
 * taken to be there, as it most likely is.
 */
internal suspend fun MlsClient.holdsGroup(mlsGroupId: ByteArray): Boolean =
    try {
        withGroup(mlsGroupId = mlsGroupId) {}

        true
    } catch (exception: MlsException) {
        exception !is MlsException.GroupNotFound
    }

/**
 * Pins [peerUuid] to the identity they hold in the group [mlsGroupId], which was joined
 * without pinning them.
 *
 * Throws [MlsException.IdentityKeyMismatch] when a different identity was pinned for
 * [peerUuid] since.
 */
internal suspend fun MlsClient.pinPeerIn(mlsGroupId: ByteArray, peerUuid: String) {
    withGroup(mlsGroupId = mlsGroupId) { it.pinMembers(expectedMembers = listOf(peerUuid)) }
}

/**
 * Pins [userUuid] to the identity they hold in the group of several members [mlsGroupId], and
 * nobody else, see [MlsGroup.pinMember]: a group the server holds, whose tree is its creator's
 * word, which this device takes for one of its members before sending them a contact request, so
 * that the key package the server serves for them is checked against it, see
 * [contact.ContactRequestSender].
 *
 * Throws [MlsException.UnexpectedMembers] when no member of the group but the user holds
 * [userUuid], and [MlsException.IdentityKeyMismatch] when a different identity is pinned for them,
 * which stays pinned.
 */
internal suspend fun MlsClient.pinMemberOf(mlsGroupId: ByteArray, userUuid: String) =
    withGroup(mlsGroupId = mlsGroupId) { it.pinMember(userUuid = userUuid) }

/**
 * Checks the identity [peerUuid] holds in the group [mlsGroupId] against the one pinned for
 * them, if any, and pins nothing: what [pinPeerIn] checks, before trusting them with
 * something that may never land.
 *
 * Throws [MlsException.IdentityKeyMismatch] when a different identity is pinned for
 * [peerUuid].
 */
internal suspend fun MlsClient.verifyPeerIn(mlsGroupId: ByteArray, peerUuid: String) =
    withGroup(mlsGroupId = mlsGroupId) { it.verifyMembers(expectedMembers = listOf(peerUuid)) }

/**
 * The MLS identity this device pinned for [peerUuid], or null when it has never met them.
 *
 * What gets backed up, so that a log-out does not leave the next login pinning whichever
 * key package the server happens to serve.
 *
 * Throws [MlsException] when the pin could not be read, which every caller has to tell
 * apart from there being none: taken for none, it would be backed up as missing for good,
 * or a key checked against nothing at all.
 */
internal suspend fun MlsClient.pinnedSignatureKeyFor(peerUuid: String): ByteArray? =
    withContext(Dispatchers.IO) { pinnedSignatureKey(userUuid = peerUuid) }

/**
 * Puts back the identity pinned for [peerUuid], and says whether it agreed with what this
 * device already held.
 *
 * False means the restored pin and a pin made since name different keys, which is the event
 * pinning exists to report: something served a different identity for this contact. It is
 * reported rather than resolved, since only the user comparing safety numbers with the peer
 * can say which is right.
 *
 * Throws [MlsException] when the pin could not be stored, which leaves it missing.
 */
internal suspend fun MlsClient.restorePin(peerUuid: String, signatureKey: ByteArray): Boolean =
    withContext(Dispatchers.IO) {
        try {
            pinIdentity(userUuid = peerUuid, signatureKey = signatureKey)

            true
        } catch (_: MlsException.IdentityKeyMismatch) {
            false
        }
    }

/**
 * The safety number the user and [peerUuid] compare to tell that nobody stands between them, or
 * null when this device pinned no identity for [peerUuid].
 *
 * Made of the user's own identity and the one pinned for [peerUuid], never of a key package or
 * anything else the server serves: the two phones show the same number only when each pinned
 * the other's real identity, see [MlsClient.safetyNumber].
 *
 * Throws [MlsException] when the pin could not be read.
 */
internal suspend fun MlsClient.safetyNumberWith(peerUuid: String): String? =
    withContext(Dispatchers.IO) { safetyNumber(peerUserUuid = peerUuid) }

/**
 * Runs [block] as the only thing reaching the channel to [peerUuid].
 *
 * [withGroup] locks a group that exists; this locks the decision of whether one should.
 * Reading the stored channel, finding none, fetching a key package and building a group is
 * a read-modify-write across two network calls, and its callers run concurrently by
 * construction: a push sync and a screen's sync, or the fan-out of a new expense and the
 * recovery of an old one, can all want the same peer at once. Two of them would each build
 * a group and each hand the peer a Welcome, the peer would join whichever reached them
 * first, and everything sent in the other would be unreadable, acknowledged, and gone.
 *
 * So the lock is held across the whole of it, and the stored channel is read again inside
 * it: the window this closes is the key-package round trip, not the group creation.
 */
internal suspend fun <T> withPeerLock(peerUuid: String, block: suspend () -> T): T {
    val lock = peerLockRegistry.withLock {
        peerLocks.getOrPut(peerUuid) { Mutex() }
    }

    return lock.withLock { block() }
}

/** The content key of the epoch this group is in, see [EpochKey]. */
private fun MlsGroup.epochKey(groupUuid: String) =
    EpochKey(epoch = epoch().toLong(), key = contentKey(groupUuid = groupUuid))

/**
 * The epoch the MLS Commit [message] was built in, read from its cleartext header, or null when
 * it is no Commit the server stores: what the server reads of a Commit to hold it to the group's
 * epoch, see [group.GroupSync]. Nothing is decrypted or checked, and the header is whatever its
 * sender wrote: what this tells of a message the library refused is only ever what its sender
 * claimed, to tell a Commit refused from anything else refused.
 *
 * Every member's Commit is encrypted to the group, but for the one a member rejoins it with from
 * outside it after a log-out, see [rejoinGroupOf], which MLS has travel in the clear: a member's
 * device refusing that one reads it as a Commit refused at its epoch too, which the group's creator
 * replaces as any, see [group.GroupSync]. No other message in the clear is one the server stores
 * as a Commit, a member's or a Proposal from outside the group, and none is read as one here.
 *
 * RFC 9420, §6: the protocol version, `mls10`, and the wire format as 16-bit integers, then the
 * group id, a vector whose length is a variable-length integer of one, two or four bytes as its
 * first two bits say, and the epoch as a 64-bit integer. Then, for `mls_private_message`, the
 * content type, `commit` being 3. For `mls_public_message`, the sender first, its type as an 8-bit
 * integer, `new_member_commit` being 4, which carries nothing more, and the authenticated data, a
 * vector as the group id is, before the content type. All big-endian.
 */
internal fun commitEpochOf(message: ByteArray): Long? {
    val header = HeaderReader(message = message)

    if (header.number(count = 2) != MLS_10) return null

    val wireFormat = header.number(count = 2)

    if (wireFormat != PRIVATE_MESSAGE && wireFormat != PUBLIC_MESSAGE) return null

    header.skipVector() ?: return null

    val epoch = header.number(count = 8) ?: return null

    // An epoch past what a signed 64-bit integer holds is one no group reaches.
    if (epoch < 0) return null

    if (wireFormat == PUBLIC_MESSAGE) {
        if (header.number(count = 1) != NEW_MEMBER_COMMIT) return null

        header.skipVector() ?: return null
    }

    if (header.number(count = 1) != COMMIT) return null

    return epoch
}

/**
 * The epoch the MLS `PrivateMessage` [message] was sent in, read from its cleartext header as
 * [commitEpochOf] reads it, or null when it is none: of a message the library read, what epoch its
 * sender was at, the header being among what the library authenticates, see [readChannelMessage].
 */
internal fun privateMessageEpochOf(message: ByteArray): Long? {
    val header = HeaderReader(message = message)

    if (header.number(count = 2) != MLS_10 || header.number(count = 2) != PRIVATE_MESSAGE) return null

    header.skipVector() ?: return null

    return header.number(count = 8)?.takeIf { it >= 0 }
}

/** Reads the cleartext header of an MLS message front to back, see [commitEpochOf]. */
private class HeaderReader(private val message: ByteArray) {
    private var at = 0

    /** The next [count] bytes as a big-endian number, or null when the message ends first. */
    fun number(count: Int): Long? {
        if (at + count > message.size) return null

        val number = (at until at + count).fold(0L) { number, index ->
            (number shl 8) or (message[index].toLong() and 0xff)
        }

        at += count

        return number
    }

    /**
     * Skips the vector starting here, a variable-length integer of one, two or four bytes as its
     * first two bits say, then that many bytes, or returns null when the message ends first or the
     * length says none.
     */
    fun skipVector(): Unit? {
        val first = number(count = 1) ?: return null

        val length = when (first shr 6) {
            0L -> first and 0x3f
            1L -> ((first and 0x3f) shl 8) or (number(count = 1) ?: return null)
            2L -> ((first and 0x3f) shl 24) or (number(count = 3) ?: return null)
            else -> return null
        }

        if (at + length > message.size) return null

        at += length.toInt()

        return Unit
    }
}

/**
 * Whether [message] is a member's rejoin of their group from outside it, see [rejoinGroupOf]: the one
 * Commit a member's device takes that travels in the clear, see [commitEpochOf].
 */
internal fun isRejoinCommit(message: ByteArray): Boolean =
    message.size > 4 &&
        (((message[2].toLong() and 0xff) shl 8) or (message[3].toLong() and 0xff)) == PUBLIC_MESSAGE &&
        commitEpochOf(message = message) != null

/** The only MLS protocol version, `mls10`, see [commitEpochOf]. */
private const val MLS_10 = 1L

/**
 * The wire format of a `PublicMessage`, which a Commit from outside a group travels as, see
 * [commitEpochOf].
 */
private const val PUBLIC_MESSAGE = 1L

/** The wire format of a `PrivateMessage`, which every member's message travels as, see [commitEpochOf]. */
private const val PRIVATE_MESSAGE = 2L

/** The sender type of a Commit from outside a group, `new_member_commit`, see [commitEpochOf]. */
private const val NEW_MEMBER_COMMIT = 4L

/** The content type of a Commit, see [commitEpochOf]. */
private const val COMMIT = 3L

/**
 * Whether the operation that threw may succeed if tried again later.
 *
 * Only the user's own storage failing, or a lock poisoned by a panic, which a restart
 * clears, is worth trying again later. Every other refusal is about the message or the
 * group itself, a group grown too large included, and is taken as final.
 */
internal fun MlsException.isRetryable(): Boolean =
    this is MlsException.StorageFailed || this is MlsException.LockPoisoned

/**
 * Runs [block] on the group [mlsGroupId], alone.
 *
 * Every operation on a group loads the state the store holds, advances it and writes it
 * back, and the library serialises that only within the copy one caller loaded, not over
 * the group. Two callers at once would each undo what the other stored, which for MLS is
 * no mere lost update: a copy that never saw a message puts back the key that message
 * consumed.
 *
 * Loading a group is private to this file for that reason, and every operation on one goes
 * through a function above. The two this cannot cover are creating and joining a group,
 * whose id is either known to nobody yet or known only once the join has stored it: those
 * are [createGroupWith] and [joinGroupFrom], and what stands in for the group lock around
 * them is [withPeerLock], which locks the peer instead, and [createGroupOf], [joinGroupOf]
 * and [rejoinGroupOf], around which [group.withGroupsLock] does.
 */
private suspend fun <T> MlsClient.withGroup(mlsGroupId: ByteArray, block: (MlsGroup) -> T): T =
    withGroupLock(mlsGroupId = mlsGroupId) {
        withContext(Dispatchers.IO) {
            loadGroup(mlsGroupId = mlsGroupId).use(block)
        }
    }

/** Runs [block] holding the lock of the group [mlsGroupId], see [withGroup]. */
private suspend fun <T> withGroupLock(mlsGroupId: ByteArray, block: suspend () -> T): T {
    val lock = groupLockRegistry.withLock {
        groupLocks.getOrPut(Base64.Default.encode(mlsGroupId)) { Mutex() }
    }

    return lock.withLock { block() }
}

/**
 * One lock per group, as process-wide as the store they stand for: one client is opened
 * per process over one store, see [MlsIdentityRepository], and a group id names a group in
 * it for as long as it exists.
 *
 * A lock stays behind for every group the session touched: a mutex per group the user
 * belongs to, and one per group id a direct message named, held or not, each keyed by 32
 * bytes, see [message.DirectMessageEnvelope.parse], and at most one per message.
 */
private val groupLocks = mutableMapOf<String, Mutex>()

/** Guards [groupLocks], so two callers reaching the same group first share its lock. */
private val groupLockRegistry = Mutex()

/**
 * One lock per peer, guarding the channel to them rather than a group, see [withPeerLock].
 *
 * Keyed by user UUID rather than by group id because the whole point is the moment there is
 * no group yet.
 */
private val peerLocks = mutableMapOf<String, Mutex>()

/** Guards [peerLocks], so two callers reaching the same peer first share its lock. */
private val peerLockRegistry = Mutex()
