package app.walkie.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.walkie.BuildConfig
import app.walkie.group.GroupPhase
import app.walkie.group.InviteCode
import app.walkie.group.RadarEntry
import app.walkie.group.SavedGroup
import app.walkie.identity.Nickname
import kotlin.math.cos
import kotlin.math.sin

internal val BigButton = Modifier.heightIn(min = 64.dp)
internal val Accent = Color(0xFFFFB300)

enum class Screen { HOME, RADAR, SCAN, GROUP }

@Composable
fun WalkieRoot(vm: MainViewModel) {
    val profile by vm.profile.collectAsStateWithLifecycle()
    val group by vm.group.collectAsStateWithLifecycle()
    val saved by vm.saved.collectAsStateWithLifecycle()
    val update by vm.update.collectAsStateWithLifecycle()
    var editingNickname by rememberSaveable { mutableStateOf(false) }
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }

    val context = LocalContext.current
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun whenReady(action: () -> Unit) {
        if (checkReadiness(context).ready) action() else pendingAction = action
    }
    pendingAction?.let { action ->
        SetupDialog(
            onReady = { pendingAction = null; vm.clearMessage(); action() },
            onDismiss = { pendingAction = null },
        )
    }

    val inSession = group.phase == GroupPhase.JOINED || group.phase == GroupPhase.RECOVERING
    BackHandler(enabled = screen != Screen.HOME) {
        if (screen == Screen.RADAR) vm.stopRadar()
        screen = Screen.HOME
    }

    MaterialTheme(colorScheme = darkColorScheme(primary = Accent, onPrimary = Color.Black)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().padding(16.dp)) {
                group.message?.let { msg ->
                    Banner(
                        text = msg,
                        fixLabel = if (group.radioProblem) "Fix" else null,
                        onFix = { pendingAction = {} },
                        onDismiss = vm::clearMessage,
                    )
                }
                when {
                    !profile.loaded -> Unit
                    profile.nickname == null || editingNickname -> NicknameScreen(
                        initial = profile.nickname.orEmpty(),
                        onSave = { vm.saveNickname(it); editingNickname = false },
                    )
                    inSession && screen == Screen.GROUP -> GroupScreen(
                        state = group,
                        profile = profile,
                        vm = vm,
                        onBack = { screen = Screen.HOME },
                    )
                    inSession -> WalkieScreen(state = group, vm = vm, onOpenGroup = { screen = Screen.GROUP })
                    group.phase == GroupPhase.CONNECTING -> ConnectingScreen(group.joiningName.orEmpty(), onCancel = vm::leave)
                    screen == Screen.RADAR -> RadarScreen(
                        entries = group.radar,
                        scanning = group.scanning,
                        onJoin = { vm.join(it) },
                        onScan = { vm.stopRadar(); screen = Screen.SCAN },
                        onBack = { vm.stopRadar(); screen = Screen.HOME },
                    )
                    screen == Screen.SCAN -> ScanScreen(
                        onInvite = { code -> screen = Screen.HOME; whenReady { vm.joinWithInvite(code) } },
                        onBack = { screen = Screen.HOME },
                    )
                    else -> HomeScreen(
                        nickname = profile.nickname!!,
                        saved = saved,
                        onEditNickname = { editingNickname = true },
                        onScan = { screen = Screen.SCAN },
                        onRadar = { whenReady { vm.startRadar(); screen = Screen.RADAR } },
                        onCreate = { name, inviteOnly -> whenReady { vm.createGroup(name, inviteOnly) } },
                        onRejoin = { id -> whenReady { vm.rejoin(id) } },
                        onHost = { id -> whenReady { vm.hostSaved(id) } },
                        onForget = vm::forget,
                        footer = {
                            if (vm.updatesEnabled) {
                                UpdateCard(update, UpdateActions(vm::checkForUpdates, vm::downloadUpdate, vm::installUpdate))
                                VersionFooter(BuildConfig.VERSION_NAME, update, vm::checkForUpdates)
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
fun Banner(text: String, fixLabel: String?, onFix: () -> Unit, onDismiss: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(bottom = 8.dp).testTag("banner")) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            if (fixLabel != null) TextButton(onClick = onFix) { Text(fixLabel) }
            TextButton(onClick = onDismiss) { Text("OK") }
        }
    }
}

@Composable
fun NicknameScreen(initial: String, onSave: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial) }
    val valid = Nickname.normalize(text) != null
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("Walkie", style = MaterialTheme.typography.headlineLarge)
        Text("Open. Connect. Talk. Pick a name others will see — no account, no internet.")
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

@Composable
fun HomeScreen(
    nickname: String,
    saved: List<SavedGroup>,
    onEditNickname: () -> Unit,
    onScan: () -> Unit,
    onRadar: () -> Unit,
    onCreate: (String, Boolean) -> Unit,
    onRejoin: (String) -> Unit,
    onHost: (String) -> Unit,
    onForget: (String) -> Unit,
    footer: @Composable () -> Unit = {},
) {
    var creating by remember { mutableStateOf(false) }
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Walkie", style = MaterialTheme.typography.headlineLarge)
                Text("You are $nickname", style = MaterialTheme.typography.bodyMedium)
            }
            TextButton(onClick = onEditNickname, modifier = Modifier.testTag("edit_nickname")) { Text("Change name") }
        }
        Button(onClick = onScan, modifier = BigButton.fillMaxWidth().testTag("home_scan")) { Text("Scan QR invite", fontSize = 18.sp) }
        Button(onClick = onRadar, modifier = BigButton.fillMaxWidth().testTag("home_radar")) {
            Text("Radar — find groups nearby", fontSize = 18.sp)
        }
        OutlinedButton(onClick = { creating = true }, modifier = BigButton.fillMaxWidth().testTag("home_create")) {
            Text("Create a group", fontSize = 18.sp)
        }
        if (saved.isNotEmpty()) {
            Text("Your groups", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
            saved.forEach { g ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(g.info.name, style = MaterialTheme.typography.titleMedium)
                        Text("${g.info.members.size} people · ${g.info.channels.size} channels", style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { onRejoin(g.info.groupId) }, modifier = Modifier.testTag("rejoin_${g.info.groupId.take(6)}")) {
                                Text("Rejoin")
                            }
                            OutlinedButton(onClick = { onHost(g.info.groupId) }) { Text("Host here") }
                            TextButton(onClick = { onForget(g.info.groupId) }) { Text("Forget") }
                        }
                    }
                }
            }
        }
        footer()
    }
    if (creating) CreateGroupDialog(onCreate = { n, i -> creating = false; onCreate(n, i) }, onDismiss = { creating = false })
}

@Composable
fun CreateGroupDialog(onCreate: (String, Boolean) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var inviteOnly by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New group") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    name, { name = it.take(24) }, label = { Text("Group name") }, singleLine = true,
                    modifier = Modifier.testTag("group_name"),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Invite only")
                        Text(
                            if (inviteOnly) "People need your QR code to join" else "Anyone nearby can join from the radar",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(inviteOnly, { inviteOnly = it }, modifier = Modifier.testTag("invite_only"))
                }
                Text(
                    "Starts with 5 channels (General, Speakers, Technical, Production, Security). You can edit them later.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            Button(onClick = { onCreate(name, inviteOnly) }, modifier = Modifier.testTag("create_confirm")) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun ConnectingScreen(name: String, onCancel: () -> Unit) {
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        RadarSweep(Modifier.size(200.dp))
        Text("Joining $name…", style = MaterialTheme.typography.titleLarge)
        Text("Looking for the group and checking identities. Not connected yet.", style = MaterialTheme.typography.bodyMedium)
        OutlinedButton(onClick = onCancel, modifier = BigButton.fillMaxWidth()) { Text("Cancel") }
    }
}

@Composable
fun RadarScreen(
    entries: List<RadarEntry>,
    scanning: Boolean,
    onJoin: (RadarEntry) -> Unit,
    onScan: () -> Unit,
    onBack: () -> Unit,
) {
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Radar", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = onBack) { Text("Done") }
        }
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            RadarSweep(Modifier.size(180.dp), active = scanning)
        }
        Text(
            if (entries.isEmpty()) "Searching for groups nearby… Distance and direction aren't measured, so they aren't shown."
            else "${entries.size} group(s) heard by this phone's radios. Distance isn't measured.",
            style = MaterialTheme.typography.bodySmall,
        )
        entries.forEach { e ->
            Card(Modifier.fillMaxWidth().testTag("radar_${e.groupPrefix}")) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(e.name, style = MaterialTheme.typography.titleMedium)
                        Text(
                            when {
                                e.known -> "You're a member · host advertising"
                                e.open -> "Open · anyone can join · host advertising"
                                else -> "Invite only · needs a QR code"
                            },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (e.open || e.known) {
                        Button(onClick = { onJoin(e) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (e.known) "Rejoin" else "Join") }
                    } else {
                        OutlinedButton(onClick = onScan, modifier = Modifier.heightIn(min = 48.dp)) { Text("Scan QR") }
                    }
                }
            }
        }
    }
}

@Composable
fun RadarSweep(modifier: Modifier = Modifier, active: Boolean = true) {
    val transition = rememberInfiniteTransition(label = "sweep")
    val angle by transition.animateFloat(
        0f, 360f, infiniteRepeatable(tween(2_400, easing = LinearEasing), RepeatMode.Restart), label = "angle",
    )
    val ring = MaterialTheme.colorScheme.outline
    Canvas(modifier) {
        val r = size.minDimension / 2
        listOf(1f, 0.66f, 0.33f).forEach { drawCircle(ring, r * it, style = Stroke(2f)) }
        if (active) {
            val rad = Math.toRadians(angle.toDouble())
            drawLine(Accent, center, center + Offset((r * cos(rad)).toFloat(), (r * sin(rad)).toFloat()), 6f)
        }
        drawCircle(Accent, 8f)
    }
}

@Composable
fun ScanScreen(onInvite: (InviteCode) -> Unit, onBack: () -> Unit) {
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Scan invite", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = onBack) { Text("Cancel") }
        }
        Text("Point the camera at the QR code on a group member's phone. Works offline.")
        val err = error
        if (err != null) {
            Text(err, color = MaterialTheme.colorScheme.error)
            Button(onClick = { error = null; attempt++ }) { Text("Try again") }
        } else {
            key(attempt) {
                QrScanner(onResult = { text ->
                    val code = InviteCode.parse(text)
                    when {
                        code == null -> error = "That's not a Walkie invitation."
                        System.currentTimeMillis() > code.expiresAt -> error = "That invite has expired. Ask for a fresh one."
                        else -> onInvite(code)
                    }
                })
            }
        }
    }
}
