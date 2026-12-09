package app.walkie.ui

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Test

class NearbyPermissionsTest {
    private val bt = listOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.BLUETOOTH_CONNECT,
    )

    @Test fun oreoNeedsLocationOnly() =
        assertEquals(listOf(Manifest.permission.ACCESS_FINE_LOCATION), NearbyPermissions.required(26))

    @Test fun android12NeedsBluetoothAndLocation() =
        assertEquals(bt + Manifest.permission.ACCESS_FINE_LOCATION, NearbyPermissions.required(31))

    @Test fun android13NeedsBluetoothAndNearbyWifi() =
        assertEquals(bt + Manifest.permission.NEARBY_WIFI_DEVICES, NearbyPermissions.required(33))
}
