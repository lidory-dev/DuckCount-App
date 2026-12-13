package channel

import authenticationUtils.getAuthenticatedUserUuid
import database.data.local.dao.ContactDao
import database.data.local.dao.DirectChannelDao
import database.data.local.dao.IdentityConflictDao
import database.data.local.entity.DirectChannelEntity
import group.firstLeafRenewalAfter
import group.nextLeafRenewalAfter
import mls.KeyPackageApi
import mls.MlsIdentityRepository
import mls.createGroupWith
import mls.deleteGroupQuietly
import mls.holdsGroup
import mls.isRetryable
import mls.pinnedSignatureKeyFor
import mls.withPeerLock
import uniffi.lib_duckcount.MlsClient
import uniffi.lidory_crypto_core.InviteeKeyPackage
import uniffi.lidory_crypto_core.MlsException
import util.NetworkError
import util.Result
import util.nowEpochMilliseconds
import util.spendMessageBudget
import kotlin.io.encoding.Base64

/**
 * The MLS group this device reaches one other user through, built on demand.
 *
 * A channel is not a contact, see [DirectChannelEntity]. It is whatever group the user and
 * a peer currently share, whether a contact request created it, the peer rebuilt it after
 * logging out, or this device had to build one because a one-time expense named somebody it
 * had no way to reach.
 *
 * Rebuilding on demand is what makes a log-out survivable at all. The vault restores who the
 * user's contacts are and the MLS signature key that makes them still recognisable to those
 * contacts, but never the groups: their state lived in the database the log-out wiped, and
 * MLS has no way back into a group you have left, since `lib-duckcount` builds its client
 * with external commits refused. A fresh key package and a fresh group is the only way
 * back, and this is where that happens.
 */
class DirectChannelRepository(
    private val directChannelDao: DirectChannelDao,
    private val contactDao: ContactDao,
    private val identityConflictDao: IdentityConflictDao,
    private val keyPackageApi: KeyPackageApi,
    private val mlsIdentityRepository: MlsIdentityRepository,
) {

    /**
     * The channel to [peerUuid], building one when this device holds none.
     *
     * The returned [DirectChannel.welcome] is non-null while the peer has not been seen in
     * the group yet, and every message sent on the channel has to carry it: sends to one
     * peer run side by side and can reach the server in either order, so any of them may be
     * the first the peer reads, and one that reached them without it would be unreadable,
     * acknowledged, and gone for good.
     *
     * A channel whose Welcome has gone unanswered for long enough gets a new group, built
     * from a new key package: the Welcome may have been sealed to one whose secret the
     * peer's own log-out wiped, and resending it could then never work. Its group is kept
     * as the previous one, see [DirectChannelEntity.previousMlsGroupId]: the peer may have
     * joined it all the same, and only their [ChannelJoined] has been lost or withheld. The
     * groups held
     * before move down the same window as with [adopt].
     */
    suspend fun ensureChannel(peerUuid: String): Result<DirectChannel, DirectChannelError> {
        val ownUserUuid = getAuthenticatedUserUuid()
            ?: return Result.Error(DirectChannelError.NoSession)

        // Before anything reaches the network: asking the server for our own key package
        // would consume one of the twenty this device published for real peers.
        if (peerUuid == ownUserUuid) return Result.Error(DirectChannelError.Self)

        val client = when (val opened = mlsIdentityRepository.client()) {
            is Result.Success -> opened.data
            is Result.Error -> return Result.Error(DirectChannelError.Identity(opened.error))
        }

        return withPeerLock(peerUuid = peerUuid) {
            // Before the stored channel too, which may predate the conflict. Checked once the
            // client is open, since opening it is one of the places a conflict comes to light.
            if (identityConflictDao.isBlocked(peerUuid = peerUuid)) {
                return@withPeerLock Result.Error(DirectChannelError.IdentityChanged)
            }

            // Read again inside the lock: the caller may have looked before waiting for it.
            val stored = directChannelDao.get(peerUuid = peerUuid)
            val storedGroupId = stored?.mlsGroupId

            if (storedGroupId != null && !stored.isWelcomeSpent()) {
                return@withPeerLock Result.Success(
                    DirectChannel(mlsGroupId = storedGroupId, welcome = stored.pendingWelcome),
                )
            }

            // Building would pin whatever identity the key package carries, so it is only done
            // for a peer already pinned: adding a contact pins them, and the vault gives their
            // pin back after a log-out. Otherwise the server would get to name them, and could
            // arrange that by keeping them out of the vault read that restores the pins.
            val pinned = try {
                client.pinnedSignatureKeyFor(peerUuid = peerUuid)
            } catch (_: MlsException) {
                return@withPeerLock Result.Error(DirectChannelError.Storage)
            }

            if (pinned == null) return@withPeerLock Result.Error(DirectChannelError.NotPinned)

            build(client = client, peerUuid = peerUuid, stored = stored)
        }
    }

    /**
     * Deletes the channel to [peerUuid] once the user found the key its key-change alert is about not
     * theirs, see [ChannelKeyAlerts.reject]: every group of it, which [client] holds, and its row
     * emptied, see [DirectChannelDao.forgetSettled], the peer being blocked. Under the peer's lock,
     * which every change to the groups their channel names takes.
     */
    suspend fun forget(client: MlsClient, peerUuid: String) {
        withPeerLock(peerUuid = peerUuid) {
            val channel = directChannelDao.get(peerUuid = peerUuid)

            directChannelDao.forgetSettled(peerUuid = peerUuid)

            listOfNotNull(channel?.mlsGroupId, channel?.previousMlsGroupId, channel?.olderMlsGroupId)
                .forEach { client.deleteGroupQuietly(mlsGroupId = it) }
        }
    }

    /**
     * Whether a key-change alert is to hold back what [peerUuid] sends, their update having been
     * refused in [mlsGroupId], see [message.DirectMessageSync]: only where the channel to them holds
     * that group or may come to, see [DirectChannelDao.mayHold], the alert shown once it holds it.
     * Any other group is one a deletion that failed left behind, a removal of theirs as a contact,
     * say, or that of a request crossing theirs, kept as its row went, see
     * [database.data.local.entity.OutgoingContactRequestEntity], which seats them under a key no
     * longer pinned: [client] deletes it now, with an alert naming it, which nothing would ever show
     * or settle.
     * Under the peer's lock, which every change to the groups their channel names takes.
     */
    suspend fun keepAlertGroup(client: MlsClient, peerUuid: String, mlsGroupId: ByteArray): Boolean =
        withPeerLock(peerUuid = peerUuid) {
            if (directChannelDao.mayHold(peerUuid = peerUuid, mlsGroupId = mlsGroupId)) return@withPeerLock true

            directChannelDao.deleteKeyAlertIn(peerUuid = peerUuid, mlsGroupId = mlsGroupId)
            client.deleteGroupQuietly(mlsGroupId = mlsGroupId)

            false
        }

    /**
     * Whether this device has any reason to have heard of [peerUuid]: they are a contact,
     * or there is a channel row for them because the two have exchanged something before.
     * A contact request the user sent them is no such reason until they answer it: nothing
     * they send in its group records a channel, see [readIn].
     *
     * What gates acting on a Welcome that arrives unasked. Joining one costs a stored group
     * and pins whatever identity it carries, so it is not done on the say-so of a stranger
     * the server named. A true stranger's first Welcome is dropped; the answer is for this
     * device to build the channel itself, in the direction it controls.
     */
    suspend fun isKnownPeer(peerUuid: String): Boolean =
        directChannelDao.get(peerUuid = peerUuid) != null ||
            contactDao.get(userUuid = peerUuid) != null

    /** Records that one more message carried the channel's pending Welcome. */
    suspend fun noteWelcomeAttached(peerUuid: String) {
        directChannelDao.countWelcomeAttachment(peerUuid = peerUuid)
    }

    /**
     * Records that a message from [peerUuid] was read in [mlsGroupId], which is the only
     * proof this device gets of anything about the other side's state, see [readIn]: sent at
     * [epoch] of it, which they were at then, or their update leading to [epoch], which they may
     * not have applied yet, see [DirectChannelEntity.peerEpoch].
     */
    suspend fun noteReadIn(client: MlsClient, peerUuid: String, mlsGroupId: ByteArray, epoch: Long) =
        withPeerLock(peerUuid = peerUuid) {
            val read = readIn(
                channel = directChannelDao.get(peerUuid = peerUuid),
                mlsGroupId = mlsGroupId,
                isContact = contactDao.get(userUuid = peerUuid) != null,
            )

            when (read) {
                ChannelRead.JOINED -> directChannelDao.markJoined(peerUuid = peerUuid)

                // Unless it went meanwhile: the message was read before this took the lock, and
                // a group recorded since may have pushed this one out and deleted it. Adopted,
                // a group that is gone would be the channel for good.
                ChannelRead.MOVED -> if (client.holdsGroup(mlsGroupId = mlsGroupId)) {
                    adoptLocked(
                        client = client,
                        peerUuid = peerUuid,
                        mlsGroupId = mlsGroupId,
                        leafRenewalDueAt = firstLeafRenewalAfter(now = nowEpochMilliseconds()),
                    )
                }

                ChannelRead.UNCHANGED -> Unit
            }

            directChannelDao.notePeerEpoch(peerUuid = peerUuid, mlsGroupId = mlsGroupId, epoch = epoch)
        }

    /**
     * Whether this device may send [peerUuid] [reply] now, which it then records it does.
     *
     * A reply is a message this device sends a peer because of one they sent it, and they send
     * as many as their own allowance of messages buys, which is as large as the user's: any
     * of them can be a key request, and any can carry a Welcome. Each reply spends the user's
     * own allowance, the one their key shares and requests need, so a peer answered every
     * time could spend it one for one.
     * Every peer gets one budget for all of them instead, see [spendReply]: whatever they
     * send, and however many of the user's expenses name them, at most 25 a day.
     *
     * Claimed before the reply is sent, and kept when the send fails. The server counts a
     * message to an account that is gone, and still hands over what that account sent before
     * it went: given back on a failure, the budget would let a peer queue requests, delete
     * their account, and have every answer counted against the user.
     *
     * Recorded with the channel rather than in memory, which the process a push wakes would lose.
     */
    internal suspend fun claimReply(peerUuid: String, reply: Reply): Boolean =
        withPeerLock(peerUuid = peerUuid) {
            val channel = directChannelDao.get(peerUuid = peerUuid) ?: return@withPeerLock false

            val fullAt = spendReply(
                budgetFullAt = channel.replyBudgetFullAt,
                now = nowEpochMilliseconds(),
                reply = reply,
            ) ?: return@withPeerLock false

            directChannelDao.setReplyBudgetFullAt(peerUuid = peerUuid, fullAt = fullAt)

            true
        }

    /**
     * Records [mlsGroupId], a group [peerUuid] is demonstrably in, as the channel to them:
     * one this device just joined from their Welcome, the one their contact request created,
     * or one they were just read in.
     *
     * The group they are in wins, always: they can certainly read it, while the one this
     * device held they may have lost to a log-out. Keeping ours would mean every later
     * message going somewhere they cannot follow, and them asking again for each one forever.
     *
     * The group it replaces is kept as the previous one rather than deleted, see
     * [DirectChannelEntity.previousMlsGroupId], and the one kept before it as the older one,
     * see [DirectChannelEntity.olderMlsGroupId]: nothing here can tell whether the peer
     * still sends in either. After both sides rebuilt at once one of them is the group they
     * send in, and a Welcome can be older than what they hold by the time it is read. What
     * still arrives in them opens, and the older one is adopted again, see [noteReadIn].
     *
     * The one kept before those goes. Three is all a peer gets to make this device hold:
     * every message they send can carry a Welcome to a new group, and joining each one would
     * otherwise leave it stored until a log-out.
     *
     * The user's leaf in it is due to be renewed a period on, see
     * [DirectChannelEntity.leafRenewalDueAt], or at once when the user joined it from their
     * last-resort key package, [isFromLastResort], which outlives the join.
     */
    suspend fun adopt(client: MlsClient, peerUuid: String, mlsGroupId: ByteArray, isFromLastResort: Boolean) =
        withPeerLock(peerUuid = peerUuid) {
            val now = nowEpochMilliseconds()

            adoptLocked(
                client = client,
                peerUuid = peerUuid,
                mlsGroupId = mlsGroupId,
                leafRenewalDueAt = if (isFromLastResort) now else nextLeafRenewalAfter(now = now),
            )
        }

    private suspend fun adoptLocked(
        client: MlsClient,
        peerUuid: String,
        mlsGroupId: ByteArray,
        leafRenewalDueAt: Long,
    ) {
        val stored = directChannelDao.get(peerUuid = peerUuid)

        if (stored?.mlsGroupId.contentEquals(mlsGroupId)) return

        // They are in it, so nothing has to carry a Welcome, and one held for the group this
        // replaces would not open this one.
        record(
            client = client,
            peerUuid = peerUuid,
            stored = stored,
            mlsGroupId = mlsGroupId,
            pendingWelcome = null,
            leafRenewalDueAt = leafRenewalDueAt,
        )
    }

    /**
     * Records [mlsGroupId] as the channel to [peerUuid], the groups [stored] held moving down
     * behind it, newest first, and deletes the one that falls out of the three kept. The user's
     * leaf in it is next due at [leafRenewalDueAt], see [DirectChannelEntity.leafRenewalDueAt].
     *
     * Only ever under [withPeerLock]: the row is read before and written after, and two
     * writers at once would each drop the other's group from it, leaving one nothing names.
     */
    private suspend fun record(
        client: MlsClient,
        peerUuid: String,
        stored: DirectChannelEntity?,
        mlsGroupId: ByteArray,
        pendingWelcome: ByteArray?,
        leafRenewalDueAt: Long,
    ) {
        val held = listOfNotNull(stored?.mlsGroupId, stored?.previousMlsGroupId, stored?.olderMlsGroupId)
            .filterNot { it.contentEquals(mlsGroupId) }

        directChannelDao.upsert(
            DirectChannelEntity(
                peerUuid = peerUuid,
                mlsGroupId = mlsGroupId,
                previousMlsGroupId = held.getOrNull(0),
                olderMlsGroupId = held.getOrNull(1),
                pendingWelcome = pendingWelcome,
                pendingWelcomeSince = pendingWelcome?.let { nowEpochMilliseconds() },
                replyBudgetFullAt = stored?.replyBudgetFullAt,
                leafRenewalDueAt = leafRenewalDueAt,
            ),
        )

        // Once the row no longer names it: a deletion that fails leaves a group nothing
        // names, never a name for a group that is gone.
        held.drop(2).forEach { client.deleteGroupQuietly(mlsGroupId = it) }
    }

    /**
     * Builds a group with [peerUuid] and records it as the channel to them, the groups
     * [stored] held moving down behind it, see [record].
     */
    private suspend fun build(
        client: MlsClient,
        peerUuid: String,
        stored: DirectChannelEntity?,
    ): Result<DirectChannel, DirectChannelError> {
        val encoded = when (val consumed = keyPackageApi.consumeKeyPackage(userUuid = peerUuid)) {
            is Result.Success -> consumed.data.keyPackage

            is Result.Error -> return Result.Error(
                when (consumed.error) {
                    // They published none, or their account is gone. Neither is reachable,
                    // and the client can do nothing differently about either.
                    NetworkError.NOT_FOUND -> DirectChannelError.Unreachable

                    else -> DirectChannelError.Network(consumed.error)
                },
            )
        }

        val keyPackage = runCatching { Base64.Default.decode(encoded) }.getOrNull()
            ?: return Result.Error(DirectChannelError.Unreachable)

        val creation = try {
            client.createGroupWith(
                invitee = InviteeKeyPackage(userUuid = peerUuid, keyPackage = keyPackage),
            )
        } catch (exception: MlsException) {
            return Result.Error(
                when {
                    exception is MlsException.IdentityKeyMismatch -> DirectChannelError.IdentityChanged
                    exception.isRetryable() -> DirectChannelError.Storage
                    else -> DirectChannelError.Unreachable
                },
            )
        }

        record(
            client = client,
            peerUuid = peerUuid,
            stored = stored,
            mlsGroupId = creation.mlsGroupId,
            pendingWelcome = creation.welcome,
            leafRenewalDueAt = nextLeafRenewalAfter(now = nowEpochMilliseconds()),
        )

        return Result.Success(DirectChannel(mlsGroupId = creation.mlsGroupId, welcome = creation.welcome))
    }
}

/** A group to reach a peer through, and the Welcome to attach until they are in it. */
class DirectChannel(
    val mlsGroupId: ByteArray,

    /** Null once the peer has been seen in the group, see [DirectChannelRepository]. */
    val welcome: ByteArray?,
)

/**
 * Whether this channel's Welcome has been carried often enough, or long enough, to stop
 * waiting for an answer and build a new group, see [DirectChannelRepository.ensureChannel].
 *
 * Both bounds are needed: a device that sends nothing would never reach the count, and one
 * that sends constantly would reach it before a peer on holiday ever opened the app.
 */
private fun DirectChannelEntity.isWelcomeSpent(): Boolean {
    if (pendingWelcome == null) return false

    if (welcomeAttachCount >= MAX_WELCOME_ATTACHMENTS) return true

    val since = pendingWelcomeSince ?: return false

    return nowEpochMilliseconds() - since >= WELCOME_LIFETIME_MILLISECONDS
}

/** How many messages may carry a Welcome before the channel gets a new group. */
private const val MAX_WELCOME_ATTACHMENTS = 20

/** How long a Welcome may go unanswered before the channel gets a new group. */
private const val WELCOME_LIFETIME_MILLISECONDS = 7L * 24 * 60 * 60 * 1000

/** What one message from a peer makes of the channel to them, see [readIn]. */
internal enum class ChannelRead {
    /** The peer is in the channel's group, so nothing has to carry its Welcome any more. */
    JOINED,

    /** The group the message was read in becomes the channel, if this device still holds it. */
    MOVED,

    UNCHANGED,
}

/**
 * What a message from the peer of [channel], read in [mlsGroupId], makes of it, see
 * [DirectChannelRepository.noteReadIn]. [isContact] is whether that peer is a contact.
 *
 * Read in the channel's group, it says the peer joined it, and the Welcome has done its work.
 * Read in the group it replaced, it says nothing new: that group is kept precisely so what
 * the peer sends there still opens, see [DirectChannelEntity.previousMlsGroupId]. Read in the
 * oldest it keeps, about to be pushed out, it says the peer still sends there, and that group
 * becomes the channel again, see [DirectChannelRepository.adopt].
 *
 * Read in a group the channel does not name, one a contact request created for instance, the
 * user's to them or theirs to the user, the peer is in a group this device holds for some
 * other reason. From a contact, it becomes the channel: two requests crossed, say, and each
 * side adopted a different one, see
 * [OutgoingContactRequestEntity][database.data.local.entity.OutgoingContactRequestEntity].
 *
 * From anybody else it stays what it was, whatever they send in it. Whoever the user sent a
 * request to is pinned from the moment it goes out, answered or not, so what they send in its
 * group is read: made the channel, the group would make them somebody this device knows,
 * whose next Welcome it joins. The one the user's request created becomes the channel with
 * their answer, see `ContactRequestRepository.receiveAnswer`, and one of theirs with the
 * user's acceptance, never before.
 */
internal fun readIn(channel: DirectChannelEntity?, mlsGroupId: ByteArray, isContact: Boolean): ChannelRead =
    when {
        channel?.mlsGroupId.contentEquals(mlsGroupId) -> ChannelRead.JOINED

        channel?.previousMlsGroupId.contentEquals(mlsGroupId) -> ChannelRead.UNCHANGED

        channel?.olderMlsGroupId.contentEquals(mlsGroupId) || isContact -> ChannelRead.MOVED

        else -> ChannelRead.UNCHANGED
    }

/** What a peer can make this device send them by sending it something, see [DirectChannelRepository.claimReply]. */
internal enum class Reply {
    /** The keys to expenses of the user's own, to somebody they name who asked for them. */
    EXPENSE_KEYS,

    /**
     * The key to the user's own profile, to a contact who asked for it, the one they hold no
     * longer opening its latest version, see [ProfileKeyPull][contact.ProfileKeyPull]. Like
     * the keys to expenses, what the asker cannot do without: withheld, they read the profile
     * as it stood when their key was replaced, or nothing of it at all when their key opens no
     * version, pruned since or never stored, until they ask again, on their own backoff.
     */
    PROFILE_KEY,

    /**
     * Word that this device joined a group of theirs, see [ChannelJoined]. Withheld, the peer
     * goes on attaching their Welcome until anything else from this device is read, and at
     * worst builds a new group from another of the user's key packages: none of which spends
     * the user's allowance, so it never takes the last of the budget from an answer.
     */
    CHANNEL_JOINED,
}

/**
 * Spends one of a peer's replies, returning when their budget will be whole again, or null
 * when [reply] cannot go out now, see [spendMessageBudget]: two replies at once and one more
 * an hour after that.
 *
 * Keys go out while at most one reply is outstanding, the user's profile key as the keys to
 * expenses: an answer lost on the way is answered again at the asker's next try if it is still
 * the only one, see `OneTimeExpenseSync.requestMissingKeys` and
 * `ProfileKeyPull.requestMissingKeys`, and whatever came before, an hour after the last reply at
 * the latest. A [Reply.CHANNEL_JOINED] goes out only while none is. That drops the
 * one an answer made needless after a log-out: the asker rebuilt the channel to ask, so the
 * answer goes in the group just joined, and being read there is all a [ChannelJoined] is for.
 */
internal fun spendReply(budgetFullAt: Long?, now: Long, reply: Reply): Long? =
    spendMessageBudget(
        budgetFullAt = budgetFullAt,
        now = now,
        onlyWhenWhole = reply == Reply.CHANNEL_JOINED,
    )
