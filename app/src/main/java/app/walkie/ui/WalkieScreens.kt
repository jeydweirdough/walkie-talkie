package app.walkie.ui

import android.content.Context
import android.os.BatteryManager
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.walkie.BuildConfig
import app.walkie.group.Channel
import app.walkie.group.GroupPhase
import app.walkie.group.GroupUiState
import app.walkie.group.InviteCode
import app.walkie.group.TxState
import app.walkie.identity.ProfileState
import kotlinx.coroutines.delay

private const val MAX_TALK_SECONDS = 60

@Composable
fun WalkieScreen(state: GroupUiState, vm: MainViewModel, onOpenGroup: () -> Unit) {
    val info = state.info ?: return
    var channelSheet by remember { mutableStateOf(false) }
    val recovering = state.phase == GroupPhase.RECOVERING

    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Header: group, people, status
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(info.name, style = MaterialTheme.typography.titleLarge)
                Text(
                    when {
                        recovering -> "Reconnecting… (attempt ${state.reconnectAttempts})"
                        state.isCoordinator -> "Hosting · ${info.onlineCount} connected"
                        else -> "Connected · ${info.onlineCount} in group"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (recovering) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.testTag("link_status"),
                )
            }
            OutlinedButton(onClick = onOpenGroup, modifier = Modifier.heightIn(min = 48.dp).testTag("open_group")) { Text("Group") }
        }

        // Frequency display + jump controls
        val channel = state.channel
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    JumpButton("◀", "Previous channel", "ch_prev", vm::previousChannel)
                    Column(Modifier.weight(1f).padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(channel?.label ?: "—", fontSize = 40.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
                            modifier = Modifier.testTag("ch_label"))
                        Text(channel?.name.orEmpty(), style = MaterialTheme.typography.titleMedium)
                        Text("${state.listeners(state.channelId)} listening here", style = MaterialTheme.typography.bodySmall)
                    }
                    JumpButton("▶", "Next channel", "ch_next", vm::nextChannel)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { vm.toggleFavorite(state.channelId) }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (state.channelId in state.favorites) "★ Favorite" else "☆ Favorite")
                    }
                    TextButton(onClick = vm::jumpBack, enabled = state.previousChannelId != null, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(state.previousChannelId?.let { "↩ Back to CH %02d".format(it) } ?: "↩ Back")
                    }
                    TextButton(onClick = { channelSheet = true }, modifier = Modifier.heightIn(min = 48.dp).testTag("ch_all")) { Text("All") }
                }
                val favorites = info.channels.filter { it.id in state.favorites }
                if (favorites.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        favorites.forEach { c ->
                            FilledTonalButton(onClick = { vm.tune(c.id) }, modifier = Modifier.heightIn(min = 48.dp)) {
                                Text(c.label + if (state.busy(c.id)) " ●" else "")
                            }
                        }
                    }
                }
            }
        }

        // Activity line
        val incoming = state.incomingSpeaker
        var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
        LaunchedEffect(state.tx) {
            while (state.tx == TxState.TALKING) { now = SystemClock.elapsedRealtime(); delay(250) }
        }
        val talkedSec = state.txStartedAt?.let { ((now - it) / 1000).toInt().coerceAtLeast(0) } ?: 0
        Text(
            when {
                recovering -> "Link lost — finding the group again. Talking is paused."
                state.tx == TxState.TALKING -> "ON AIR  ${talkedSec}s / ${MAX_TALK_SECONDS}s"
                state.tx == TxState.REQUESTING -> "Requesting channel…"
                state.tx == TxState.DENIED -> "Channel busy — wait for ${incoming?.speakerName ?: "the speaker"} to finish"
                incoming != null -> "${incoming.speakerName} is talking"
                else -> "Channel clear · hold to talk"
            },
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
            color = when {
                state.tx == TxState.TALKING -> Color(0xFFFF5252)
                incoming != null -> Accent
                else -> MaterialTheme.colorScheme.onSurface
            },
            modifier = Modifier.testTag("activity"),
        )

        PttButton(
            state = state,
            enabled = !recovering,
            onDown = vm::pttDown,
            onUp = vm::pttUp,
        )
    }

    if (channelSheet) ChannelPicker(state, info.channels, onPick = { vm.tune(it); channelSheet = false }, onDismiss = { channelSheet = false })
}

@Composable
private fun JumpButton(symbol: String, description: String, tag: String, onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick,
        modifier = Modifier.size(64.dp).testTag(tag).semantics { contentDescription = description },
    ) { Text(symbol, fontSize = 22.sp) }
}

@Composable
fun PttButton(state: GroupUiState, enabled: Boolean, onDown: () -> Unit, onUp: () -> Unit) {
    val color = when {
        !enabled -> Color.DarkGray
        state.tx == TxState.TALKING -> Color(0xFFD32F2F)
        state.tx == TxState.REQUESTING -> Color(0xFFFF8F00)
        state.tx == TxState.DENIED || state.incomingSpeaker != null -> Color(0xFF5D4037)
        else -> Color(0xFF2E7D32)
    }
    val label = when {
        state.tx == TxState.TALKING -> "TALKING\nrelease to stop"
        state.tx == TxState.REQUESTING -> "…"
        state.incomingSpeaker != null -> "BUSY"
        else -> "HOLD\nTO TALK"
    }
    Box(
        Modifier
            .padding(top = 8.dp)
            .size(240.dp)
            .background(color, CircleShape)
            .border(6.dp, Color.White.copy(alpha = 0.15f), CircleShape)
            .testTag("ptt")
            .semantics { contentDescription = "Push to talk" }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    awaitFirstDown()
                    onDown()
                    waitForUpOrCancellation()
                    onUp()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
    }
}

@Composable
private fun ChannelPicker(state: GroupUiState, channels: List<Channel>, onPick: (Int) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Channels") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                channels.forEach { c ->
                    val speaker = state.floors.firstOrNull { it.channelId == c.id }
                    OutlinedButton(onClick = { onPick(c.id) }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("pick_${c.id}")) {
                        Column(Modifier.weight(1f)) {
                            Text("${c.label} ${c.name}" + if (c.id == state.channelId) "  (current)" else "")
                            Text(
                                (if (speaker != null) "● ${speaker.speakerName} talking" else "clear") +
                                    " · ${state.listeners(c.id)} here" + if (c.id in state.favorites) " · ★" else "",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
fun GroupScreen(state: GroupUiState, profile: ProfileState, vm: MainViewModel, onBack: () -> Unit) {
    val info = state.info ?: return
    var editing by remember { mutableStateOf<Channel?>(null) }
    var adding by remember { mutableStateOf(false) }
    var showQr by remember { mutableStateOf(false) }
    var confirmLeave by remember { mutableStateOf(false) }

    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(info.name, style = MaterialTheme.typography.headlineSmall)
                Text(
                    (if (info.visibility.name == "OPEN") "Open group" else "Invite only") +
                        if (state.isCreator) " · you created it" else "",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Button(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("Talk") }
        }

        // Invitation
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Label("Invite people")
                val invite = remember(info.inviteToken) { InviteCode(info.groupId, info.name, info.inviteToken, info.inviteExpiresAt) }
                val expired = System.currentTimeMillis() > invite.expiresAt
                if (showQr && !expired) {
                    QrImage(invite.toUri(), Modifier.fillMaxWidth().background(Color.White).padding(8.dp))
                    Text("Valid until ${java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(invite.expiresAt))}. " +
                        "Contains a temporary invite code only — no group keys.", style = MaterialTheme.typography.bodySmall)
                }
                if (expired) Text("The invite expired." + if (state.isCreator) " Make a new one." else " Ask the creator for a new one.",
                    color = MaterialTheme.colorScheme.error)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { showQr = !showQr }, enabled = !expired, modifier = Modifier.heightIn(min = 48.dp).testTag("show_qr")) {
                        Text(if (showQr) "Hide QR" else "Show QR")
                    }
                    if (state.isCreator) OutlinedButton(onClick = vm::rotateInvite, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("New invite (old stops working)")
                    }
                }
            }
        }

        // Participants
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Label("People (${info.onlineCount} connected)")
                info.members.sortedByDescending { it.online }.forEach { m ->
                    val tags = buildList {
                        if (m.deviceId == state.selfId) add("you")
                        if (m.deviceId == info.creatorId) add("creator")
                        if (m.deviceId == info.coordinatorId) add("host")
                    }
                    Text(
                        (if (m.online) "● " else "○ ") + m.nickname +
                            (if (tags.isNotEmpty()) " (${tags.joinToString()})" else "") +
                            (if (m.online) " · " + (info.channel(m.channelId)?.label ?: "") else " · not connected"),
                        color = if (m.online) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline,
                    )
                }
            }
        }

        // Channels
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Label("Channels")
                info.channels.forEach { c ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${c.label} ${c.name}" + if (state.busy(c.id)) "  ●" else "", Modifier.weight(1f))
                        if (state.isCreator) {
                            TextButton(onClick = { editing = c }) { Text("Rename") }
                            TextButton(onClick = { vm.removeChannel(c.id) }, enabled = info.channels.size > 1) { Text("Remove") }
                        }
                    }
                }
                if (state.isCreator) OutlinedButton(onClick = { adding = true }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Add channel") }
                else Text("Only the creator can change channels.", style = MaterialTheme.typography.bodySmall)
            }
        }

        // Settings
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Label("Sound")
                ToggleRow("Beeps when talk starts/ends", profile.cues) { vm.setCues(it) }
                ToggleRow("Vibrate", profile.vibrate) { vm.setVibrate(it) }
            }
        }

        if (BuildConfig.DEBUG) DiagnosticsPanel(state, vm)

        OutlinedButton(onClick = { confirmLeave = true }, modifier = BigButton.fillMaxWidth().testTag("leave")) {
            Text("Leave group", color = MaterialTheme.colorScheme.error)
        }
        Spacer(Modifier.heightIn(min = 24.dp))
    }

    editing?.let { c ->
        NameDialog("Rename ${c.label}", c.name, onDone = { vm.renameChannel(c.id, it); editing = null }, onDismiss = { editing = null })
    }
    if (adding) NameDialog("New channel", "", onDone = { vm.addChannel(it); adding = false }, onDismiss = { adding = false })
    if (confirmLeave) AlertDialog(
        onDismissRequest = { confirmLeave = false },
        title = { Text("Leave ${info.name}?") },
        text = { Text(if (state.isCoordinator) "You're hosting. Another member will take over automatically." else "You can rejoin from the home screen.") },
        confirmButton = { Button(onClick = { confirmLeave = false; vm.leave(); onBack() }) { Text("Leave") } },
        dismissButton = { TextButton(onClick = { confirmLeave = false }) { Text("Stay") } },
    )
}

@Composable
private fun ToggleRow(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(value, onChange)
    }
}

@Composable
private fun NameDialog(title: String, initial: String, onDone: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(text, { text = it.take(20) }, singleLine = true, label = { Text("Name") }) },
        confirmButton = { Button(onClick = { onDone(text) }, enabled = text.isNotBlank()) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun Label(text: String) = Text(text, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)

private const val UNAVAILABLE = "unavailable"

/** Debug-only diagnostics. Anything not measured is reported as unavailable, never estimated. */
@Composable
fun DiagnosticsPanel(state: GroupUiState, vm: MainViewModel) {
    var expanded by remember { mutableStateOf(false) }
    val link by vm.link.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var tick by remember { mutableLongStateOf(0) }
    LaunchedEffect(expanded) { while (expanded) { tick++; delay(1_000) } }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide diagnostics" else "Diagnostics (debug build)") }
            if (!expanded) return@Column
            if (tick < 0) return@Column // recompose every second while open
            val voice = vm.voiceStats()
            val info = state.info
            val lines = buildList {
                add("build ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                add("phase ${state.phase} role=${if (state.isCoordinator) "coordinator" else "member"} epoch=${info?.epoch}")
                add("radio adv=${link.advertising} disc=${link.discovering}")
                add("linked peers ${link.peers.count { it.ready }}/${link.peers.size}")
                link.peers.forEach {
                    add("  ${it.nickname ?: it.endpointId} ${if (it.ready) "secure" else "handshaking"} rtt=" +
                        (it.rttMs?.let { r -> "${r}ms (one-way ≈${r / 2}ms)" } ?: UNAVAILABLE) + " pingGaps=${it.pingGaps}")
                }
                add("frequency ${state.channel?.label} ${state.channel?.name} floors=${state.floors.size}")
                add("encoder ${voice.encoder}")
                add("last TX bitrate " + (state.lastTxBitrate?.let { "${it / 1000} kbps" } ?: UNAVAILABLE))
                add("frames sent=${state.sentFrames} recv=${state.receivedFrames} relayed=${state.relayedFrames}")
                add("jitter buf=${voice.bufferedFrames} played=${voice.framesPlayed} late=${voice.lateOrStale} gaps=${voice.missing} overflow=${voice.overflow}")
                add("route ${voice.route}")
                add("effects ${voice.effects}")
                add("reconnect attempts ${state.reconnectAttempts}")
                add("memory ${memorySummary()}")
                add("battery ${batterySummary(context)}")
            }
            lines.forEach { Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
            Text("log:", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
            link.log.asReversed().forEach { Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

private fun memorySummary(): String {
    val rt = Runtime.getRuntime()
    return "heap ${(rt.totalMemory() - rt.freeMemory()) / 1_048_576}MB / ${rt.maxMemory() / 1_048_576}MB"
}

private fun batterySummary(context: Context): String {
    val bm = context.getSystemService(BatteryManager::class.java) ?: return UNAVAILABLE
    val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    return if (pct in 0..100) "$pct%" + if (bm.isCharging) " charging" else "" else UNAVAILABLE
}
