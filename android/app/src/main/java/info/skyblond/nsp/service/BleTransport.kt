package info.skyblond.nsp.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import info.skyblond.nsp.ble.CameraBleManager

/** Owns the GATT manager lifecycle so callers only issue commands. */
@SuppressLint("MissingPermission")
class BleTransport(
    private val context: Context,
    private val listener: CameraBleManager.BleListener
) {
    private var manager: CameraBleManager? = null

    val isConnected: Boolean get() = manager?.isConnected == true

    /** Replaces any previous link with a fresh connection to [device]. */
    fun connect(device: BluetoothDevice, knock: Boolean = false) {
        close()
        manager = CameraBleManager(context, listener).also { it.connect(device, knock) }
    }

    fun prepare() {
        manager?.prepare()
    }

    fun disconnect() {
        manager?.disconnect()
    }

    fun close() {
        manager?.close()
        manager = null
    }

    fun writePair(bytes: ByteArray) {
        manager?.writePairMessage(bytes)
    }

    fun writeId(bytes: ByteArray) {
        manager?.writeId(bytes)
    }

    fun writeGeo(bytes: ByteArray): Boolean = manager?.writeGeo(bytes) ?: false

    fun writeTime(bytes: ByteArray): Boolean = manager?.writeTime(bytes) ?: false

    fun readBattery(): Boolean = manager?.readBattery() ?: false

    fun readCameraInfo() {
        manager?.readCameraInfo()
    }
}
