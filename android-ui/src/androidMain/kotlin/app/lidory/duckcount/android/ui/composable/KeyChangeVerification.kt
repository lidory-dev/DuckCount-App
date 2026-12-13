package app.lidory.duckcount.android.ui.composable

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.lidory.duckcount.android.ui.R
import app.lidory.duckcount.android.ui.composable.button.DuckCountElevatedLoadingButton
import app.lidory.duckcount.android.ui.composable.button.DuckCountOutlinedButton
import app.lidory.duckcount.android.ui.constant.Padding

/** Three lines of four, for the twelve groups of a safety number, as the contact's screen lays them out. */
private const val MAX_GROUPS_PER_LINE = 4

/** What there is to verify of the key a key-change alert is about, as [KeyChangeVerification] shows it. */
sealed interface KeyChangeCheck {

    /** Being read. */
    data object Loading : KeyChangeCheck

    /**
     * The safety number of the user and the member under the key the group, or the conversation,
     * holds for them; [wasVerified] when the user had verified the number under the key they trust.
     */
    data class Found(val safetyNumber: String, val wasVerified: Boolean) : KeyChangeCheck

    /**
     * The user verified a new key for the member since the alert was raised, which this phone
     * trusts: there are no digits left to compare, and finishing settles the alert.
     */
    data object Trusted : KeyChangeCheck

    /** Another member's phone was asked for what the key is read from, and has yet to answer. */
    data object Waiting : KeyChangeCheck

    /** There is no key to verify: the key the user trusts stays, and all that is left is to reject the change. */
    data object NothingToVerify : KeyChangeCheck

    /** It could not be read, for the reason [message] tells. */
    data class Failed(@StringRes val message: Int) : KeyChangeCheck
}

/** What settling a key-change alert came to. */
sealed interface KeyChangeOutcome {

    /** Settled: the alert is gone. */
    data object Settled : KeyChangeOutcome

    /** Not settled, for the reason [message] tells. */
    data class Failed(@StringRes val message: Int) : KeyChangeOutcome
}

/**
 * Where the user settles a key-change alert about [memberName], a key a group or a conversation
 * holds for them that is not the one this phone trusts, which [explanation] puts in context: they
 * compare the safety number of that key with the one the member's phone shows, in person or on a
 * call they trust, then say whether the digits match, [onConfirm], or not, [onReject], which
 * [rejectLabel] names and [rejectConfirmation] asks once more about. An alert about a member they
 * verified a new key for since is settled with [onFinish], no digits left to compare.
 * [onCheckAgain] reads the key again, while another member's phone has yet to answer, or once
 * reading failed. Nothing can be pressed while [isWorking].
 */
@Composable
fun KeyChangeVerification(
    memberName: String?,
    check: KeyChangeCheck,
    explanation: String,
    rejectLabel: String,
    rejectConfirmation: String,
    isWorking: Boolean,
    onConfirm: (safetyNumber: String) -> Unit,
    onFinish: () -> Unit,
    onReject: () -> Unit,
    onCheckAgain: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val name = memberName ?: stringResource(R.string.key_change_unknown_member)
    var isConfirmingReject by rememberSaveable { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Padding.medium, vertical = Padding.large),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Padding.large),
    ) {
        Icon(
            modifier = Modifier.size(32.dp),
            painter = painterResource(R.drawable.ic_error),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
        )

        Text(
            textAlign = TextAlign.Center,
            text = stringResource(R.string.key_change_title, name),
            style = MaterialTheme.typography.headlineSmall,
        )

        Text(textAlign = TextAlign.Center, text = explanation)

        when (check) {
            KeyChangeCheck.Loading -> CircularProgressIndicator()

            is KeyChangeCheck.Found -> {
                SafetyNumberGroups(safetyNumber = check.safetyNumber)

                Text(textAlign = TextAlign.Center, text = stringResource(R.string.key_change_compare, name))

                if (check.wasVerified) {
                    Text(
                        textAlign = TextAlign.Center,
                        text = stringResource(R.string.key_change_was_verified, name),
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                Text(
                    textAlign = TextAlign.Center,
                    text = stringResource(R.string.key_change_applies_everywhere, name),
                    style = MaterialTheme.typography.bodySmall,
                )

                DuckCountElevatedLoadingButton(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isWorking,
                    isLoading = isWorking,
                    colors = ButtonDefaults.buttonColors(),
                    onClick = { onConfirm(check.safetyNumber) },
                ) {
                    Text(text = stringResource(R.string.key_change_digits_match))
                }
            }

            KeyChangeCheck.Trusted -> {
                Text(textAlign = TextAlign.Center, text = stringResource(R.string.key_change_trusted, name))

                DuckCountElevatedLoadingButton(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isWorking,
                    isLoading = isWorking,
                    colors = ButtonDefaults.buttonColors(),
                    onClick = onFinish,
                ) {
                    Text(text = stringResource(R.string.key_change_finish))
                }
            }

            KeyChangeCheck.Waiting -> {
                Text(textAlign = TextAlign.Center, text = stringResource(R.string.key_change_waiting))

                DuckCountOutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !isWorking, onClick = onCheckAgain) {
                    Text(text = stringResource(R.string.key_change_check_again))
                }
            }

            KeyChangeCheck.NothingToVerify -> {
                Text(textAlign = TextAlign.Center, text = stringResource(R.string.key_change_nothing_to_verify, name))
            }

            is KeyChangeCheck.Failed -> {
                Text(textAlign = TextAlign.Center, text = stringResource(check.message))

                DuckCountOutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !isWorking, onClick = onCheckAgain) {
                    Text(text = stringResource(R.string.key_change_check_again))
                }
            }
        }

        if (check != KeyChangeCheck.Loading) {
            DuckCountOutlinedButton(
                modifier = Modifier.fillMaxWidth(),
                enabled = !isWorking,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                onClick = { isConfirmingReject = true },
            ) {
                Text(text = if (check is KeyChangeCheck.Found) stringResource(R.string.key_change_digits_differ) else rejectLabel)
            }
        }
    }

    if (isConfirmingReject) {
        AlertDialog(
            onDismissRequest = { isConfirmingReject = false },
            title = { Text(text = rejectLabel) },
            text = { Text(text = rejectConfirmation) },
            confirmButton = {
                TextButton(
                    onClick = {
                        isConfirmingReject = false
                        onReject()
                    },
                ) {
                    Text(text = rejectLabel, color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { isConfirmingReject = false }) {
                    Text(text = stringResource(R.string.cancel))
                }
            },
        )
    }
}

/**
 * The [safetyNumber] the user reads out against the one on the member's phone, its twelve groups of
 * five digits in lines of four, monospaced, read by a screen reader as one, group after group.
 */
@Composable
private fun SafetyNumberGroups(safetyNumber: String, modifier: Modifier = Modifier) {
    val groups = remember(safetyNumber) { safetyNumber.split(' ') }
    val description = stringResource(R.string.key_change_safety_number_description, groups.joinToString(separator = ", "))

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(size = Padding.large),
    ) {
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Padding.extraLarge)
                .clearAndSetSemantics { contentDescription = description },
            horizontalArrangement = Arrangement.spacedBy(Padding.large, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(Padding.large),
            maxItemsInEachRow = MAX_GROUPS_PER_LINE,
        ) {
            groups.forEach { group ->
                Text(text = group, style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Monospace)
            }
        }
    }
}
