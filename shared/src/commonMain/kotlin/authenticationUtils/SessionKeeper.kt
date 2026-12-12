package authenticationUtils

/**
 * Something this device keeps of a session past its end, written by `DuckCountClient.endSession`
 * before it empties the database: what the user's next log-in on this device needs from the session
 * that came before it, and the server must not be the one to hand back.
 *
 * Kept per user, so that whoever signs in next on this device finds nothing of it but their own.
 */
interface SessionKeeper {

    /**
     * Writes it, as far as it can: a device locked, or a store failing, loses it, and the next
     * log-in goes without. Never throws.
     */
    suspend fun keep()

    /** Forgets whatever it kept for the user [userUuid], whose account is gone. Never throws. */
    fun forget(userUuid: String)
}
