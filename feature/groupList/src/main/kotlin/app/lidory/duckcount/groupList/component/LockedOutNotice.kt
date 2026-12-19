package app.lidory.duckcount.groupList.component

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import app.lidory.duckcount.android.ui.constant.Padding
import app.lidory.duckcount.groupList.R
import app.lidory.duckcount.groupList.model.GroupCreationFailure
import app.lidory.duckcount.groupList.model.LockOut
import app.lidory.duckcount.groupList.model.messageRes

/**
 * Tells the user their key changed since a phone of theirs was last in the group, so this one
 * cannot rejoin it: a member leaves it, [onLeave], for its creator to let them in again, and its
 * creator, whom nobody can, is told what is left to them. [leaveFailure] is what kept the last
 * leave from going through.
 */
@Composable
fun LockedOutNotice(
    lockOut: LockOut,
    leaveFailure: GroupCreationFailure?,
    onLeave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(size = Padding.large),
        color = MaterialTheme.colorScheme.errorContainer,
    ) {
        Column(modifier = Modifier.padding(Padding.large)) {
            Text(
                text = when {
                    lockOut.isCreator -> stringResource(R.string.locked_out_notice_creator)
                    lockOut.creatorName != null -> stringResource(R.string.locked_out_notice, lockOut.creatorName)
                    else -> stringResource(R.string.locked_out_notice_unknown_creator)
                },
                color = MaterialTheme.colorScheme.onErrorContainer,
            )

            leaveFailure?.let {
                Text(
                    modifier = Modifier.padding(top = Padding.medium),
                    text = stringResource(it.messageRes()),
                    color = MaterialTheme.colorScheme.error,
                )
            }

            if (!lockOut.isCreator) {
                TextButton(modifier = Modifier.align(Alignment.End), onClick = onLeave) {
                    Text(text = stringResource(R.string.leave_the_group), color = MaterialTheme.colorScheme.onErrorContainer)
                }
            }
        }
    }
}
