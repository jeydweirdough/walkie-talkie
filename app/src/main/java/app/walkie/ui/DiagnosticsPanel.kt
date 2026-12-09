package app.walkie.ui

import android.content.Context
import android.os.BatteryManager
import android.os.Debug
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.walkie.BuildConfig
import app.walkie.link.LinkState
import app.walkie.link.PeerPhase
import kotlinx.coroutines.delay

private const val UNAVAILABLE = "unavailable"

/** Debug-only diagnostics. Metrics that do not exist yet are reported as unavailable, never faked. */
@Composable
fun DiagnosticsPanel(state: LinkState) {
    var expanded by remember { mutableStateOf(false) }
    val context = LocalContext.current
    var memory by remember { mutableStateOf(UNAVAILABLE) }
    var battery by remember { mutableStateOf(UNAVAILABLE) }

    LaunchedEffect(expanded) {
        while (expanded) {
            memory = memorySummary()
            battery = batterySummary(context)
            delay(2_000)
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            TextButton(onClick = { expanded = !expanded }) {
                Text(if (expanded) "Hide diagnostics" else "Show diagnostics (debug)")
            }
            if (!expanded) return@Column
            val ready = state.peers.filter { it.phase == PeerPhase.READY }
            val lines = buildList {
                add("build: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) ${BuildConfig.BUILD_TYPE}")
                add("connection: " + connectionSummary(state))
                add("reachable peers: ${state.peers.count { it.reachable }} / linked ${ready.size}")
                ready.forEach {
                    add(
                        "  ${it.nickname}: rtt=${it.rttMs?.let { r -> "${r}ms" } ?: UNAVAILABLE} " +
                            "ping=${it.pongsReceived}/${it.pingsSent} gaps=${it.seqGaps}"
                    )
                }
                add("active frequency: $UNAVAILABLE (not implemented in this phase)")
                add("audio bitrate: $UNAVAILABLE (audio not implemented in this phase)")
                add("reconnect attempts: ${state.reconnectAttempts}")
                add("memory: $memory")
                add("battery: $battery")
            }
            lines.forEach { Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
            Text("log:", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
            state.log.asReversed().forEach {
                Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

private fun connectionSummary(state: LinkState): String = buildList {
    if (state.advertising) add("hosting")
    if (state.discovering) add("finding(${state.nearby.size})")
    state.peers.groupBy { it.phase }.forEach { (phase, peers) -> add("${phase.name.lowercase()}=${peers.size}") }
}.ifEmpty { listOf("idle") }.joinToString(" ")

private fun memorySummary(): String {
    val rt = Runtime.getRuntime()
    val heapMb = (rt.totalMemory() - rt.freeMemory()) / 1_048_576.0
    val nativeMb = Debug.getNativeHeapAllocatedSize() / 1_048_576.0
    return "java %.1f MB, native %.1f MB".format(heapMb, nativeMb)
}

private fun batterySummary(context: Context): String {
    val bm = context.getSystemService(BatteryManager::class.java) ?: return UNAVAILABLE
    val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    val microAmps = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
    val level = if (pct in 0..100) "$pct%" else UNAVAILABLE
    val current = if (microAmps != Int.MIN_VALUE && microAmps != 0) "${microAmps / 1000} mA" else UNAVAILABLE
    return "level $level, current $current" + if (bm.isCharging) " (charging)" else ""
}
