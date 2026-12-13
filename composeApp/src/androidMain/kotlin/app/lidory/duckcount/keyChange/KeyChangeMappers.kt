package app.lidory.duckcount.keyChange

import androidx.annotation.StringRes
import app.lidory.duckcount.android.ui.composable.KeyChangeCheck
import app.lidory.duckcount.android.ui.composable.KeyChangeOutcome
import group.KeyAlertError
import group.KeyToVerify
import util.EmptyResult
import util.NetworkError
import util.Result
import app.lidory.duckcount.android.ui.R as androidUiR

/** What there is to verify of a key-change alert's key, as the screen settling it shows it, see [KeyChangeCheck]. */
fun Result<KeyToVerify, KeyAlertError>.toKeyChangeCheck(isOnline: Boolean): KeyChangeCheck = when (this) {
    is Result.Success -> when (val read = data) {
        is KeyToVerify.Found -> KeyChangeCheck.Found(safetyNumber = read.safetyNumber, wasVerified = read.wasVerified)
        is KeyToVerify.Trusted -> KeyChangeCheck.Trusted
        KeyToVerify.Waiting -> KeyChangeCheck.Waiting
        KeyToVerify.NothingToVerify -> KeyChangeCheck.NothingToVerify
    }

    is Result.Error -> KeyChangeCheck.Failed(message = error.messageRes(isOnline = isOnline))
}

/** What settling a key-change alert came to, as the screen settling it tells it, see [KeyChangeOutcome]. */
fun EmptyResult<KeyAlertError>.toKeyChangeOutcome(isOnline: Boolean): KeyChangeOutcome = when (this) {
    is Result.Success -> KeyChangeOutcome.Settled
    is Result.Error -> KeyChangeOutcome.Failed(message = error.messageRes(isOnline = isOnline))
}

/**
 * Why a key-change alert could not be read or settled, in a sentence: the network, the vault's pin
 * not replaced, which changed nothing, the key changed since its digits were shown, or else
 * something the user can do nothing about but try again. An alert settled already reads as that,
 * the screen going with it.
 */
@StringRes
private fun KeyAlertError.messageRes(isOnline: Boolean): Int = when (this) {
    is KeyAlertError.Network -> error.messageRes(isOnline = isOnline)
    is KeyAlertError.Contacts -> androidUiR.string.key_change_error_backup
    KeyAlertError.KeyChanged -> androidUiR.string.key_change_error_key_changed
    is KeyAlertError.Leave, is KeyAlertError.Membership, is KeyAlertError.Vault ->
        if (isOnline) androidUiR.string.key_change_error_server else androidUiR.string.key_change_error_no_internet

    KeyAlertError.NoAlert,
    KeyAlertError.NoSession,
    is KeyAlertError.Identity,
    KeyAlertError.Storage,
    KeyAlertError.NothingToVerify,
    KeyAlertError.DeviceLocked,
        -> androidUiR.string.key_change_error_unknown
}

@StringRes
private fun NetworkError.messageRes(isOnline: Boolean): Int = when {
    !isOnline || this == NetworkError.NO_INTERNET -> androidUiR.string.key_change_error_no_internet
    else -> androidUiR.string.key_change_error_server
}
