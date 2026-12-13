package app.lidory.duckcount.groupList

import app.lidory.duckcount.android.ui.composable.KeyChangeCheck
import app.lidory.duckcount.android.ui.composable.KeyChangeOutcome
import app.lidory.duckcount.groupList.callBacks.GroupKeyAlertCallBacks
import app.lidory.duckcount.groupList.callBacks.GroupListCallBacks
import app.lidory.duckcount.groupList.model.KeyAlert
import app.lidory.duckcount.keyChange.toKeyChangeCheck
import app.lidory.duckcount.keyChange.toKeyChangeOutcome
import app.lidory.duckcount.networking.NetworkConnectivity
import group.GroupKeyAlerts
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * The key-change alerts of the user's groups, see [GroupKeyAlerts]: once one is settled the groups
 * are synced, see [GroupListCallBacks.refreshGroups], which rejoins a group whose key was found
 * genuine, or reads again the change of one finished with no key to read, or takes in the creator's
 * removal of the member.
 */
class GroupKeyAlertCallBacksImpl(
    private val groupKeyAlerts: GroupKeyAlerts,
    private val groupListCallBacks: GroupListCallBacks,
    private val networkConnectivity: NetworkConnectivity,
) : GroupKeyAlertCallBacks {

    override fun getKeyAlert(groupUuid: String): Flow<KeyAlert?> =
        groupKeyAlerts.observe(groupUuid = groupUuid).map { alert ->
            alert?.let { KeyAlert(memberName = it.memberName, isCreator = it.isCreator) }
        }

    override suspend fun getKeyChangeCheck(groupUuid: String): KeyChangeCheck =
        groupKeyAlerts.keyToVerify(groupUuid = groupUuid).toKeyChangeCheck(isOnline = networkConnectivity.isOnline())

    override suspend fun confirmKey(groupUuid: String, safetyNumber: String): KeyChangeOutcome =
        settled(groupKeyAlerts.confirm(groupUuid = groupUuid, safetyNumber = safetyNumber).toKeyChangeOutcome(isOnline = networkConnectivity.isOnline()))

    override suspend fun finishKey(groupUuid: String): KeyChangeOutcome =
        settled(groupKeyAlerts.finish(groupUuid = groupUuid).toKeyChangeOutcome(isOnline = networkConnectivity.isOnline()))

    override suspend fun rejectKey(groupUuid: String): KeyChangeOutcome =
        settled(groupKeyAlerts.reject(groupUuid = groupUuid).toKeyChangeOutcome(isOnline = networkConnectivity.isOnline()))

    /** [outcome], once the groups are synced when it settled the alert. */
    private suspend fun settled(outcome: KeyChangeOutcome): KeyChangeOutcome {
        if (outcome is KeyChangeOutcome.Settled) groupListCallBacks.refreshGroups()

        return outcome
    }
}
