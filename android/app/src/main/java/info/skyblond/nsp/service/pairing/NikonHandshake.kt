package info.skyblond.nsp.service.pairing

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.content.Context
import android.util.Log
import info.skyblond.nsp.R
import info.skyblond.nsp.ble.CameraBleManager
import info.skyblond.nsp.ble.protocol.NikonPairingEngine
import info.skyblond.nsp.ble.protocol.PairingMessage
import info.skyblond.nsp.data.PairedCamera
import info.skyblond.nsp.data.SettingsRepository
import info.skyblond.nsp.service.ConnectionState
import info.skyblond.nsp.service.toHex
import info.skyblond.nsp.service.toHexString
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val TAG = "NikonHandshake"

/**
 * Runs the smart-device handshake over an already subscribed GATT link: send stage 1,
 * verify the camera's stage 2 and answer with stage 3, then wait for the camera's
 * final 01 00 notification and write the controller name. Bonding and camera
 * persistence are left to the caller.
 */
class NikonHandshake(
    private val context: Context,
    private val scope: CoroutineScope,
    private val settings: SettingsRepository,
    private val host: Host
) {
    /** Everything the handshake needs from the connection that owns it. */
    interface Host {
        fun currentSavedCamera(): PairedCamera?
        fun currentAdoptedDeviceId(): Long?
        fun currentControllerName(): String
        fun isAutoExtracting(): Boolean
        fun currentReconnectRetryCount(): Int

        /** Counts one connection-level retry and returns the new total. */
        fun bumpReconnectRetryCount(): Int
        fun linkBondState(): Int
        fun writePair(bytes: ByteArray)
        fun writeId(bytes: ByteArray)
        fun isLinkConnected(): Boolean

        /** True once the link's services are discovered and notifications are enabled. */
        fun isLinkReady(): Boolean
        fun reconnectLink()
        fun updateState(state: ConnectionState)
        fun log(message: String)
        fun onAutoExtractAccepted()
        fun onAutoExtractCandidateRejected()
        fun onHandshakeFinished()

        /**
         * Called when the camera rejected the stage-1 identity after all retries.
         * Returns true when the host started recovering the identity, so the
         * handshake must not report a terminal error.
         */
        fun onPairingIdentityRejected(): Boolean
    }

    private val pairingEngine = NikonPairingEngine()
    private var currentStage1: PairingMessage? = null
    private var step = 0
    private var stage1RetryCount = 0
    private var stage1RetryJob: Job? = null
    private var idWriteTimeoutJob: Job? = null

    /** The stage 1 message, which carries the identity the camera accepted. */
    val stage1: PairingMessage? get() = currentStage1

    /** True once the controller name was written and the handshake produced its result. */
    val isFinished: Boolean get() = step >= 5

    /** Clears all handshake progress after the link died or the user disconnected. */
    fun reset() {
        idWriteTimeoutJob?.cancel()
        idWriteTimeoutJob = null
        stage1RetryJob?.cancel()
        stage1RetryJob = null
        currentStage1 = null
        step = 0
        stage1RetryCount = 0
    }

    /** Gives a new link one fresh stage-1 retry. */
    fun resetStage1Attempts() {
        stage1RetryCount = 0
    }

    fun begin() {
        // A new link calls begin() once its subscriptions are enabled; that supersedes
        // any stage-1 retry scheduled for the previous link.
        stage1RetryJob?.cancel()
        stage1RetryJob = null
        // The controller name is written only after the camera authenticated this
        // device; writing it earlier is rejected with status 128.
        sendStage1()
    }

    private fun sendStage1() {
        Log.d(TAG, "sendStage1")
        // Priority: manually fixed identity > camera-advertised identity > saved
        // identity > a fresh random one. The camera only accepts a write whose
        // identity matches its stored pairing record.
        val fixedIdentity = settings.fixedIdentity()
        val override = fixedIdentity?.device ?: host.currentAdoptedDeviceId()
        currentStage1 = pairingEngine.createStage1(
            host.currentSavedCamera(),
            deviceOverride = override,
            nonceOverride = fixedIdentity?.nonce
        )
        step = 1
        currentStage1?.let {
            Log.d(
                TAG,
                "sendStage1: timestamp=${it.timestamp.toHexString()} " +
                    "device=${it.device.toHexString()} nonce=${it.nonce.toHexString()} override=$override"
            )
            host.writePair(it.encode())
        }
        if (override != null) {
            host.log(context.getString(R.string.log_stage1_sent_fixed_id, override))
        } else {
            host.log(context.getString(R.string.log_stage1_sent))
        }
    }

    fun onPairIndication(data: ByteArray) {
        Log.d(TAG, "onPairIndication: step=$step data=${data.toHex()}")
        when (step) {
            1 -> {
                if (host.isAutoExtracting()) {
                    // Stage 2 is the camera's acceptance of this candidate identity.
                    host.onAutoExtractAccepted()
                }
                val stage2 = PairingMessage.decode(data)
                Log.d(
                    TAG,
                    "Received stage 2: timestamp=${stage2.timestamp.toHexString()} " +
                        "device=${stage2.device.toHexString()} nonce=${stage2.nonce.toHexString()}"
                )
                val stage3 = pairingEngine.verifyStage2AndBuildStage3(
                    currentStage1 ?: return,
                    stage2
                )
                if (stage3 == null) {
                    Log.e(TAG, "Salt verification failed - handshake aborted")
                    host.log(context.getString(R.string.log_salt_verification_failed))
                    host.updateState(ConnectionState.Error("Blowfish salt mismatch"))
                    return
                }
                Log.d(
                    TAG,
                    "Sending stage 3: device=${stage3.device.toHexString()} " +
                        "nonce=${stage3.nonce.toHexString()}"
                )
                host.writePair(stage3.encode())
                step = 2
                host.log(context.getString(R.string.log_stage3_sent))
            }

            2 -> {
                val stage4 = PairingMessage.decode(data)
                val serial = pairingEngine.extractSerial(stage4)
                Log.d(
                    TAG,
                    "Received stage 4: serial='$serial' " +
                        "timestamp=${stage4.timestamp.toHexString()} raw=${data.toHex()}"
                )
                host.log(context.getString(R.string.log_camera_serial, serial))
                // The smart-device flow sends no stage 5. The camera normally answers
                // with 01 00 on NOT1; if that does not arrive, write the name anyway
                // instead of hanging.
                step = 3
                idWriteTimeoutJob?.cancel()
                idWriteTimeoutJob = scope.launch {
                    delay(3_000)
                    if (step != 3) return@launch
                    Log.d(TAG, "No NOT1 success after stage 4, writing controller ID anyway")
                    writeControllerId()
                }
                Log.d(TAG, "Waiting for final OK on NOT1 before writing ID")
            }

            else -> {
                Log.w(TAG, "Unexpected PAIR indication in step $step")
                host.log(context.getString(R.string.log_unexpected_pairing_data, step))
            }
        }
    }

    fun onNot1Notification(data: ByteArray) {
        Log.d(TAG, "onNot1Notification: step=$step data=${data.toHex()}")
        val isSuccess = data.size >= 2 && data[0] == 0x01.toByte() && data[1] == 0x00.toByte()
        if (!isSuccess) {
            host.log("NOT1: ${data.joinToString(" ") { "%02x".format(it) }}")
            return
        }
        Log.d(TAG, "Received success notification 01 00 on NOT1")
        when (step) {
            3 -> {
                idWriteTimeoutJob?.cancel()
                writeControllerId()
            }

            4 -> {
                idWriteTimeoutJob?.cancel()
                Log.d(TAG, "Final OK received while waiting for ID write; proceeding")
                step = 5
                host.onHandshakeFinished()
            }

            else -> {
                Log.d(TAG, "Success notification ignored in step $step")
            }
        }
    }

    private fun writeControllerId() {
        if (step >= 4) {
            Log.d(TAG, "writeControllerId: already triggered or done, skipping")
            return
        }
        step = 4
        idWriteTimeoutJob?.cancel()

        // The camera expects a fixed 32-byte ASCII name, zero padded.
        val name = host.currentControllerName()
        val nameBytes = name.toByteArray(Charsets.US_ASCII)
        val padded = ByteArray(32) { 0x00 }
        nameBytes.copyInto(padded, 0, 0, minOf(nameBytes.size, padded.size))
        Log.d(TAG, "writeControllerId: $name -> ${padded.toHex()}")
        host.writeId(padded)
        host.log(context.getString(R.string.log_writing_controller_name, name))

        // Some cameras do not acknowledge the ID write; proceed after a short
        // timeout so the connection does not hang.
        idWriteTimeoutJob = scope.launch {
            delay(3_000)
            Log.w(TAG, "ID write callback did not arrive in 3s, proceeding anyway")
            if (step == 4) {
                step = 5
                host.onHandshakeFinished()
            }
        }
    }

    /** Handles the PAIR and ID writes; the caller routes GEO writes elsewhere. */
    fun onWriteDone(uuid: UUID, status: Int) {
        Log.d(TAG, "onWriteDone: uuid=$uuid status=$status step=$step")
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.e(TAG, "Write failed on $uuid: status=$status")
            host.log(context.getString(R.string.log_write_failed, status))
            if (uuid == CameraBleManager.PAIR_UUID && step == 1) {
                if (host.isAutoExtracting()) {
                    // This candidate identity was rejected; the caller moves on to
                    // the next one.
                    host.log(context.getString(R.string.log_candidate_rejected_testing_next, status))
                    host.onAutoExtractCandidateRejected()
                    return
                }
                if (stage1RetryCount < 1 && host.currentReconnectRetryCount() < 2) {
                    stage1RetryCount++
                    val attempt = host.bumpReconnectRetryCount()
                    host.log(
                        context.getString(
                            R.string.log_pairing_write_rejected_retry,
                            status,
                            attempt
                        )
                    )
                    stage1RetryJob?.cancel()
                    stage1RetryJob = scope.launch {
                        delay(1_000)
                        if (step != 1) return@launch
                        when {
                            host.isLinkReady() -> begin()
                            host.isLinkConnected() -> {
                                // A replacement link is still discovering services. Its
                                // SubscriptionsEnabled event calls begin(), which sends
                                // stage 1, so retrying here would race it.
                                Log.d(TAG, "Link not ready yet; stage-1 retry deferred to subscriptions")
                            }
                            else -> {
                                Log.d(TAG, "GATT disconnected during stage-1 retry; reconnecting first")
                                host.log(context.getString(R.string.log_disconnected_reconnecting))
                                host.reconnectLink()
                            }
                        }
                    }
                    return
                }
                reportPairingRejected(status)
            }
            return
        }
        if (uuid == CameraBleManager.ID_UUID) {
            idWriteTimeoutJob?.cancel()
            if (step == 4) {
                Log.d(TAG, "ID write confirmed, checking bond state")
                step = 5
                host.onHandshakeFinished()
            }
        }
    }

    /** Reports that the camera refused the identity after every retry was used. */
    private fun reportPairingRejected(status: Int) {
        val bondText = when (host.linkBondState()) {
            BluetoothDevice.BOND_BONDED -> context.getString(R.string.bond_state_paired)
            BluetoothDevice.BOND_BONDING -> context.getString(R.string.bond_state_pairing)
            else -> context.getString(R.string.bond_state_not_paired)
        }
        val fixed = settings.fixedIdentity()
        host.log(
            context.getString(R.string.log_camera_rejected_pairing_write, status, bondText) +
                (if (fixed?.nonce != null) {
                    context.getString(
                        R.string.log_rejected_with_fixed_identity,
                        fixed.device,
                        fixed.nonce
                    )
                } else {
                    context.getString(R.string.log_pairing_rejected_checklist)
                })
        )
        if (host.onPairingIdentityRejected()) {
            Log.d(TAG, "Stage-1 identity rejected; the host started identity recovery")
            return
        }
        host.updateState(ConnectionState.Error("Pairing rejected by camera (status=$status)"))
    }
}
