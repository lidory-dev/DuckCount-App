package viewmodel

import ContactCallBacks
import ContactKeyAlertCallBacks
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.lidory.duckcount.android.ui.composable.KeyChangeCheck
import app.lidory.duckcount.android.ui.composable.KeyChangeOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Where the user settles the key-change alert of the conversation with [userUuid], see [ContactKeyAlertCallBacks]. */
class ContactKeyVerificationViewModel(
    private val userUuid: String,
    private val contactKeyAlertCallBacks: ContactKeyAlertCallBacks,
    contactCallBacks: ContactCallBacks,
) : ViewModel() {

    private val _state = MutableStateFlow(ContactKeyVerificationState())

    val state: StateFlow<ContactKeyVerificationState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            contactCallBacks.getUser(uuid = userUuid).onEach { user ->
                _state.update { it.copy(fullName = user.fullName) }
            }.launchIn(this)
        }

        contactKeyAlertCallBacks.hasKeyAlert(userUuid = userUuid).onEach { hasAlert ->
            _state.update { it.copy(isSettled = it.isSettled || (it.hadAlert && !hasAlert), hadAlert = it.hadAlert || hasAlert) }
        }.launchIn(viewModelScope)

        checkAgain()
    }

    /** Reads the key to verify again. */
    fun checkAgain() {
        viewModelScope.launch {
            _state.update { it.copy(check = KeyChangeCheck.Loading) }

            val check = contactKeyAlertCallBacks.getKeyChangeCheck(userUuid = userUuid)

            _state.update { it.copy(check = check) }
        }
    }

    /** The user compared [safetyNumber] with the contact, and the digits match. */
    fun confirm(safetyNumber: String) = settle { contactKeyAlertCallBacks.confirmKey(userUuid = userUuid, safetyNumber = safetyNumber) }

    /** The key is one the user verified already, and the alert is settled as they did. */
    fun finish() = settle { contactKeyAlertCallBacks.finishKey(userUuid = userUuid) }

    /** The digits do not match, or there were none to compare. */
    fun reject() = settle { contactKeyAlertCallBacks.rejectKey(userUuid = userUuid) }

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

data class ContactKeyVerificationState(
    /** The name on the contact's profile, null until read. */
    val fullName: String? = null,

    val check: KeyChangeCheck = KeyChangeCheck.Loading,

    /** Whether the conversation had an alert since the screen opened. */
    val hadAlert: Boolean = false,

    /** Whether the alert is being settled, which the user cannot start twice. */
    val isWorking: Boolean = false,

    /** Whether the alert is settled, and the screen goes. */
    val isSettled: Boolean = false,

    /** What kept the last attempt at settling it from going through, to be shown once. */
    val failure: Int? = null,
)
