package com.baraabar.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.provider.Settings
import java.util.UUID

/** Identifiers of the Baraabar GATT service (design §6, GATT). Fixed forever: they're how phones find each other. */
object BleUuids {
    val SERVICE: UUID = UUID.fromString("b4a7d1e2-3c5f-4e8a-9b0d-6f1c2e3a4b50")

    /** Central → peripheral frames, written with response. */
    val RX: UUID = UUID.fromString("b4a7d1e2-3c5f-4e8a-9b0d-6f1c2e3a4b51")

    /** Peripheral → central frames, as notifications. */
    val TX: UUID = UUID.fromString("b4a7d1e2-3c5f-4e8a-9b0d-6f1c2e3a4b52")

    /** Standard Client Characteristic Configuration descriptor. */
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val REQUESTED_MTU = 517
    const val DEFAULT_MTU = 23
    const val ATT_HEADER_BYTES = 3
}

/** Everything that must be true before BLE sync can run, for the screen that explains what's missing. */
data class BleReadiness(
    val hasBle: Boolean,
    /** Runtime permissions not yet granted. */
    val missingPermissions: List<String>,
    val bluetoothOn: Boolean,
    /** Android 8–11 only: scans return nothing while location services are off. */
    val locationServicesOff: Boolean,
    /** False on phones without BLE advertising: they can still find others, but can't be found. */
    val canAdvertise: Boolean,
) {
    val ready: Boolean get() = hasBle && missingPermissions.isEmpty() && bluetoothOn && !locationServicesOff
}

object BleEnvironment {
    /**
     * Runtime permissions to request (design §8). On Android 8–11, BLUETOOTH
     * and BLUETOOTH_ADMIN are granted at install; only location needs asking,
     * because the platform requires it for scanning there. Fine location is
     * what scanning needs from Android 10, and it must be asked for with coarse.
     */
    @SuppressLint("InlinedApi") // The Android 12 permission names are only returned when sdkInt >= 31.
    fun requiredPermissions(sdkInt: Int = Build.VERSION.SDK_INT): List<String> =
        if (sdkInt >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
        }

    /** True where scanning needs location services switched on (Android 8–11). */
    fun needsLocationServices(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt < Build.VERSION_CODES.S

    fun check(context: Context): BleReadiness {
        val hasBle = context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
        val missing = requiredPermissions().filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        val on = runCatching { adapter?.isEnabled == true }.getOrDefault(false)
        val canAdvertise = on && runCatching { adapter?.isMultipleAdvertisementSupported == true }.getOrDefault(false)
        return BleReadiness(
            hasBle = hasBle && adapter != null,
            missingPermissions = missing,
            bluetoothOn = on,
            locationServicesOff = needsLocationServices() && !isLocationEnabled(context),
            canAdvertise = canAdvertise,
        )
    }

    private fun isLocationEnabled(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            context.getSystemService(LocationManager::class.java)?.isLocationEnabled == true
        } else {
            @Suppress("DEPRECATION")
            Settings.Secure.getInt(context.contentResolver, Settings.Secure.LOCATION_MODE, Settings.Secure.LOCATION_MODE_OFF) !=
                Settings.Secure.LOCATION_MODE_OFF
        }
}
