import app.lidory.duckcount.android.ui.composable.KeyChangeCheck
import app.lidory.duckcount.android.ui.composable.KeyChangeOutcome
import kotlinx.coroutines.flow.Flow

/**
 * What the screen settling a key-change alert in the conversation with a contact asks of the app:
 * their phone used a key in it that this phone does not trust for them, and nothing they send is
 * read until the user verified it.
 */
interface ContactKeyAlertCallBacks {

    /** Emits whether the conversation with [userUuid] has a key-change alert. */
    fun hasKeyAlert(userUuid: String): Flow<Boolean>

    /** Reads the key the alert of the conversation with [userUuid] is about, and what there is to verify of it. */
    suspend fun getKeyChangeCheck(userUuid: String): KeyChangeCheck

    /**
     * Settles the alert as the user compared [safetyNumber] with [userUuid]: their key is trusted
     * from then on, and what they sent in the conversation since is read.
     */
    suspend fun confirmKey(userUuid: String, safetyNumber: String): KeyChangeOutcome

    /**
     * Settles the alert of the conversation with [userUuid] whose key the user verified already, see
     * [app.lidory.duckcount.android.ui.composable.KeyChangeCheck.Trusted], as [confirmKey] does.
     */
    suspend fun finishKey(userUuid: String): KeyChangeOutcome

    /** Settles the alert as the user found the key not theirs: the conversation goes, and [userUuid] is blocked. */
    suspend fun rejectKey(userUuid: String): KeyChangeOutcome
}
