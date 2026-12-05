package info.skyblond.nsp.service.connection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionStateMachineTest {

    private var nowMillis = 0L
    private val machine = ConnectionStateMachine(now = { nowMillis })

    @Test
    fun beginStartsScanningAndClearsProgress() {
        machine.bumpRetry()
        machine.begin(WakeIntent.NONE, resetRetries = true)
        assertEquals(LinkState.Scanning(0), machine.state)
        assertEquals(0, machine.scanningAttempt)
        assertEquals(0, machine.retriesUsed)
    }

    @Test
    fun manualWakeRescansImmediatelyWhileBackgroundWaits() {
        machine.begin(WakeIntent.MANUAL, resetRetries = true)
        val manual = machine.onScanCycleEnded()
        assertEquals(ScanCycleAction.RESCAN_NOW, manual.action)
        assertEquals(0L, manual.delayMs)
        assertEquals(1, manual.attempt)

        machine.begin(WakeIntent.NONE, resetRetries = true)
        val background = machine.onScanCycleEnded()
        assertEquals(ScanCycleAction.RESCAN_AFTER_DELAY, background.action)
        assertTrue(
            background.delayMs in ScanPolicy.RETRY_DELAY_MS / 2..ScanPolicy.RETRY_DELAY_MS * 3 / 2
        )
        assertEquals(1, background.attempt)
    }

    @Test
    fun aCameraSeenInTheWindowKeepsTheFixedBackgroundPause() {
        machine.begin(WakeIntent.NONE, resetRetries = true)
        val cycle = machine.onScanCycleEnded(sawCameraInWindow = true)
        assertEquals(ScanCycleAction.RESCAN_AFTER_DELAY, cycle.action)
        assertEquals(ScanPolicy.RETRY_DELAY_MS, cycle.delayMs)
    }

    @Test
    fun sleepingCameraStaysSleepingWhileScanning() {
        machine.begin(WakeIntent.NONE, resetRetries = true)
        assertEquals(
            DeepSleepAction.STAY_SLEEPING,
            machine.onDeepSleep(allowWake = false, quickWakeUp = false)
        )
        assertEquals(LinkState.Sleeping, machine.state)
        machine.onScanStarted()
        assertEquals(LinkState.Sleeping, machine.state)
        machine.onScanCycleEnded()
        assertEquals(LinkState.Sleeping, machine.state)
    }

    @Test
    fun anUnavailableScanLeavesASleepingCameraAsleep() {
        machine.begin(WakeIntent.NONE, resetRetries = true)
        machine.onDeepSleep(allowWake = false, quickWakeUp = false)
        assertEquals(LinkState.Sleeping, machine.state)
        assertEquals(
            ScanUnavailableAction.RETRY_AFTER_DELAY,
            machine.onScanUnavailable(allowWake = false)
        )
        assertEquals(LinkState.Sleeping, machine.state)
    }

    @Test
    fun anUnavailableScanConnectsOnlyWhenWakeIsAuthorized() {
        machine.begin(WakeIntent.NONE, resetRetries = true)
        assertEquals(
            ScanUnavailableAction.FALLBACK_CONNECT,
            machine.onScanUnavailable(allowWake = true)
        )
        assertEquals(LinkState.Connecting(wakeProbe = false), machine.state)
    }

    @Test
    fun quickWakeCameraConnectsWithoutKnocking() {
        machine.begin(WakeIntent.MANUAL, resetRetries = true)
        assertEquals(
            DeepSleepAction.CONNECT,
            machine.onDeepSleep(allowWake = true, quickWakeUp = true)
        )
        assertEquals(LinkState.Connecting(wakeProbe = true), machine.state)
        assertEquals(LinkState.Discovering(wakeProbe = true), machine.onConnected())
        assertFalse(machine.wakeInProgress)
    }

    @Test
    fun deepSleepCameraWithoutQuickWakeIsKnocked() {
        machine.begin(WakeIntent.MANUAL, resetRetries = true)
        assertEquals(
            DeepSleepAction.KNOCK,
            machine.onDeepSleep(allowWake = true, quickWakeUp = false)
        )
        assertEquals(LinkState.Knocking(1), machine.state)
        assertEquals(1, machine.knockAttempts)
        assertTrue(machine.isKnocking)
        machine.onKnockDisconnected()
        assertEquals(LinkState.Scanning(0), machine.state)
        assertFalse(machine.isKnocking)
        assertTrue(machine.wakeInProgress)
    }

    @Test
    fun knockingGivesUpAfterTheAttemptCapAndRestartsTheCount() {
        machine.begin(WakeIntent.MANUAL, resetRetries = true)
        repeat(ConnectionStateMachine.MAX_KNOCK_ATTEMPTS) {
            assertEquals(
                DeepSleepAction.KNOCK,
                machine.onDeepSleep(allowWake = true, quickWakeUp = false)
            )
            machine.onKnockDisconnected()
        }
        assertEquals(ConnectionStateMachine.MAX_KNOCK_ATTEMPTS, machine.knockAttempts)
        assertEquals(
            DeepSleepAction.GIVE_UP,
            machine.onDeepSleep(allowWake = true, quickWakeUp = false)
        )
        assertTrue(machine.state is LinkState.Failed)
        assertEquals(0, machine.knockAttempts)
        assertFalse(machine.wakeInProgress)
    }

    @Test
    fun quickWakeAfterKnocksResetsTheCount() {
        machine.begin(WakeIntent.MANUAL, resetRetries = true)
        machine.onDeepSleep(allowWake = true, quickWakeUp = false)
        machine.onKnockDisconnected()
        assertEquals(
            DeepSleepAction.CONNECT,
            machine.onDeepSleep(allowWake = true, quickWakeUp = true)
        )
        assertEquals(0, machine.knockAttempts)
        assertFalse(machine.wakeInProgress)
    }

    @Test
    fun findingTheCameraClearsTheKnockCount() {
        machine.begin(WakeIntent.NONE, resetRetries = true)
        machine.onDeepSleep(allowWake = true, quickWakeUp = false)
        machine.onKnockDisconnected()
        machine.onFound(wakeProbe = false)
        assertEquals(0, machine.knockAttempts)
        assertFalse(machine.wakeInProgress)
    }

    @Test
    fun aDroppedKnockLinkIsIgnoredByTheGenericDisconnectPath() {
        machine.begin(WakeIntent.NONE, resetRetries = true)
        machine.onDeepSleep(allowWake = true, quickWakeUp = false)
        assertEquals(DisconnectAction.IGNORE, machine.onDisconnected())
        assertEquals(LinkState.Knocking(1), machine.state)
    }

    @Test
    fun findingTheCameraResetsRetryProgress() {
        machine.begin(WakeIntent.NONE, resetRetries = true)
        machine.bumpRetry()
        machine.onScanCycleEnded()
        machine.onFound(wakeProbe = false)
        assertEquals(0, machine.retriesUsed)
        assertEquals(0, machine.scanningAttempt)
        assertEquals(LinkState.Connecting(wakeProbe = false), machine.state)
    }

    @Test
    fun deviceIdRejectionAdoptsTheAdvertisedIdTwiceThenReports() {
        machine.begin(WakeIntent.NONE, resetRetries = true)
        assertEquals(ErrorAction.ADOPT_BROADCAST_ID, machine.onGattError(133, wasEstablished = false))
        assertEquals(1, machine.retriesUsed)
        assertEquals(LinkState.Scanning(0), machine.state)
        assertEquals(ErrorAction.ADOPT_BROADCAST_ID, machine.onGattError(133, wasEstablished = false))
        assertEquals(2, machine.retriesUsed)
        assertEquals(ErrorAction.REPORT, machine.onGattError(133, wasEstablished = false))
        assertTrue(machine.state is LinkState.Failed)
    }

    @Test
    fun wakeTimeDropsRetryImmediatelyOnlyForManualWakes() {
        machine.begin(WakeIntent.MANUAL, resetRetries = true)
        assertEquals(ErrorAction.RETRY_NOW, machine.onGattError(8, wasEstablished = false))
        assertEquals(LinkState.Scanning(0), machine.state)

        machine.begin(WakeIntent.NONE, resetRetries = true)
        assertEquals(ErrorAction.RETRY_AFTER_DELAY, machine.onGattError(19, wasEstablished = false))
        assertEquals(LinkState.Scanning(0), machine.state)
    }

    @Test
    fun ordinaryErrorsAreReported() {
        machine.begin(WakeIntent.NONE, resetRetries = true)
        assertEquals(ErrorAction.REPORT, machine.onGattError(5, wasEstablished = false))
        assertTrue(machine.state is LinkState.Failed)
        assertEquals(ErrorAction.REPORT, machine.onGattError(null, wasEstablished = false))
    }

    @Test
    fun anEstablishedLinkIsRecoveredBeforeClassifyingTheStatus() {
        machine.begin(WakeIntent.NONE, resetRetries = true)
        machine.onFound(wakeProbe = false)
        machine.onConnected()
        machine.onSubscriptionsEnabled()
        machine.onReady()
        assertEquals(ErrorAction.RECOVER_DEAD_LINK, machine.onGattError(5, wasEstablished = true))
        assertTrue(machine.state is LinkState.Failed)
    }

    @Test
    fun deadLinkResetsScanProgressAndBacksOff() {
        nowMillis = 500L
        machine.begin(WakeIntent.NONE, resetRetries = true)
        machine.onScanCycleEnded()
        assertEquals(1, machine.scanningAttempt)
        machine.onDeadLink()
        assertEquals(0, machine.scanningAttempt)
        assertEquals(LinkState.Backoff(2_500L), machine.state)
    }

    @Test
    fun disconnectingWhileScanningIsIgnored() {
        machine.begin(WakeIntent.NONE, resetRetries = true)
        assertEquals(DisconnectAction.IGNORE, machine.onDisconnected())
        assertEquals(LinkState.Scanning(0), machine.state)
    }

    @Test
    fun anEstablishedLinkDropsIntoBackoff() {
        nowMillis = 1_000L
        machine.begin(WakeIntent.NONE, resetRetries = true)
        machine.onFound(wakeProbe = false)
        machine.onConnected()
        machine.onSubscriptionsEnabled()
        machine.onReady()
        assertEquals(DisconnectAction.RECONNECT_AFTER_DELAY, machine.onDisconnected())
        assertEquals(
            LinkState.Backoff(3_000L),
            machine.state
        )
    }

    @Test
    fun lifecycleReachesReadyAndSending() {
        machine.begin(WakeIntent.NONE, resetRetries = true)
        machine.onFound(wakeProbe = false)
        machine.onConnected()
        machine.onSubscriptionsEnabled()
        machine.onReady()
        assertEquals(LinkState.Ready, machine.state)
        machine.onWriteStarted()
        assertEquals(LinkState.Sending, machine.state)
        machine.onWriteFinished()
        assertEquals(LinkState.Ready, machine.state)
    }

    @Test
    fun resetReturnsToIdle() {
        machine.begin(WakeIntent.MANUAL, resetRetries = true)
        machine.bumpRetry()
        machine.onScanCycleEnded()
        machine.reset()
        assertEquals(LinkState.Idle, machine.state)
        assertEquals(WakeIntent.NONE, machine.wake)
        assertEquals(0, machine.scanningAttempt)
        assertEquals(0, machine.retriesUsed)
        assertFalse(machine.isManualWake)
    }

    @Test
    fun projectorMapsLifecycleStates() {
        assertEquals(LinkUiState.IDLE, ConnectionProjector.project(LinkState.Idle))
        assertEquals(LinkUiState.SCANNING, ConnectionProjector.project(LinkState.Scanning(1)))
        assertEquals(LinkUiState.WAKING, ConnectionProjector.project(LinkState.Knocking(1)))
        assertEquals(LinkUiState.PAUSED, ConnectionProjector.project(LinkState.BatteryPaused))
        assertEquals(LinkUiState.CONNECTING, ConnectionProjector.project(LinkState.Connecting(false)))
        assertEquals(LinkUiState.CONNECTING, ConnectionProjector.project(LinkState.Backoff(0)))
        assertEquals(LinkUiState.SLEEPING, ConnectionProjector.project(LinkState.Sleeping))
        assertEquals(LinkUiState.DISCOVERING, ConnectionProjector.project(LinkState.Discovering(false)))
        assertEquals(LinkUiState.PAIRING, ConnectionProjector.project(LinkState.Handshaking))
        assertEquals(LinkUiState.READY, ConnectionProjector.project(LinkState.Ready))
        assertEquals(LinkUiState.BUSY, ConnectionProjector.project(LinkState.Sending))
        assertEquals(null, ConnectionProjector.project(LinkState.Failed("x")))
    }
}
