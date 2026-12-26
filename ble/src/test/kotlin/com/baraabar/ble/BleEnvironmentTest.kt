package com.baraabar.ble

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The permission rules of design §8; the BLE radio itself can only be checked on phones. */
class BleEnvironmentTest {
    @Test
    fun `android 12 and later ask for nearby devices and never location`() {
        for (sdk in 31..35) {
            val p = BleEnvironment.requiredPermissions(sdk)
            assertEquals(setOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT), p.toSet())
            assertFalse(Manifest.permission.ACCESS_FINE_LOCATION in p)
            assertFalse(BleEnvironment.needsLocationServices(sdk))
        }
    }

    @Test
    fun `android 8 to 11 ask only for location, which scanning requires there`() {
        for (sdk in 26..30) {
            assertEquals(
                listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION),
                BleEnvironment.requiredPermissions(sdk),
            )
            assertTrue(BleEnvironment.needsLocationServices(sdk))
        }
    }

    @Test
    fun `service UUIDs are distinct`() {
        assertEquals(3, setOf(BleUuids.SERVICE, BleUuids.RX, BleUuids.TX).size)
        assertEquals(514, BleUuids.REQUESTED_MTU - BleUuids.ATT_HEADER_BYTES)
    }
}
