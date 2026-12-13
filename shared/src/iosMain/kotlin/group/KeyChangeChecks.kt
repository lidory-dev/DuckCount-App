package group

import util.EmptyResult
import util.NetworkError
import util.Result

/**
 * What there is to verify of a key-change alert's key, as the iOS screens settling one show it, as
 * Android's `KeyChangeCheck`, see [KeyToVerify].
 */
sealed interface KeyCheck {

    /** The safety number to compare, and whether the user had verified the one under the key they trust. */
    data class Found(val safetyNumber: String, val wasVerified: Boolean) : KeyCheck

    /** The user verified a new key for the member since the alert, see [KeyToVerify.Trusted]: finishing settles it. */
    data object Trusted : KeyCheck

    /** Another member's phone was asked for what the key is read from, and has yet to answer. */
    data object Waiting : KeyCheck

    /** There is no key to verify: the key the user trusts stays. */
    data object NothingToVerify : KeyCheck

    data class Failed(val failure: KeyChangeFailure) : KeyCheck
}

/** Why a key-change alert could not be read or settled, as Android's key-change messages tell it. */
enum class KeyChangeFailure {
    NO_INTERNET,
    SERVER_UNREACHABLE,

    /** The vault's copy of the pin could not be replaced, so nothing changed: the user confirms again. */
    BACKUP,

    /** The key changed since its digits were shown. */
    KEY_CHANGED,

    UNKNOWN,
}

/** [this] as the screens show it, see [KeyCheck]. */
internal fun Result<KeyToVerify, KeyAlertError>.toKeyCheck(isOnline: Boolean): KeyCheck = when (this) {
    is Result.Success -> when (val read = data) {
        is KeyToVerify.Found -> KeyCheck.Found(safetyNumber = read.safetyNumber, wasVerified = read.wasVerified)
        is KeyToVerify.Trusted -> KeyCheck.Trusted
        KeyToVerify.Waiting -> KeyCheck.Waiting
        KeyToVerify.NothingToVerify -> KeyCheck.NothingToVerify
    }

    is Result.Error -> KeyCheck.Failed(error.toKeyChangeFailure(isOnline = isOnline))
}

/** Null once [this] settled the alert, or why it did not. */
internal fun EmptyResult<KeyAlertError>.toKeyChangeFailure(isOnline: Boolean): KeyChangeFailure? = when (this) {
    is Result.Success -> null
    is Result.Error -> error.toKeyChangeFailure(isOnline = isOnline)
}

private fun KeyAlertError.toKeyChangeFailure(isOnline: Boolean): KeyChangeFailure = when (this) {
    is KeyAlertError.Network -> if (!isOnline || error == NetworkError.NO_INTERNET) {
        KeyChangeFailure.NO_INTERNET
    } else {
        KeyChangeFailure.SERVER_UNREACHABLE
    }

    is KeyAlertError.Contacts -> KeyChangeFailure.BACKUP
    KeyAlertError.KeyChanged -> KeyChangeFailure.KEY_CHANGED
    is KeyAlertError.Leave, is KeyAlertError.Membership, is KeyAlertError.Vault ->
        if (isOnline) KeyChangeFailure.SERVER_UNREACHABLE else KeyChangeFailure.NO_INTERNET

    KeyAlertError.NoAlert,
    KeyAlertError.NoSession,
    is KeyAlertError.Identity,
    KeyAlertError.Storage,
    KeyAlertError.NothingToVerify,
    KeyAlertError.DeviceLocked,
        -> KeyChangeFailure.UNKNOWN
}
