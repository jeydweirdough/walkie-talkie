package app.walkie.ui

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NearbyPermissionsTest {
    private val location = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    private val mic = Manifest.permission.RECORD_AUDIO
    private val notify = Manifest.permission.POST_NOTIFICATIONS
    private val bt = listOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.BLUETOOTH_CONNECT,
    )

    @Test fun locationIsRequestedOnEveryVersion() {
        listOf(26, 29, 31, 33, 34, 35).forEach { sdk ->
            assertTrue("sdk $sdk", NearbyPermissions.toRequest(sdk).containsAll(location))
        }
    }

    @Test fun oreoNeedsFineLocation() {
        assertEquals(location + mic, NearbyPermissions.toRequest(26))
        assertEquals(listOf(Manifest.permission.ACCESS_FINE_LOCATION, mic), NearbyPermissions.essential(26))
    }

    @Test fun android12AcceptsApproximateLocation() {
        assertEquals(location + bt + mic, NearbyPermissions.toRequest(31))
        assertEquals(listOf(Manifest.permission.ACCESS_COARSE_LOCATION) + bt + mic, NearbyPermissions.essential(31))
    }

    @Test fun android13AddsNearbyWifi() {
        assertEquals(location + bt + Manifest.permission.NEARBY_WIFI_DEVICES + mic + notify, NearbyPermissions.toRequest(33))
        assertEquals(
            listOf(Manifest.permission.ACCESS_COARSE_LOCATION) + bt + Manifest.permission.NEARBY_WIFI_DEVICES + mic,
            NearbyPermissions.essential(33),
        )
    }
}
