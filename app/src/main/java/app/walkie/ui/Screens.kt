package app.walkie.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.walkie.BuildConfig
import app.walkie.identity.Nickname
import app.walkie.link.LinkState
import app.walkie.link.NearbyEndpoint
import app.walkie.link.Peer
import app.walkie.link.PeerPhase
import app.walkie.update.UpdateState

private val BigButton = Modifier.heightIn(min = 64.dp)

@Composable
fun WalkieRoot(vm: MainViewModel) {
    val profile by vm.profile.collectAsStateWithLifecycle()
    val link by vm.link.collectAsStateWithLifecycle()
    val update by vm.update.collectAsStateWithLifecycle()
    var editingNickname by rememberSaveable { mutableStateOf(false) }

    val context = LocalContext.current
    // Action waiting for the phone to be ready (permissions, Bluetooth, Location).
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun whenReady(action: () -> Unit) {
        if (checkReadiness(context).ready) action() else pendingAction = action
    }
    pendingAction?.let { action ->
        SetupDialog(
            onReady = { pendingAction = null; vm.clearError(); action() },
            onDismiss = { pendingAction = null },
        )
    }

    MaterialTheme {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().padding(16.dp)) {
                when {
                    !profile.loaded -> Unit
                    profile.nickname == null || editingNickname -> NicknameScreen(
                        initial = profile.nickname.orEmpty(),
                        onSave = { vm.saveNickname(it); editingNickname = false },
                    )

                    else -> ConnectScreen(
                        nickname = profile.nickname!!,
                        shortId = vm.localDeviceId.take(8),
                        state = link,
                        actions = ConnectActions(
                            host = { if (link.advertising) vm.stopHosting() else whenReady { vm.startHosting() } },
                            find = { if (link.discovering) vm.stopFinding() else whenReady { vm.startFinding() } },
                            fixSetup = { pendingAction = {} },
                            connect = vm::connect,
                            confirm = vm::confirm,
                            reject = vm::reject,
                            disconnect = vm::disconnect,
                            ping = vm::pingNow,
                            stopAll = vm::stopAll,
                            dismissError = vm::clearError,
                            editNickname = { editingNickname = true },
                        ),
                        update = update.takeIf { vm.updatesEnabled },
                        updateActions = UpdateActions(
                            check = vm::checkForUpdates,
                            download = vm::downloadUpdate,
                            install = vm::installUpdate,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
fun NicknameScreen(initial: String, onSave: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial) }
    val valid = Nickname.normalize(text) != null
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("Walkie", style = MaterialTheme.typography.headlineLarge)
        Text("Pick a name others will see. No account needed.")
        OutlinedTextField(
            value = text,
            onValueChange = { text = it.take(Nickname.MAX_LENGTH + 8) },
            label = { Text("Nickname") },
            singleLine = true,
            isError = text.isNotEmpty() && !valid,
            supportingText = { Text("1–${Nickname.MAX_LENGTH} characters") },
            modifier = Modifier.fillMaxWidth().testTag("nickname_field"),
        )
        Button(
            onClick = { onSave(text) },
            enabled = valid,
            modifier = BigButton.fillMaxWidth().testTag("nickname_save"),
        ) { Text("Continue", fontSize = 18.sp) }
    }
}

data class ConnectActions(
    val host: () -> Unit = {},
    val find: () -> Unit = {},
    val connect: (String) -> Unit = {},
    val confirm: (String) -> Unit = {},
    val reject: (String) -> Unit = {},
    val disconnect: (String) -> Unit = {},
    val ping: () -> Unit = {},
    val stopAll: () -> Unit = {},
    val dismissError: () -> Unit = {},
    val fixSetup: () -> Unit = {},
    val editNickname: () -> Unit = {},
)

@Composable
fun ConnectScreen(
    nickname: String,
    shortId: String,
    state: LinkState,
    actions: ConnectActions = ConnectActions(),
    showDiagnostics: Boolean = BuildConfig.DEBUG,
    /** null = updater disabled. */
    update: UpdateState? = null,
    updateActions: UpdateActions = UpdateActions(),
) {
    val idle = !state.advertising && !state.discovering && state.peers.isEmpty()

    state.peers.firstOrNull { it.phase == PeerPhase.CONFIRM_CODE }?.let { ConfirmCodeDialog(it, actions) }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(nickname, style = MaterialTheme.typography.headlineSmall)
                    Text("ID $shortId", style = MaterialTheme.typography.bodySmall)
                }
                if (idle) TextButton(onClick = actions.editNickname) { Text("Change") }
            }
        }
        update?.let { item { UpdateCard(it, updateActions) } }
        state.lastError?.let { error ->
            item {
                Banner(error, onDismiss = actions.dismissError, fixLabel = "Fix".takeIf { state.setupNeeded }, onFix = actions.fixSetup)
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ToggleButton("Host", "Hosting…", state.advertising, actions.host, Modifier.weight(1f).testTag("host"))
                ToggleButton("Find", "Finding…", state.discovering, actions.find, Modifier.weight(1f).testTag("find"))
            }
        }
        if (state.reconnecting.isNotEmpty()) item {
            Text("Reconnecting to ${state.reconnecting.joinToString()}…", fontWeight = FontWeight.Bold)
        }
        if (state.peers.isNotEmpty()) {
            item { SectionTitle("Linked") }
            items(state.peers, key = { "peer-${it.endpointId}" }) { PeerCard(it, actions) }
        }
        val connectable = state.nearby.filter { ep -> state.peers.none { it.endpointId == ep.endpointId } }
        if (state.discovering) {
            item { SectionTitle("Nearby") }
            if (connectable.isEmpty()) item { Text("Looking for devices… keep the other phone on Host.") }
            items(connectable, key = { "ep-${it.endpointId}" }) { NearbyRow(it, actions.connect) }
        }
        if (!idle) item {
            OutlinedButton(onClick = actions.stopAll, modifier = BigButton.fillMaxWidth()) { Text("Stop all") }
        }
        if (showDiagnostics) item { DiagnosticsPanel(state) }
        update?.let { item { VersionFooter(BuildConfig.VERSION_NAME, it, updateActions.check) } }
    }
}

@Composable
private fun ToggleButton(label: String, activeLabel: String, active: Boolean, onClick: () -> Unit, modifier: Modifier) {
    if (active) {
        Button(onClick = onClick, modifier = BigButton.then(modifier)) { Text(activeLabel, fontSize = 18.sp) }
    } else {
        OutlinedButton(onClick = onClick, modifier = BigButton.then(modifier)) { Text(label, fontSize = 18.sp) }
    }
}

@Composable
private fun PeerCard(peer: Peer, actions: ConnectActions) {
    Card(Modifier.fillMaxWidth().testTag("peer_card")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(peer.nickname, style = MaterialTheme.typography.titleLarge)
            Text(peerStatus(peer), modifier = Modifier.testTag("peer_status"))
            if (peer.phase == PeerPhase.READY) {
                Text("Verified ID ${peer.deviceId?.take(8)}  •  RTT ${peer.rttMs?.let { "$it ms" } ?: "—"}")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (peer.phase == PeerPhase.READY) {
                    Button(onClick = actions.ping, modifier = BigButton.weight(1f)) { Text("Ping") }
                }
                OutlinedButton(onClick = { actions.disconnect(peer.endpointId) }, modifier = BigButton.weight(1f)) {
                    Text("Disconnect")
                }
            }
        }
    }
}

/** Never says "reachable" unless the verified link is actually exchanging messages. */
fun peerStatus(peer: Peer): String = when (peer.phase) {
    PeerPhase.REQUESTING -> "Requesting…"
    PeerPhase.CONFIRM_CODE -> "Confirm code ${peer.authDigits}"
    PeerPhase.AWAITING_PEER -> "Waiting for the other phone to confirm…"
    PeerPhase.HANDSHAKING -> "Verifying identity…"
    PeerPhase.READY -> if (peer.responsive) "● Reachable" else "○ Not responding"
}

@Composable
private fun NearbyRow(ep: NearbyEndpoint, onConnect: (String) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(ep.nickname, style = MaterialTheme.typography.titleMedium)
            Text("ID ${ep.shortId} (unverified)", style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.width(8.dp))
        Button(onClick = { onConnect(ep.endpointId) }, modifier = BigButton.testTag("connect_${ep.shortId}")) {
            Text("Connect")
        }
    }
}

@Composable
private fun ConfirmCodeDialog(peer: Peer, actions: ConnectActions) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text("Connect to ${peer.nickname}?") },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Text("Check both phones show the same code:")
                Text(
                    peer.authDigits.orEmpty(),
                    fontSize = 40.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(16.dp).testTag("auth_code"),
                )
            }
        },
        confirmButton = {
            Button(onClick = { actions.confirm(peer.endpointId) }, modifier = BigButton.testTag("code_match")) {
                Text("Codes match")
            }
        },
        dismissButton = {
            TextButton(onClick = { actions.reject(peer.endpointId) }, modifier = BigButton) { Text("Reject") }
        },
    )
}

@Composable
private fun SectionTitle(text: String) =
    Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

@Composable
private fun Banner(text: String, onDismiss: (() -> Unit)? = null, fixLabel: String? = null, onFix: () -> Unit = {}) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, Modifier.weight(1f).testTag("banner"))
            if (fixLabel != null) Button(onClick = onFix, modifier = Modifier.testTag("banner_fix")) { Text(fixLabel) }
            if (onDismiss != null) TextButton(onClick = onDismiss) { Text("OK") }
        }
    }
}
