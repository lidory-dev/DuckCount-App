package group

import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

/**
 * How long the user's leaf in a group or a channel goes unrenewed, see [GroupSync.renewLeaves] and
 * [channel.ChannelLeafRenewal]: an update of theirs is due this long after their last Commit the
 * server took there, give or take [LEAF_RENEWAL_JITTER]. Only a member's own Commits replace their
 * leaf key, so a copy of this device's state reads every epoch until one of theirs is taken.
 */
internal val LEAF_RENEWAL_PERIOD: Duration = 7.days

/**
 * How far each renewal is drawn from [LEAF_RENEWAL_PERIOD], either way, per group or channel and per
 * device: the groups a log-in rejoined at once, and members of one group, or the two of a channel,
 * who joined it together, renew apart, rather than all at once against the server's limit, or for
 * the same epoch.
 */
internal val LEAF_RENEWAL_JITTER: Duration = 1.days

/**
 * How long a renewal waits once the server or the library refused it, and every renewal once the
 * server said it takes no update yet: a group's answered `404` as it first went out, see
 * [GroupApi.selfUpdate], or a channel's answered the `404` of
 * [database.data.remote.ChannelCommitAnswer.Closed]. One sync a day asks then, whatever the number
 * of groups or channels. A catch-up waits less, see [CATCH_UP_NOT_FOUND_HOLD].
 */
internal val LEAF_RENEWAL_BACKOFF: Duration = 1.days

/**
 * How many updates the owner's device sends in one group in one sync to bring it back to the
 * generation its replacement took it down from, see [GroupDto.catchUpEpoch]: the next sync, booked
 * at once, sends the rest, so that one sync never runs long, nor for good on a server that keeps
 * listing more.
 */
internal const val MAX_CATCH_UP_UPDATES = 10

/**
 * How long a catch-up waits once an update of it was answered `404` as it first went out, see
 * [GroupSync.catchUp]: a server that lists a generation to climb back to takes updates, and its
 * owner is a member, so that is the proxy in front of it as it is redeployed. Up to the sync the
 * sender booked before sending it, see [GroupMembershipSender.bookResend].
 */
internal val CATCH_UP_NOT_FOUND_HOLD: Duration = 1.minutes

/**
 * When the user's leaf in a group or a channel is next due once a Commit of theirs the server took
 * there renewed it at [now], in milliseconds since the epoch: [LEAF_RENEWAL_PERIOD] on, give or take
 * [LEAF_RENEWAL_JITTER], drawn from [random].
 */
internal fun nextLeafRenewalAfter(now: Long, random: Random = Random.Default): Long {
    val jitter = LEAF_RENEWAL_JITTER.inWholeMilliseconds

    return now + LEAF_RENEWAL_PERIOD.inWholeMilliseconds + random.nextLong(from = -jitter, until = jitter + 1)
}

/**
 * When the user's leaf in a group or a channel this device held before it kept track of renewals is
 * first due, seen at [now]: at a moment drawn from [random] within [LEAF_RENEWAL_PERIOD], so that the
 * first sync of a build that renews leaves does not renew every group at once.
 */
internal fun firstLeafRenewalAfter(now: Long, random: Random = Random.Default): Long =
    now + random.nextLong(until = LEAF_RENEWAL_PERIOD.inWholeMilliseconds)
