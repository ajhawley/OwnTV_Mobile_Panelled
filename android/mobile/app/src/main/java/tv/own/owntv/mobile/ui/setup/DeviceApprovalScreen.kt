package tv.own.owntv.mobile.ui.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import tv.own.owntv.core.R

@Composable
internal fun DeviceApprovalScreen(
    state: DeviceApprovalState,
    onRetry: () -> Unit,
    onExit: () -> Unit,
) {
    val (title, message) = when (state) {
        DeviceApprovalState.Checking ->
            R.string.device_approval_checking_title to R.string.device_approval_checking_message
        DeviceApprovalState.Pending ->
            R.string.device_approval_pending_title to R.string.device_approval_pending_message
        DeviceApprovalState.Blocked ->
            R.string.device_approval_blocked_title to R.string.device_approval_blocked_message
        DeviceApprovalState.Revoked ->
            R.string.device_approval_revoked_title to R.string.device_approval_revoked_message
        DeviceApprovalState.Conflict ->
            R.string.device_approval_conflict_title to R.string.device_approval_conflict_message
        DeviceApprovalState.OfflineExpired ->
            R.string.device_approval_expired_title to R.string.device_approval_expired_message
        else ->
            R.string.device_approval_unverified_title to R.string.device_approval_unverified_message
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            if (state == DeviceApprovalState.Checking) {
                CircularProgressIndicator()
                Spacer(Modifier.height(24.dp))
            }

            Text(
                text = stringResource(title),
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = stringResource(message),
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(28.dp))
            Button(onClick = onRetry) {
                Text(stringResource(R.string.device_approval_retry))
            }
            Spacer(Modifier.height(10.dp))
            OutlinedButton(onClick = onExit) {
                Text(stringResource(R.string.device_approval_exit))
            }
        }
    }
}
