package app.walkie.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.walkie.update.UpdateState

data class UpdateActions(
    val check: () -> Unit = {},
    val download: () -> Unit = {},
    val install: () -> Unit = {},
)

/** Update card — only takes space when there is something to act on. */
@Composable
fun UpdateCard(state: UpdateState, actions: UpdateActions) {
    val context = LocalContext.current
    // Coming back from the "Install unknown apps" screen: continue the install automatically.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, state) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && state is UpdateState.NeedsInstallPermission &&
                context.packageManager.canRequestPackageInstalls()
            ) actions.install()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    val (text, button) = when (state) {
        is UpdateState.Available -> "Update ${state.release.version} available" to ("Download" to actions.download)
        is UpdateState.Downloading -> "Downloading update ${state.release.version}…" to null
        is UpdateState.ReadyToInstall -> "Update ${state.release.version} ready" to ("Install" to actions.install)
        is UpdateState.NeedsInstallPermission ->
            "Allow Walkie to install updates (one-time)" to ("Allow" to {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                )
            })
        is UpdateState.Installing -> "Installing ${state.release.version}…" to null
        is UpdateState.Failed -> state.message to ("Retry" to actions.check)
        else -> return
    }
    Card(Modifier.fillMaxWidth().testTag("update_card")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(text, Modifier.weight(1f))
                button?.let { (label, onClick) -> Button(onClick = onClick) { Text(label) } }
            }
            if (state is UpdateState.Downloading) {
                LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
            }
            if (state is UpdateState.ReadyToInstall) {
                Text("Installing restarts the app and drops any active link.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** Small footer: current version + manual check. */
@Composable
fun VersionFooter(version: String, state: UpdateState, onCheck: () -> Unit) {
    val status = when (state) {
        UpdateState.Checking -> "checking…"
        UpdateState.UpToDate -> "up to date"
        UpdateState.Offline -> "offline — connect to internet to check"
        else -> null
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "Walkie $version" + (status?.let { " · $it" } ?: ""),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onCheck, enabled = state != UpdateState.Checking) { Text("Check for updates") }
    }
}
