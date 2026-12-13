package message

/**
 * Sends again, once the server's limit on messages lets it, whatever a pass left unsent for it.
 *
 * A pass that hands out keys or asks for them sends one message per person, and a refusal for
 * the limit leaves what it did not send where it was: still owed, still due, see
 * [DirectSendError.RateLimited]. Nothing else brings the pass back soon. It runs again with the
 * next expense written, the next time the list is opened, or at a push this device receives,
 * which may all be hours away, and among what waits is the key a beneficiary cannot open the
 * expense without, whose message is what would have woken them. So every refusal books the
 * passes again for the moment its limit reopens: the limit delays a message, and drops none.
 *
 * Booked for the soonest moment asked for. One that comes too early costs a refusal, which books
 * it again for when that one reopens; one that comes too late holds back whatever could have
 * gone out meanwhile.
 *
 * A group creation the server has not taken books it too, refused for the limit on creations or
 * not answered at all, and before it first goes out, see `group.GroupCreationSender`: nothing else
 * would send it again before the next sync either. So does a group's leave the server did not
 * answer, see `group.GroupSync`, and a member's departure from a group too recent for a member who
 * is not its creator to remove them yet, for the moment it no longer is, see
 * `group.DEPARTED_GRACE`: the sync this runs is the one that removes them. And so does the next
 * renewal of the user's leaf in their groups and channels, see `group.GroupSync.renewLeaves` and
 * `channel.ChannelLeafRenewal`, for a device nothing else wakes in the meantime, an update of
 * theirs to a channel the server did not answer, or whose resend was answered a plain `404`, for
 * when it is sent again, and, at once, the climb of a group its owner's replacement took back to
 * fewer generations than it had, see `group.GroupDto.catchUpEpoch`, and the read of a group whose
 * key-change alert the user confirmed or finished with no key to read, see
 * `group.GroupKeyAlerts.confirm` and `group.GroupKeyAlerts.finish`.
 *
 * Bound on Android, which runs the sync a push starts, see `PushWork.enqueueResend` in
 * `:composeApp`; on iOS, where a push wakes the app only when iOS lets it, to a timer running the
 * foreground sync while the app runs, see `sync.ForegroundResendScheduler` in its `iosMain`.
 */
interface ResendScheduler {

    /**
     * Runs every pass that sends messages again in [seconds], unless they are booked to run
     * sooner already.
     */
    suspend fun resendAfter(seconds: Long)
}
