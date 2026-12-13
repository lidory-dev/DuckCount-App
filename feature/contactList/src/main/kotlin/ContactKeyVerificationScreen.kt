import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.lidory.contactList.R
import app.lidory.duckcount.android.ui.composable.KeyChangeVerification
import org.koin.androidx.compose.koinViewModel
import viewmodel.ContactKeyVerificationViewModel
import app.lidory.duckcount.android.ui.R as androidUiR

/**
 * Where the user settles a key-change alert in the conversation with a contact: they compare the
 * safety number of the key the conversation holds for them with the one their phone shows, then
 * trust it, which has what they sent in the conversation read, or not, which has it deleted and the
 * contact blocked. Goes back once the alert is settled, see [onBack].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactKeyVerificationScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: ContactKeyVerificationViewModel = koinViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current

    LaunchedEffect(state.isSettled) {
        if (state.isSettled) onBack()
    }

    LaunchedEffect(state.failure) {
        state.failure?.let {
            snackbarHostState.showSnackbar(message = context.getString(it))
            viewModel.failureShown()
        }
    }

    val name = state.fullName ?: stringResource(androidUiR.string.key_change_unknown_member)

    Scaffold(
        modifier = modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(text = stringResource(R.string.contact_key_change_screen_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            painter = painterResource(androidUiR.drawable.ic_arrow_back),
                            contentDescription = stringResource(androidUiR.string.back),
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        KeyChangeVerification(
            modifier = Modifier.padding(innerPadding),
            memberName = state.fullName,
            check = state.check,
            explanation = stringResource(R.string.contact_key_change_explanation, name),
            rejectLabel = stringResource(R.string.contact_key_change_block, name),
            rejectConfirmation = stringResource(R.string.contact_key_change_block_confirmation, name),
            isWorking = state.isWorking,
            onConfirm = viewModel::confirm,
            onFinish = viewModel::finish,
            onReject = viewModel::reject,
            onCheckAgain = viewModel::checkAgain,
        )
    }
}
