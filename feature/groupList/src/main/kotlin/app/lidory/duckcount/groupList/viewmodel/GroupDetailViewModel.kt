package app.lidory.duckcount.groupList.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.lidory.duckcount.groupList.callBacks.GroupListCallBacks
import app.lidory.duckcount.groupList.model.GroupCreationFailure
import app.lidory.duckcount.groupList.model.GroupWithMembers
import app.lidory.duckcount.groupList.model.KeyAlert
import app.lidory.duckcount.groupList.model.LeaveResult
import app.lidory.duckcount.groupList.model.LockOut
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class GroupDetailViewModel(
    private val groupUuid: String,
    private val groupListCallBacks: GroupListCallBacks,
) : ViewModel() {

    private val _state = MutableStateFlow(GroupState())

    init {
        // Once, and not whenever the group is collected again: launched into viewModelScope, what
        // each return to it after a few seconds away started would go on running until it is left.
        groupListCallBacks.getGroupWithMembers(uuid = groupUuid).onEach { groupWithMembers ->
            _state.update {
                it.copy(groupWithMembers = groupWithMembers)
            }
        }.launchIn(viewModelScope)

        groupListCallBacks.getUnreadableExpenseCount(uuid = groupUuid).onEach { count ->
            _state.update {
                it.copy(unreadableExpenseCount = count)
            }
        }.launchIn(viewModelScope)

        groupListCallBacks.getKeyAlert(uuid = groupUuid).onEach { keyAlert ->
            _state.update { it.copy(keyAlert = keyAlert) }
        }.launchIn(viewModelScope)

        groupListCallBacks.getLockOut(uuid = groupUuid).onEach { lockOut ->
            _state.update { it.copy(lockOut = lockOut) }
        }.launchIn(viewModelScope)
    }

    val state: StateFlow<GroupState> = _state.onStart {
        // Launched rather than awaited, as the group list's refresh is: the group shows what this
        // device has of it while the server is asked.
        viewModelScope.launch { groupListCallBacks.refreshGroupExpenses(uuid = groupUuid) }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000L),
        initialValue = GroupState(),
    )

    /** Asks the user to confirm leaving the group they are locked out of, see [GroupState.lockOut]. */
    fun askLeave() {
        _state.update { it.copy(isLeaveAsked = true, leaveFailure = null) }
    }

    fun cancelLeave() {
        _state.update { it.copy(isLeaveAsked = false) }
    }

    /** Leaves the group, once confirmed: its creator can then let the user in again, see [GroupState.lockOut]. */
    fun leave() {
        if (_state.value.isLeaving) return

        _state.update { it.copy(isLeaving = true) }

        viewModelScope.launch {
            val result = groupListCallBacks.leaveGroup(uuid = groupUuid)

            _state.update {
                it.copy(isLeaving = false, isLeaveAsked = false, leaveFailure = (result as? LeaveResult.Failed)?.failure)
            }
        }
    }
}

data class GroupState(
    val groupWithMembers: GroupWithMembers? = null,

    /**
     * How many expenses of the group this device cannot read yet, which its list and balances
     * leave out, see [GroupListCallBacks.getUnreadableExpenseCount].
     */
    val unreadableExpenseCount: Int = 0,

    /** The group's key-change alert, see [GroupListCallBacks.getKeyAlert], which nothing is added to the group before. */
    val keyAlert: KeyAlert? = null,

    /** The user's lock-out from the group, see [GroupListCallBacks.getLockOut], which nothing is added to the group during. */
    val lockOut: LockOut? = null,

    /** Whether leaving the group waits on the user's confirmation, see [GroupDetailViewModel.askLeave]. */
    val isLeaveAsked: Boolean = false,

    val isLeaving: Boolean = false,

    /** What kept the last leave from going through, if it did not. */
    val leaveFailure: GroupCreationFailure? = null,
)