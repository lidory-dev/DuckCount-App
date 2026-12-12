package group

import database.data.local.entity.RejoinConfirmationEntity

/**
 * Who may confirm a group this device rejoined after a log-out, see [RejoinConfirmationEntity]: the
 * members whose word tells the group is the one they are in, and not one made up under its UUID.
 *
 * The library takes a rejoin from a GroupInfo signed by anybody this device trusts, and any of them,
 * helped by the server, could have made one up: a member removed since, who kept the state they had,
 * or a contact the server lists as a member. Whoever made it is in it alone, and signs as nobody but
 * themselves. So the group is confirmed by the first Commit changing its members, or application
 * message, read in it from somebody who is not who signed the GroupInfo, [signerUuid], and whom this
 * device trusted before the rejoin: a member its tree holds whom [recorded], the members this device
 * or the vault recorded of the group before the log-out, or [pinned] names, and [removed] does not.
 *
 * The signer confirms it too when they are its creator, [creatorUuid], as this device recorded them,
 * who is in the group for as long as it exists and so reads whatever is written in it anyway, or the
 * one member besides the user [treeMembers] holds, whom nobody else could confirm it for. Either only
 * when [recorded] names them, or they are the creator and [pinned] does: a contact the server lists
 * as the one other member of a group they were never in confirms nothing.
 *
 * Every member's device answers a rejoin as it reads it, posting the key to its user's profile anew,
 * see [GroupSync], so a group waits only until one of them is about.
 */
internal fun confirmersOf(
    treeMembers: Set<String>,
    signerUuid: String,
    recorded: Set<String>,
    pinned: Set<String>,
    removed: Set<String>,
    creatorUuid: String?,
): Set<String> {
    val trusted = treeMembers.filter { (it in recorded || it in pinned) && it !in removed }.toSet()
    val others = trusted - signerUuid

    val isSignerVouched = signerUuid in recorded || (signerUuid == creatorUuid && signerUuid in pinned)
    val isSignerConfirming = signerUuid in trusted && isSignerVouched &&
        (signerUuid == creatorUuid || treeMembers == setOf(signerUuid))

    return if (isSignerConfirming) others + signerUuid else others
}

/** The confirmers of [groupUuid] as [RejoinConfirmationEntity] holds them. */
internal fun rejoinConfirmationOf(groupUuid: String, confirmerUuids: Set<String>) =
    RejoinConfirmationEntity(groupUuid = groupUuid, confirmerUuids = confirmerUuids.sorted().joinToString(","))

/** Whether hearing from [senderUuids] confirms the group, see [confirmersOf]. */
internal fun RejoinConfirmationEntity.isConfirmedBy(senderUuids: Set<String>): Boolean =
    confirmerUuids.split(",").any { it.isNotEmpty() && it in senderUuids }
