package com.example.drive_vc.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.provider.Settings
import android.util.Log

/**
 * Best-effort lookup of the local Classic Bluetooth MAC.
 *
 * Third-party apps on Android 6+ normally receive the placeholder
 * `02:00:00:00:00:00` from [BluetoothAdapter.getAddress] because the real
 * address requires the privileged LOCAL_MAC_ADDRESS permission. Callers must
 * treat a null result as "Classic MAC unavailable" and use the BLE L2CAP
 * bridge instead of guessing from a BLE scan address.
 */
object ClassicMacResolver {

    private const val TAG = "ClassicMacResolver"

    @SuppressLint("HardwareIds", "MissingPermission")
    fun resolve(adapter: BluetoothAdapter?, context: Context? = null): String? {
        val fromAdapter = readAdapterAddress(adapter)
        if (RoomAdvertiser.isValidClassicMac(fromAdapter)) {
            return normalize(fromAdapter)
        }

        val fromSettings = readSettingsAddress(context)
        if (RoomAdvertiser.isValidClassicMac(fromSettings)) {
            return normalize(fromSettings)
        }

        Log.i(TAG, "Local Classic Bluetooth MAC is unavailable to this app")
        return null
    }

    fun normalize(address: String?): String? {
        if (address.isNullOrBlank()) return null
        val compact = address.trim().replace("-", ":").uppercase()
        return compact.takeIf { RoomAdvertiser.isValidClassicMac(it) }
    }

    @SuppressLint("HardwareIds", "MissingPermission")
    private fun readAdapterAddress(adapter: BluetoothAdapter?): String? {
        if (adapter == null) return null
        return try {
            adapter.address
        } catch (e: SecurityException) {
            Log.w(TAG, "BluetoothAdapter.address denied", e)
            null
        } catch (e: Exception) {
            Log.w(TAG, "BluetoothAdapter.address failed", e)
            null
        }
    }

    @SuppressLint("HardwareIds")
    private fun readSettingsAddress(context: Context?): String? {
        if (context == null) return null
        return try {
            Settings.Secure.getString(context.contentResolver, "bluetooth_address")
        } catch (e: Exception) {
            Log.w(TAG, "Settings bluetooth_address lookup failed", e)
            null
        }
    }
}
