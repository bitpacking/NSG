package info.skyblond.nsp.service.connection

import info.skyblond.nsp.data.PairedCamera
import info.skyblond.nsp.service.send.WakePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionSessionTest {

    private val published = mutableListOf<ConnectionState>()
    private var nowMillis = 1_000_000L
    private val session = ConnectionSession(
        onStateChanged = { published += it },
        initialControllerName = "InitialController",
        now = { nowMillis },
    )

    private val camera = PairedCamera(
        name = "Camera",
        address = "AA:BB",
        addressType = 0,
        device = 0x1122_3344L,
        nonce = 0L,
        controllerName = "SavedController",
    )

    @Test
    fun beginReconnectDoesNotPublishUntilTheScanStarts() {
        session.beginReconnect(camera, WakeIntent.NONE, "Controller", resetRetries = true)

        assertTrue(published.isEmpty())

        session.onScanStarted()

        assertEquals(listOf<ConnectionState>(ConnectionState.Scanning), published)
    }

    @Test
    fun reconnectLifecycleProjectsEachVisibleTransition() {
        session.beginReconnect(camera, WakeIntent.NONE, "Controller", resetRetries = true)

        session.onScanStarted()
        session.onFound(wakeProbe = false)
        session.onConnected()
        session.onSubscriptionsEnabled()
        session.onReady()
        session.onWriteStarted()
        session.onWriteFinished()

        assertEquals(
            listOf(
                ConnectionState.Scanning,
                ConnectionState.Discovering,
                ConnectionState.Pairing,
                ConnectionState.Ready,
                ConnectionState.Busy,
                ConnectionState.Ready,
            ),
            published,
        )
    }

    @Test
    fun aFailedProjectionLeavesTheVisibleStateAlone() {
        session.beginReconnect(camera, WakeIntent.NONE, "Controller", resetRetries = true)
        session.onScanStarted()

        assertEquals(ErrorAction.REPORT, session.onGattError(5, wasEstablished = false))

        assertEquals(ConnectionState.Scanning, session.state)
        assertEquals(listOf<ConnectionState>(ConnectionState.Scanning), published)
    }

    @Test
    fun silentTransitionsDoNotRepublishTheSameState() {
        session.beginReconnect(camera, WakeIntent.NONE, "Controller", resetRetries = true)
        session.onScanStarted()
        session.onScanStarted()

        assertEquals(listOf<ConnectionState>(ConnectionState.Scanning), published)
    }

    @Test
    fun deepSleepStaysVisibleOnlyWhenTheCameraStaysAsleep() {
        session.beginReconnect(camera, WakeIntent.NONE, "Controller", resetRetries = true)
        session.onScanStarted()

        assertEquals(
            DeepSleepAction.STAY_SLEEPING,
            session.onDeepSleep(allowWake = false, quickWakeUp = false),
        )
        assertEquals(ConnectionState.Sleeping, session.state)

        repeat(ConnectionStateMachine.MAX_KNOCK_ATTEMPTS) {
            session.onDeepSleep(allowWake = true, quickWakeUp = false)
        }
        assertEquals(
            DeepSleepAction.GIVE_UP,
            session.onDeepSleep(allowWake = true, quickWakeUp = false),
        )
        assertEquals(ConnectionState.Sleeping, session.state)
        assertEquals(
            listOf<ConnectionState>(ConnectionState.Scanning, ConnectionState.Sleeping),
            published,
        )
    }

    @Test
    fun beginReconnectResetsTheSessionMarkers() {
        session.requestDisconnect()
        assertTrue(session.beginIdentityRecovery())
        assertFalse(session.beginIdentityRecovery())

        session.beginReconnect(camera, WakeIntent.MANUAL, "Controller", resetRetries = true)

        assertFalse(session.disconnectRequested)
        assertFalse(session.identityRecoveryAttempted)
        assertTrue(session.isManualWake)
        assertEquals(camera, session.savedCamera)
        assertEquals("Controller", session.controllerName)
    }

    @Test
    fun theMachineIsTheOnlyWakeSource() {
        session.beginReconnect(camera, WakeIntent.NONE, "Controller", resetRetries = true)
        assertEquals(
            ScanCycleAction.RESCAN_AFTER_DELAY,
            session.onScanCycleEnded(sawCameraInWindow = true).action,
        )

        session.updateWake(WakeIntent.MANUAL)
        assertTrue(session.isManualWake)
        assertEquals(
            ScanCycleAction.RESCAN_NOW,
            session.onScanCycleEnded(sawCameraInWindow = true).action,
        )

        session.updateWake(WakeIntent.NONE)
        assertFalse(session.isManualWake)
    }

    @Test
    fun updateWakeIsIgnoredOutsideAReconnect() {
        session.beginPairing()

        session.updateWake(WakeIntent.MANUAL)

        assertFalse(session.isManualWake)
    }

    @Test
    fun theSavedCameraIsTheSessionTarget() {
        session.beginReconnect(camera, WakeIntent.NONE, "Controller", resetRetries = true)

        val moved = camera.copy(address = "CC:DD")
        session.updateSavedCamera(moved)

        assertEquals(moved, session.savedCamera)
    }

    @Test
    fun anExtractionCandidateBecomesTheTargetAndLeavesTheWakeAlone() {
        session.beginReconnect(camera, WakeIntent.NONE, "Controller", resetRetries = true)
        val candidate = camera.copy(address = "EE:FF")

        session.useAutoExtractCandidate(candidate, "CandidateController")

        assertEquals(candidate, session.savedCamera)
        assertTrue(session.intent is ConnectIntent.Reconnect)
        assertFalse(session.isManualWake)
        assertEquals("CandidateController", session.controllerName)

        session.beginReconnect(camera, WakeIntent.MANUAL, "Controller", resetRetries = true)
        session.useAutoExtractCandidate(candidate, "CandidateController")
        assertTrue(session.isManualWake)
    }

    @Test
    fun adoptReconnectCameraKeepsAPendingManualWake() {
        session.beginReconnect(camera, WakeIntent.MANUAL, "Controller", resetRetries = true)
        val renamed = camera.copy(address = "11:22")

        session.adoptReconnectCamera(renamed)

        assertEquals(renamed, session.savedCamera)
        assertTrue(session.isManualWake)
    }

    @Test
    fun automaticWakeAttemptsAreThrottled() {
        session.beginReconnect(camera, WakeIntent.NONE, "Controller", resetRetries = true)
        assertFalse(session.shouldAutoWake(wakeInDeepSleep = false, autoSendDue = true))
        assertFalse(session.shouldAutoWake(wakeInDeepSleep = true, autoSendDue = false))
        assertTrue(session.shouldAutoWake(wakeInDeepSleep = true, autoSendDue = true))

        session.noteAutoWakeAttempt()

        nowMillis += WakePolicy.AUTO_WAKE_THROTTLE_MS - 1
        assertFalse(session.shouldAutoWake(wakeInDeepSleep = true, autoSendDue = true))
        nowMillis += 1
        assertTrue(session.shouldAutoWake(wakeInDeepSleep = true, autoSendDue = true))
    }

    @Test
    fun aManualWakeDoesNotRecordAnAutomaticAttempt() {
        session.beginReconnect(camera, WakeIntent.MANUAL, "Controller", resetRetries = true)

        session.noteAutoWakeAttempt()

        nowMillis += 1
        assertTrue(session.shouldAutoWake(wakeInDeepSleep = true, autoSendDue = true))
    }

    @Test
    fun advertisedDeviceIsReportedOnlyWhenItChanges() {
        assertTrue(session.noteAdvertisedDevice(7L))
        assertFalse(session.noteAdvertisedDevice(7L))
        assertTrue(session.noteAdvertisedDevice(8L))

        session.onScanStarted()

        assertTrue(session.noteAdvertisedDevice(8L))
    }

    @Test
    fun identityRecoveryIsReArmedByReady() {
        session.beginReconnect(camera, WakeIntent.NONE, "Controller", resetRetries = true)
        assertTrue(session.beginIdentityRecovery())
        assertFalse(session.beginIdentityRecovery())

        session.onReady()

        assertTrue(session.beginIdentityRecovery())
    }

    @Test
    fun onlyAPairingScanLeavesScanning() {
        assertFalse(session.pairingScanEnded())
        assertTrue(published.isEmpty())

        session.pairingScanStarted()
        assertTrue(session.pairingScanEnded())

        assertEquals(
            listOf<ConnectionState>(ConnectionState.Scanning, ConnectionState.Idle),
            published,
        )
    }

    @Test
    fun resetClearsTheMachineWithoutPublishing() {
        session.beginReconnect(camera, WakeIntent.MANUAL, "Controller", resetRetries = true)
        session.onScanStarted()
        session.bumpRetry()

        session.reset()

        assertEquals(ConnectionState.Scanning, session.state)
        assertFalse(session.isManualWake)
        assertEquals(0, session.scanningAttempt)
        assertEquals(0, session.retriesUsed)
        assertEquals(listOf<ConnectionState>(ConnectionState.Scanning), published)
    }

    @Test
    fun pairingClearsTheSavedCameraButKeepsTheController() {
        session.beginReconnect(camera, WakeIntent.MANUAL, "Controller", resetRetries = true)

        session.beginPairing()

        assertEquals(null, session.savedCamera)
        assertTrue(session.intent is ConnectIntent.PairNew)
        assertFalse(session.isManualWake)
        assertEquals("Controller", session.controllerName)
    }
}
