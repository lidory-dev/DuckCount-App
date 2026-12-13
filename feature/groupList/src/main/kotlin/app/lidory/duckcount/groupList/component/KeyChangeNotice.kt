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

/**
 * Tells the user that a change in the group holds [memberName], or a member whose name this device
 * has yet to read, under a key this phone does not trust for them, and that nothing goes into the
 * group until they verified it, which [onVerify] leads to.
 */
@Composable
fun KeyChangeNotice(memberName: String?, onVerify: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(size = Padding.large),
        color = MaterialTheme.colorScheme.errorContainer,
    ) {
        Column(modifier = Modifier.padding(Padding.large)) {
            Text(
                text = memberName?.let { stringResource(R.string.key_change_notice, it) }
                    ?: stringResource(R.string.key_change_notice_unknown),
                color = MaterialTheme.colorScheme.onErrorContainer,
            )

            TextButton(modifier = Modifier.align(Alignment.End), onClick = onVerify) {
                Text(text = stringResource(R.string.key_change_verify), color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }
    }
}
