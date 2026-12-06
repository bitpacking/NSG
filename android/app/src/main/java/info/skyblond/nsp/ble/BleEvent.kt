package info.skyblond.nsp.ble

import java.util.UUID

sealed class BleEvent {
    data object Connected : BleEvent()
    data object Disconnected : BleEvent()
    data object ServicesDiscovered : BleEvent()
    data object SubscriptionsEnabled : BleEvent()
    data class MtuChanged(val mtu: Int) : BleEvent()
    data class BatteryLevel(val percent: Int) : BleEvent()
    data class CharacteristicValue(val uuid: UUID, val value: ByteArray) : BleEvent()
    data class PairIndication(val data: ByteArray) : BleEvent()
    data class Not1Notification(val data: ByteArray) : BleEvent()
    data class WriteDone(val uuid: UUID, val status: Int) : BleEvent()
    /**
     * [gattStatus] is the structured GATT status when the platform provided one.
     * [connectionStateChange] marks a failed connect/disconnect callback, which is
     * the only error that may be resolved by adopting the advertised device ID.
     */
    data class Error(
        val message: String,
        val gattStatus: Int? = null,
        val connectionStateChange: Boolean = false,
    ) : BleEvent()
}
