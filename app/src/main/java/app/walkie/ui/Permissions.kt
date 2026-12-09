package app.walkie.ui

import android.Manifest
import android.os.Build

/** Runtime permissions Nearby Connections needs on a given API level. */
object NearbyPermissions {

    /** Everything we ask for. Location is requested on ALL versions: Nearby checks it even on Android 13+. */
    fun toRequest(sdkInt: Int = Build.VERSION.SDK_INT): List<String> = buildList {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (sdkInt >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_ADVERTISE)
            add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.NEARBY_WIFI_DEVICES)
    }

    /**
     * The subset that must be granted. On Android 12+ the user may choose "approximate" location,
     * which grants COARSE only — that is enough for Nearby there. Before 12, BLE scanning needs FINE.
     */
    fun essential(sdkInt: Int = Build.VERSION.SDK_INT): List<String> = toRequest(sdkInt).filterNot {
        it == if (sdkInt >= Build.VERSION_CODES.S) Manifest.permission.ACCESS_FINE_LOCATION
        else Manifest.permission.ACCESS_COARSE_LOCATION
    }
}
