package channel

import database.data.local.dao.BlockedUserDao
import database.data.local.dao.DirectChannelDao
import database.data.local.dao.IdentityConflictDao
import database.data.local.entity.DirectChannelEntity
import database.data.local.entity.PendingChannelUpdateEntity
import database.data.remote.ChannelCommitAnswer
import database.data.remote.MessageLimitScope
import group.LEAF_RENEWAL_BACKOFF
import group.LEAF_RENEWAL_PERIOD
import group.firstLeafRenewalAfter
import group.nextLeafRenewalAfter
import message.DirectMessageSender
import message.DirectMessageSync
import message.DirectMessageSyncError
import message.ResendScheduler
import mls.MlsIdentityError
import mls.MlsIdentityRepository
import mls.applyChannelUpdateIn
import mls.channelUpdateIn
import mls.discardPendingCommitIn
import mls.hasPendingCommitIn
import mls.isRetryable
import mls.withPeerLock
import uniffi.lib_duckcount.MlsClient
import uniffi.lidory_crypto_core.MlsException
import util.NetworkError
import util.Result
import util.nowEpochMilliseconds
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** How long an update the server did not answer waits before it is sent again, in seconds. */
private const val UNANSWERED_UPDATE_RESEND_SECONDS = 60L

/** How long an update waits before it is sent again once a first resend of it was answered a plain `404`. */
private val NOT_FOUND_RESEND_FIRST_WAIT: Duration = 10.minutes

/**
 * How long an update waits before it is sent again once a resend of it was answered a plain `404`,
 * which says nothing of an earlier send whose answer was lost, see [ChannelCommitAnswer.Refused],
 * when [notFoundResends] resends were answered so before: doubled with each, from
 * [NOT_FOUND_RESEND_FIRST_WAIT] up to a day, see [LEAF_RENEWAL_BACKOFF], so that a `404` that keeps
 * coming has it sent once a day at most, and one that passed holds its peer back no longer than
 * needed.
 */
internal fun notFoundResendWait(notFoundResends: Int): Duration =
    (NOT_FOUND_RESEND_FIRST_WAIT * (1 shl notFoundResends.coerceIn(0, 10))).coerceAtMost(LEAF_RENEWAL_BACKOFF)

/**
 * How many epochs past the latest one the peer was read at, see [DirectChannelEntity.peerEpoch],
 * the user's updates may take a channel. The peer goes on sending in the epoch they are at until
 * they read the next update, and the library keeps the three epochs before the one a group is in.
 * Read off an update of theirs, that epoch is the one their Commit leads to, which they may not
 * have applied yet, its answer lost, sending meanwhile in the epoch before: the user is then three
 * epochs past where they send, exactly what the library keeps, with none to spare. Never to be
 * raised.
 */
internal const val MAX_EPOCHS_AHEAD_OF_PEER = 2

/**
 * Renews the user's own leaf in the channels this device holds, see
 * [DirectChannelEntity.leafRenewalDueAt], with an update of theirs sent to the peer as a direct
 * message, see [DirectMessageSender.sendUpdate], which the peer's device takes as it reads the
 * channel, see [mls.readChannelMessage].
 *
 * Only a Commit of the user's own replaces their leaf key, the peer's sealing path secrets to keys
 * the user already holds, so a copy of this device's state reads a channel up to the user's next
 * update the server stores. One is due a period after the last, give or take, see
 * [LEAF_RENEWAL_PERIOD], and at once in a channel joined from the user's last-resort key package,
 * which outlives the join.
 *
 * The server keeps one Commit for each channel and epoch, see [ChannelCommitAnswer], so two updates
 * the peers build at once compete as Commits in a group do, the first stored winning:
 * - stored, the update is applied, and the next one due a period on;
 * - refused for its epoch, the peer's update having taken it, it is discarded, and the peer's is
 *   read, see [DirectMessageSync], before the update is made once more over it;
 * - refused for the limit, or before anything was stored, it is discarded, and due again once the
 *   limit lifts, or a day on, see [LEAF_RENEWAL_BACKOFF];
 * - refused by a server that takes no Commit to a channel yet, see [ChannelCommitAnswer.Closed], it
 *   is discarded, and no update is made in any channel until a day on, every renewal due sooner
 *   pushed back to then, see [deferRenewals], so that one sync a day asks, whatever the number of
 *   channels;
 * - unanswered, it is kept, see [PendingChannelUpdateEntity], and sent again, byte for byte, until
 *   the server says: it answers a resend of the very Commit it stored as it answered the first.
 *   Nothing its peer sent is read meanwhile, see [ChannelUpdatePass.held]: once they took it, they
 *   send in an epoch this device has not reached. A resend answered a plain `404`, which anything
 *   on the way can answer, says nothing of the send before: it is kept alike, and waits longer each
 *   time before it is sent again, see [notFoundResendWait].
 *
 * Only once what the peer sent is read, see [DirectMessageSync], so that the update is not built in
 * an epoch the peer left, and only in a channel the peer has been seen in: not one whose Welcome
 * still rides along, which is for an epoch the update would end, nor one the user's updates took
 * [MAX_EPOCHS_AHEAD_OF_PEER] epochs past the latest the peer was read at, see
 * [DirectChannelEntity.peerEpoch], which waits for them to be read again. Nor in a channel to a peer
 * the user blocked, or whose identity is in conflict, whose messages are never read.
 *
 * [client] is [MlsIdentityRepository.client], [isBlocked] is [IdentityConflictDao.isBlocked] or
 * [BlockedUserDao.isBlocked], and [sendUpdate] is [DirectMessageSender.sendUpdate], or what a test
 * stands in for any of them.
 */
class ChannelLeafRenewal internal constructor(
    private val directChannelDao: DirectChannelDao,
    private val client: suspend () -> Result<MlsClient, MlsIdentityError>,
    private val isBlocked: suspend (peerUuid: String) -> Boolean,
    private val sendUpdate: suspend (
        recipientUserUuid: String,
        mlsGroupId: ByteArray,
        commit: ByteArray,
    ) -> ChannelCommitAnswer,
    private val resendScheduler: ResendScheduler,
    private val now: () -> Long,
) {
    constructor(
        directChannelDao: DirectChannelDao,
        identityConflictDao: IdentityConflictDao,
        blockedUserDao: BlockedUserDao,
        mlsIdentityRepository: MlsIdentityRepository,
        directMessageSender: DirectMessageSender,
        resendScheduler: ResendScheduler,
    ) : this(
        directChannelDao = directChannelDao,
        client = mlsIdentityRepository::client,
        isBlocked = { peerUuid -> identityConflictDao.isBlocked(peerUuid) || blockedUserDao.isBlocked(peerUuid) },
        sendUpdate = directMessageSender::sendUpdate,
        resendScheduler = resendScheduler,
        now = ::nowEpochMilliseconds,
    )

    /**
     * Sends again every update of the user's the server was not heard to store, see
     * [PendingChannelUpdateEntity], and acts on what it answers, see [ChannelLeafRenewal]: first in a
     * pass, as what it answers decides whether what the peer sent can be read.
     *
     * One no longer pending in its group, or whose group is gone, is dropped unsent: applied or
     * discarded already, by a process that stopped before dropping it, or deleted with its channel.
     * One whose resend was answered a plain `404` is not sent before its wait is over, see
     * [PendingChannelUpdateEntity.resendAt], its peer held, and the sync booked for then; a wait
     * left longer than any it is given, see [notFoundResendWait], is a clock set back, and counts
     * as over. Over what the user may send everybody, the others are left unsent, and their peers
     * held, until the limit lifts. A server that takes no Commit to a channel yet still answers the
     * resend of one it stored before as stored, so each of the others is still sent.
     */
    internal suspend fun resendPending(): ChannelUpdatePass {
        val now = now()
        val pending = directChannelDao.getPendingUpdates()

        if (pending.isEmpty()) return ChannelUpdatePass()

        val pass = PassBuilder()

        val client = when (val opened = client()) {
            is Result.Success -> opened.data

            is Result.Error -> {
                val error = DirectMessageSyncError.Identity(opened.error)

                pending.forEach { pass.hold(peerUuid = it.peerUuid, error = error) }

                return pass.build()
            }
        }

        for ((index, update) in pending.withIndex()) {
            val isPending = try {
                client.hasPendingCommitIn(mlsGroupId = update.mlsGroupId)
            } catch (_: MlsException) {
                pass.hold(peerUuid = update.peerUuid, error = DirectMessageSyncError.Storage)

                continue
            }

            if (isPending != true) {
                directChannelDao.deletePendingUpdate(peerUuid = update.peerUuid)

                continue
            }

            val resendAt = update.resendAt

            if (resendAt != null && resendAt - now in 1..LEAF_RENEWAL_BACKOFF.inWholeMilliseconds) {
                pass.held += update.peerUuid

                resendScheduler.resendAfter(seconds = (resendAt - now + 999) / 1000)

                continue
            }

            val answer = sendUpdate(update.peerUuid, update.mlsGroupId, update.commitMessage)

            val sendable = settle(
                client = client,
                update = update,
                answer = answer,
                isRetry = false,
                isResend = true,
                pass = pass,
            )

            if (sendable == Sendable.NOTHING) {
                pending.drop(index + 1).forEach { pass.held += it.peerUuid }

                break
            }
        }

        return pass.build()
    }

    /**
     * Renews the user's leaf in every channel where it is due, see [ChannelLeafRenewal], but for
     * the peers in [skipped], whose messages were not all read, and acts on what the server answers.
     * [retrying] names the peers whose update was refused for its epoch earlier in the pass, the
     * only ones renewed then, once their update was read: refused so again, theirs is left for a
     * day, the channel being past what this device can follow.
     *
     * Over what the user may send everybody, or refused by a server that takes no Commit to a channel
     * yet, see [ChannelCommitAnswer.Closed], no other channel is renewed in the pass.
     *
     * A channel held before this device kept track is given a moment within a period, see
     * [firstLeafRenewalAfter], so that no sync renews every channel at once. The next sync is booked
     * for the soonest renewal due later in a channel the peer was read in, see [ResendScheduler], so
     * that a device nothing else wakes renews on time all the same.
     */
    internal suspend fun renewDue(skipped: Set<String>, retrying: Set<String>?): ChannelUpdatePass {
        val now = now()
        val pass = PassBuilder()
        var opened: MlsClient? = null

        for (channel in directChannelDao.getHeld()) {
            if (retrying != null && channel.peerUuid !in retrying) continue

            val mlsGroupId = channel.mlsGroupId ?: continue
            val dueAt = channel.leafRenewalDueAt

            if (dueAt == null) {
                directChannelDao.setLeafRenewalDueAt(
                    peerUuid = channel.peerUuid,
                    mlsGroupId = mlsGroupId,
                    dueAt = firstLeafRenewalAfter(now = now),
                )

                continue
            }

            if (dueAt > now || channel.pendingWelcome != null || channel.peerUuid in skipped) continue

            if (isBlocked(channel.peerUuid)) continue

            val client = opened ?: when (val opening = client()) {
                is Result.Success -> opening.data.also { opened = it }

                is Result.Error -> {
                    pass.fail(error = DirectMessageSyncError.Identity(opening.error))

                    break
                }
            }

            val update = build(client = client, peerUuid = channel.peerUuid, pass = pass) ?: continue

            val answer = sendUpdate(update.peerUuid, update.mlsGroupId, update.commitMessage)

            val sendable = settle(
                client = client,
                update = update,
                answer = answer,
                isRetry = retrying != null,
                isResend = false,
                pass = pass,
            )

            if (sendable != Sendable.ANY) break
        }

        directChannelDao.getHeld()
            .filter { it.pendingWelcome == null }
            .mapNotNull { it.leafRenewalDueAt }
            .filter { it > now }
            .minOrNull()
            ?.let { soonest -> resendScheduler.resendAfter(seconds = (soonest - now + 999) / 1000) }

        return pass.build()
    }

    /**
     * Builds the user's update in the channel to [peerUuid], records it, see
     * [PendingChannelUpdateEntity], and returns it, or null when there is none to send: the channel
     * changed since it was read, an update waits already, or the user's updates took it as far past
     * the peer as they may go, see [MAX_EPOCHS_AHEAD_OF_PEER]. Under [withPeerLock], which every
     * write of the channel takes.
     *
     * One the library refuses to build waits for a day, see [LEAF_RENEWAL_BACKOFF], or for the next
     * pass when the user's storage failed, which goes to [pass].
     */
    private suspend fun build(client: MlsClient, peerUuid: String, pass: PassBuilder): PendingChannelUpdateEntity? =
        withPeerLock(peerUuid = peerUuid) {
            val channel = directChannelDao.get(peerUuid = peerUuid) ?: return@withPeerLock null
            val mlsGroupId = channel.mlsGroupId ?: return@withPeerLock null

            if (channel.pendingWelcome != null || directChannelDao.getPendingUpdate(peerUuid = peerUuid) != null) {
                return@withPeerLock null
            }

            val built = try {
                client.channelUpdateIn(
                    mlsGroupId = mlsGroupId,
                    latestEpoch = channel.peerEpoch?.let { it + MAX_EPOCHS_AHEAD_OF_PEER - 1 },
                )
            } catch (exception: MlsException) {
                if (exception.isRetryable()) {
                    pass.fail(error = DirectMessageSyncError.Storage)
                } else {
                    directChannelDao.setLeafRenewalDueAt(
                        peerUuid = peerUuid,
                        mlsGroupId = mlsGroupId,
                        dueAt = now() + LEAF_RENEWAL_BACKOFF.inWholeMilliseconds,
                    )
                }

                return@withPeerLock null
            } ?: return@withPeerLock null

            PendingChannelUpdateEntity(
                peerUuid = peerUuid,
                mlsGroupId = mlsGroupId,
                commitMessage = built.commit,
                commitEpoch = built.epoch,
            ).also { directChannelDao.insertPendingUpdate(update = it) }
        }

    /**
     * Acts on what the server answered [update], see [ChannelLeafRenewal], noting in [pass] what
     * the pass is to make of it, and says what the pass may still send, see [Sendable]. [isRetry] is
     * whether it was made once more over the peer's update earlier in the pass, see [renewDue], and
     * [isResend] whether it went out before, its answer lost, see [resendPending].
     *
     * A plain `404`, a peer the server knows nothing of or anything on the way, drops an update as it
     * first goes out for a day, and is not for the sync to report. The same `404` to a resend says
     * nothing of the send before, which the server may have stored and the peer taken: the update is
     * kept, its peer held, and it waits before it is sent again, see [notFoundResendWait], which the
     * sync is booked for, the `404` reported.
     *
     * The user's storage failing as the Commit is applied or discarded keeps it, as unanswered: the
     * server answers it alike when it is sent again.
     */
    private suspend fun settle(
        client: MlsClient,
        update: PendingChannelUpdateEntity,
        answer: ChannelCommitAnswer,
        isRetry: Boolean,
        isResend: Boolean,
        pass: PassBuilder,
    ): Sendable {
        val peerUuid = update.peerUuid

        when (answer) {
            ChannelCommitAnswer.Stored -> {
                try {
                    client.applyChannelUpdateIn(mlsGroupId = update.mlsGroupId)
                } catch (exception: MlsException) {
                    if (exception.isRetryable()) {
                        pass.hold(peerUuid = peerUuid, error = DirectMessageSyncError.Storage)
                    } else {
                        // The group gone, or nothing pending in it any more: nothing left to apply.
                        directChannelDao.deletePendingUpdate(peerUuid = peerUuid)
                    }

                    return Sendable.ANY
                }

                directChannelDao.takeAppliedUpdate(update = update, dueAt = nextLeafRenewalAfter(now = now()))
            }

            ChannelCommitAnswer.Taken -> {
                if (!discard(client = client, update = update, pass = pass)) return Sendable.ANY

                directChannelDao.dropUpdate(update = update, dueAt = if (isRetry) backedOff() else null)

                pass.outdated += peerUuid
            }

            is ChannelCommitAnswer.RateLimited -> {
                if (!discard(client = client, update = update, pass = pass)) return Sendable.ANY

                directChannelDao.dropUpdate(update = update, dueAt = now() + answer.retryAfterSeconds * 1000)

                resendScheduler.resendAfter(seconds = answer.retryAfterSeconds)

                if (answer.scope == MessageLimitScope.SENDER) return Sendable.NOTHING
            }

            ChannelCommitAnswer.RecipientDeleted -> {
                if (!discard(client = client, update = update, pass = pass)) return Sendable.ANY

                directChannelDao.dropUpdate(update = update, dueAt = backedOff())
            }

            ChannelCommitAnswer.Closed -> {
                if (!discard(client = client, update = update, pass = pass)) return Sendable.ANY

                val until = backedOff()

                directChannelDao.dropUpdate(update = update, dueAt = until)

                deferRenewals(until = until)

                return Sendable.RESENDS
            }

            is ChannelCommitAnswer.Refused -> {
                val isNotFound = answer.error == NetworkError.NOT_FOUND

                if (isNotFound && isResend) {
                    val wait = notFoundResendWait(notFoundResends = update.notFoundResends)

                    directChannelDao.holdPendingUpdate(
                        peerUuid = peerUuid,
                        resendAt = now() + wait.inWholeMilliseconds,
                        notFoundResends = update.notFoundResends + 1,
                    )

                    pass.hold(peerUuid = peerUuid, error = DirectMessageSyncError.Network(answer.error))

                    resendScheduler.resendAfter(seconds = wait.inWholeSeconds)

                    return Sendable.ANY
                }

                if (!discard(client = client, update = update, pass = pass)) return Sendable.ANY

                directChannelDao.dropUpdate(update = update, dueAt = backedOff())

                if (!isNotFound) pass.fail(error = DirectMessageSyncError.Network(answer.error))
            }

            is ChannelCommitAnswer.Failed -> {
                pass.hold(peerUuid = peerUuid, error = DirectMessageSyncError.Network(answer.error))

                resendScheduler.resendAfter(seconds = UNANSWERED_UPDATE_RESEND_SECONDS)
            }
        }

        return Sendable.ANY
    }

    /**
     * Pushes the renewal of the user's leaf in every channel holding a group back to [until],
     * wherever it is due sooner, see [ChannelCommitAnswer.Closed]: a server that takes no Commit to a
     * channel yet answers each the same, and one sync then asks for them all. One with no due time
     * yet is given its first, see [firstLeafRenewalAfter], no sooner than that.
     */
    private suspend fun deferRenewals(until: Long) {
        for (channel in directChannelDao.getHeld()) {
            val mlsGroupId = channel.mlsGroupId ?: continue
            val dueAt = channel.leafRenewalDueAt

            val deferred = when {
                dueAt == null -> maxOf(firstLeafRenewalAfter(now = now()), until)
                dueAt < until -> until
                else -> continue
            }

            directChannelDao.setLeafRenewalDueAt(peerUuid = channel.peerUuid, mlsGroupId = mlsGroupId, dueAt = deferred)
        }
    }

    /**
     * Discards [update], which the server did not store, from its group, and says whether that went
     * through: not when the user's storage failed, which keeps it, see [settle].
     */
    private suspend fun discard(client: MlsClient, update: PendingChannelUpdateEntity, pass: PassBuilder): Boolean =
        try {
            client.discardPendingCommitIn(mlsGroupId = update.mlsGroupId)

            true
        } catch (exception: MlsException) {
            // The group gone, or nothing pending in it any more: nothing left to discard.
            if (!exception.isRetryable()) return true

            pass.hold(peerUuid = update.peerUuid, error = DirectMessageSyncError.Storage)

            false
        }

    /** When an update refused, or one the library would not build, is due again. */
    private fun backedOff(): Long = now() + LEAF_RENEWAL_BACKOFF.inWholeMilliseconds
}

/** What a pass may still send once the server answered an update, see [ChannelLeafRenewal]. */
private enum class Sendable {
    /** Anything. */
    ANY,

    /** Nothing: over what the user may send everybody, see [MessageLimitScope.SENDER]. */
    NOTHING,

    /**
     * Only updates sent before, which the server answers as stored if it stored them, see
     * [ChannelCommitAnswer.Stored]: it takes no new Commit to a channel yet, see
     * [ChannelCommitAnswer.Closed].
     */
    RESENDS,
}

/** What renewing the user's leaf in their channels came to in a pass, see [ChannelLeafRenewal]. */
internal class ChannelUpdatePass(
    /**
     * The peers an update of the user's is pending to, unanswered, its resend answered a plain `404`
     * included, or whose storing this device could not act on: nothing they sent is read until it
     * is settled, see [DirectMessageSync].
     */
    val held: Set<String> = emptySet(),

    /**
     * The peers whose update took the epoch the user's was for first: theirs is read, and the
     * user's made once more over it, see [ChannelLeafRenewal.renewDue].
     */
    val outdated: Set<String> = emptySet(),

    /** The first thing that kept the renewal from doing all it had to, or null when nothing did. */
    val failure: DirectMessageSyncError? = null,
)

/** Gathers a [ChannelUpdatePass] as it goes. */
private class PassBuilder {
    val held = mutableSetOf<String>()
    val outdated = mutableSetOf<String>()
    private var failure: DirectMessageSyncError? = null

    /** Notes [peerUuid] in [held], for [error]. */
    fun hold(peerUuid: String, error: DirectMessageSyncError) {
        held += peerUuid
        fail(error = error)
    }

    /** Notes [error], unless one came first. */
    fun fail(error: DirectMessageSyncError) {
        failure = failure ?: error
    }

    fun build() = ChannelUpdatePass(held = held.toSet(), outdated = outdated.toSet(), failure = failure)
}
