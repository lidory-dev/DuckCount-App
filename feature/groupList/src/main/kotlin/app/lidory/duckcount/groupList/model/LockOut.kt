package app.lidory.duckcount.groupList.model

/**
 * The user's key changed since a phone of theirs was last in the group, so this one cannot rejoin
 * it, and nothing is written in it: its creator, [creatorName], or null while this device has yet
 * to read their name, lets them in again once they left it. [isCreator] when the user created it,
 * whom nobody can let in again.
 */
data class LockOut(val creatorName: String?, val isCreator: Boolean)
