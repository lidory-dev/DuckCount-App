package app.lidory.duckcount.groupList.callBacks

import app.lidory.duckcount.android.ui.composable.KeyChangeCheck
import app.lidory.duckcount.android.ui.composable.KeyChangeOutcome
import app.lidory.duckcount.groupList.model.KeyAlert
import kotlinx.coroutines.flow.Flow

/** What the screen settling a group's key-change alert asks of the app, see [KeyAlert]. */
interface GroupKeyAlertCallBacks {

    /** Emits the key-change alert of the group [groupUuid], or null while it has none. */
    fun getKeyAlert(groupUuid: String): Flow<KeyAlert?>

    /**
     * Reads the key the alert of the group [groupUuid] is about, and what there is to verify of it,
     * asking another member's phone for the group's details when the key is read from those.
     */
    suspend fun getKeyChangeCheck(groupUuid: String): KeyChangeCheck

    /**
     * Settles the alert of the group [groupUuid] as the user compared [safetyNumber] with the
     * member: their key is trusted from then on, and the group rejoined under it, or, should no key
     * be read any more by then, settled as [finishKey] settles it.
     */
    suspend fun confirmKey(groupUuid: String, safetyNumber: String): KeyChangeOutcome

    /**
     * Settles the alert of the group [groupUuid] whose member the user verified a new key for since,
     * see [app.lidory.duckcount.android.ui.composable.KeyChangeCheck.Trusted]: the group is rejoined
     * under that key, as [confirmKey] has it, or, while this phone holds it still with no key to
     * read, reads the change the alert was raised for again.
     */
    suspend fun finishKey(groupUuid: String): KeyChangeOutcome

    /**
     * Settles the alert of the group [groupUuid] as the user found the key not theirs, or had none to
     * verify: the user leaves the group, or, its creator, removes the member.
     */
    suspend fun rejectKey(groupUuid: String): KeyChangeOutcome
}
