package component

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
import app.lidory.contactList.R
import app.lidory.duckcount.android.ui.constant.Padding

/**
 * Tells the user that [fullName], or a user whose name this device has yet to read, used a key in
 * their conversation that this phone does not trust for them, and that nothing they send is read
 * until the user verified it, which [onVerify] leads to.
 */
@Composable
fun ContactKeyChangeNotice(fullName: String?, onVerify: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(size = Padding.large),
        color = MaterialTheme.colorScheme.errorContainer,
    ) {
        Column(modifier = Modifier.padding(Padding.large)) {
            Text(
                text = fullName?.let { stringResource(R.string.contact_key_change_notice, it) }
                    ?: stringResource(R.string.contact_key_change_notice_unknown),
                color = MaterialTheme.colorScheme.onErrorContainer,
            )

            TextButton(modifier = Modifier.align(Alignment.End), onClick = onVerify) {
                Text(text = stringResource(R.string.contact_key_change_verify), color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }
    }
}
