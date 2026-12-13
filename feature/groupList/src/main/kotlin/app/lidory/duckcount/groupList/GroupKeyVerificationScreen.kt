package app.lidory.duckcount.groupList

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
import app.lidory.duckcount.android.ui.composable.KeyChangeVerification
import app.lidory.duckcount.groupList.viewmodel.GroupKeyVerificationViewModel
import org.koin.androidx.compose.koinViewModel
import app.lidory.duckcount.android.ui.R as androidUiR

/**
 * Where the user settles a group's key-change alert: they compare the safety number of the key the
 * group holds for the member with the one the member's phone shows, then trust it, which has the
 * group rejoined under it, or not, which has them leave the group, or, its creator, remove the
 * member. Goes back once the alert is settled, see [onBack].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupKeyVerificationScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: GroupKeyVerificationViewModel = koinViewModel(),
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

    val memberName = state.alert?.memberName
    val name = memberName ?: stringResource(androidUiR.string.key_change_unknown_member)
    val isCreator = state.alert?.isCreator == true

    Scaffold(
        modifier = modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(text = stringResource(R.string.key_change_screen_title)) },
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
            memberName = memberName,
            check = state.check,
            explanation = stringResource(R.string.key_change_group_explanation, name),
            rejectLabel = if (isCreator) stringResource(R.string.key_change_remove, name) else stringResource(R.string.leave_the_group),
            rejectConfirmation = if (isCreator) {
                stringResource(R.string.key_change_remove_confirmation, name)
            } else {
                stringResource(R.string.key_change_leave_confirmation, name)
            },
            isWorking = state.isWorking,
            onConfirm = viewModel::confirm,
            onFinish = viewModel::finish,
            onReject = viewModel::reject,
            onCheckAgain = viewModel::checkAgain,
        )
    }
}
