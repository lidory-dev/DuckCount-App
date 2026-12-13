package app.lidory.duckcount.contactList

import ContactCallBacks
import ContactKeyAlertCallBacks
import app.lidory.duckcount.android.ui.composable.KeyChangeCheck
import app.lidory.duckcount.android.ui.composable.KeyChangeOutcome
import app.lidory.duckcount.keyChange.toKeyChangeCheck
import app.lidory.duckcount.keyChange.toKeyChangeOutcome
import app.lidory.duckcount.networking.NetworkConnectivity
import channel.ChannelKeyAlerts
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * The key-change alerts of the user's conversations, see [ChannelKeyAlerts]: once one is settled the
 * contacts are synced, see [ContactCallBacks.refreshContacts], which reads what the peer sent since,
 * held until then.
 */
class ContactKeyAlertCallBacksImpl(
    private val channelKeyAlerts: ChannelKeyAlerts,
    private val contactCallBacks: ContactCallBacks,
    private val networkConnectivity: NetworkConnectivity,
) : ContactKeyAlertCallBacks {

    override fun hasKeyAlert(userUuid: String): Flow<Boolean> =
        channelKeyAlerts.observe(peerUuid = userUuid).map { it != null }

    override suspend fun getKeyChangeCheck(userUuid: String): KeyChangeCheck =
        channelKeyAlerts.keyToVerify(peerUuid = userUuid).toKeyChangeCheck(isOnline = networkConnectivity.isOnline())

    override suspend fun confirmKey(userUuid: String, safetyNumber: String): KeyChangeOutcome =
        settled(channelKeyAlerts.confirm(peerUuid = userUuid, safetyNumber = safetyNumber).toKeyChangeOutcome(isOnline = networkConnectivity.isOnline()))

    override suspend fun finishKey(userUuid: String): KeyChangeOutcome =
        settled(channelKeyAlerts.finish(peerUuid = userUuid).toKeyChangeOutcome(isOnline = networkConnectivity.isOnline()))

    override suspend fun rejectKey(userUuid: String): KeyChangeOutcome =
        settled(channelKeyAlerts.reject(peerUuid = userUuid).toKeyChangeOutcome(isOnline = networkConnectivity.isOnline()))

    /** [outcome], once the contacts are synced when it settled the alert. */
    private suspend fun settled(outcome: KeyChangeOutcome): KeyChangeOutcome {
        if (outcome is KeyChangeOutcome.Settled) contactCallBacks.refreshContacts()

        return outcome
    }
}
