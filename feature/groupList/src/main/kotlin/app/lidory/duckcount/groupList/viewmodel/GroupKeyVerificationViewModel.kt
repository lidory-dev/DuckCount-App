package app.lidory.duckcount.groupList.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.lidory.duckcount.android.ui.composable.KeyChangeCheck
import app.lidory.duckcount.android.ui.composable.KeyChangeOutcome
import app.lidory.duckcount.groupList.callBacks.GroupKeyAlertCallBacks
import app.lidory.duckcount.groupList.model.KeyAlert
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Where the user settles the key-change alert of the group [groupUuid], see [GroupKeyAlertCallBacks]. */
class GroupKeyVerificationViewModel(
    private val groupUuid: String,
    private val groupKeyAlertCallBacks: GroupKeyAlertCallBacks,
) : ViewModel() {

    private val _state = MutableStateFlow(GroupKeyVerificationState())

    val state: StateFlow<GroupKeyVerificationState> = _state.asStateFlow()

    init {
        groupKeyAlertCallBacks.getKeyAlert(groupUuid = groupUuid).onEach { alert ->
            _state.update { it.copy(alert = alert, isSettled = it.isSettled || (it.alert != null && alert == null)) }
        }.launchIn(viewModelScope)

        checkAgain()
    }

    /** Reads the key to verify again. */
    fun checkAgain() {
        viewModelScope.launch {
            _state.update { it.copy(check = KeyChangeCheck.Loading) }

            val check = groupKeyAlertCallBacks.getKeyChangeCheck(groupUuid = groupUuid)

            _state.update { it.copy(check = check) }
        }
    }

    /** The user compared [safetyNumber] with the member, and the digits match. */
    fun confirm(safetyNumber: String) = settle { groupKeyAlertCallBacks.confirmKey(groupUuid = groupUuid, safetyNumber = safetyNumber) }

    /** The user verified a new key for the member since the alert, which is settled as they did. */
    fun finish() = settle { groupKeyAlertCallBacks.finishKey(groupUuid = groupUuid) }

    /** The digits do not match, or there were none to compare. */
    fun reject() = settle { groupKeyAlertCallBacks.rejectKey(groupUuid = groupUuid) }

    /** Clears the message of the last failure, once shown. */
    fun failureShown() {
        _state.update { it.copy(failure = null) }
    }

    private fun settle(settling: suspend () -> KeyChangeOutcome) {
        if (_state.value.isWorking) return

        _state.update { it.copy(isWorking = true) }

        viewModelScope.launch {
            val outcome = settling()

            _state.update {
                when (outcome) {
                    KeyChangeOutcome.Settled -> it.copy(isWorking = false, isSettled = true)
                    is KeyChangeOutcome.Failed -> it.copy(isWorking = false, failure = outcome.message)
                }
            }
        }
    }
}

data class GroupKeyVerificationState(
    /** The alert, null until read, or once settled. */
    val alert: KeyAlert? = null,

    val check: KeyChangeCheck = KeyChangeCheck.Loading,

    /** Whether the alert is being settled, which the user cannot start twice. */
    val isWorking: Boolean = false,

    /** Whether the alert is settled, and the screen goes. */
    val isSettled: Boolean = false,

    /** What kept the last attempt at settling it from going through, to be shown once. */
    val failure: Int? = null,
)
