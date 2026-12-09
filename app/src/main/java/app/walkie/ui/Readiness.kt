package app.walkie.ui

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/** Everything the phone must have switched on before Nearby can host or find. */
data class Readiness(
    val missingPermissions: List<String>,
    val bluetoothOn: Boolean,
    val locationOn: Boolean,
    /** Recommended (faster, longer range) but not required: Bluetooth alone works. */
    val wifiOn: Boolean,
) {
    val ready: Boolean get() = missingPermissions.isEmpty() && bluetoothOn && locationOn
}

fun checkReadiness(context: Context): Readiness {
    val missing = NearbyPermissions.essential().filter {
        ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
    }
    val bluetooth = context.getSystemService(BluetoothManager::class.java)?.adapter
    val location = context.getSystemService(LocationManager::class.java)
    val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    return Readiness(
        missingPermissions = missing,
        bluetoothOn = bluetooth?.isEnabled == true,
        locationOn = location != null && LocationManagerCompat.isLocationEnabled(location),
        wifiOn = wifi?.isWifiEnabled == true,
    )
}

/**
 * Checklist shown before Host/Find when the phone is not ready. Each row has a one-tap fix.
 * Re-checks whenever the user comes back from a system screen, and runs [onReady] automatically
 * once everything required is on.
 */
@Composable
fun SetupDialog(onReady: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val readiness = remember(tick) { checkReadiness(context) }
    var askedPermissions by remember { mutableStateOf(false) }

    // Re-check when returning from Settings / system dialogs.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) tick++ }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(readiness) { if (readiness.ready) onReady() }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        askedPermissions = true
        tick++
    }
    val bluetoothLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { tick++ }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Get ready to connect") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("No internet or mobile data needed — just these:", style = MaterialTheme.typography.bodyMedium)
                SetupRow(
                    label = "Nearby & microphone permissions",
                    ok = readiness.missingPermissions.isEmpty(),
                    fixLabel = if (askedPermissions) "Open settings" else "Allow",
                    tag = "setup_permissions",
                ) {
                    if (askedPermissions) openAppSettings(context)
                    else permissionLauncher.launch(NearbyPermissions.toRequest().toTypedArray())
                }
                SetupRow("Bluetooth", readiness.bluetoothOn, "Turn on", "setup_bluetooth") {
                    // Needs BLUETOOTH_CONNECT on Android 12+, so permissions come first.
                    if (readiness.missingPermissions.isEmpty()) {
                        launchSafely(context) { bluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
                    } else {
                        permissionLauncher.launch(NearbyPermissions.toRequest().toTypedArray())
                    }
                }
                SetupRow("Location", readiness.locationOn, "Turn on", "setup_location") {
                    launchSafely(context) { context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
                }
                SetupRow("Wi-Fi (recommended)", readiness.wifiOn, "Turn on", "setup_wifi", required = false) {
                    val action = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_WIFI
                    else Settings.ACTION_WIFI_SETTINGS
                    launchSafely(context) { context.startActivity(Intent(action)) }
                }
                if (readiness.ready && !readiness.wifiOn) {
                    Text("Wi-Fi is off: connecting over Bluetooth only (shorter range).", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(onClick = onReady, enabled = readiness.ready, modifier = Modifier.heightIn(min = 56.dp)) { Text("Continue") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun SetupRow(
    label: String,
    ok: Boolean,
    fixLabel: String,
    tag: String,
    required: Boolean = true,
    onFix: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().testTag(tag), verticalAlignment = Alignment.CenterVertically) {
        val mark = when {
            ok -> "✓"
            required -> "✗"
            else -> "–"
        }
        Text("$mark  $label", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        if (!ok) OutlinedButton(onClick = onFix, modifier = Modifier.heightIn(min = 48.dp)) { Text(fixLabel) }
    }
}

private fun openAppSettings(context: Context) = launchSafely(context) {
    context.startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
    )
}

@SuppressLint("MissingPermission")
private inline fun launchSafely(context: Context, block: () -> Unit) {
    try {
        block()
    } catch (e: ActivityNotFoundException) {
        context.startActivity(Intent(Settings.ACTION_SETTINGS))
    } catch (e: SecurityException) {
        context.startActivity(Intent(Settings.ACTION_SETTINGS))
    }
}
