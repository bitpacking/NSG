package info.skyblond.nsp.service.send

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SendCoordinatorTest {

    private var nowMillis = 0L
    private val coordinator = SendCoordinator(now = { nowMillis })

    @Test
    fun manualWakeStartsOnceAndDedupesRepeats() {
        assertTrue(coordinator.beginManualWake())
        assertEquals(SendState.AwaitingWake(SendReason.MANUAL), coordinator.state)
        assertFalse(coordinator.beginManualWake())
    }

    @Test
    fun wakeTimeoutFailsOnlyWhileStillWaiting() {
        coordinator.beginManualWake()
        assertEquals(SendReason.MANUAL, coordinator.onWakeTimedOut())
        assertEquals(
            SendState.Failed(SendReason.MANUAL, SendFailure.WAKE_TIMEOUT),
            coordinator.state
        )
        assertNull(coordinator.onWakeTimedOut())
    }

    @Test
    fun aPendingManualWakeWinsWhenTheLinkBecomesReady() {
        coordinator.beginManualWake()
        assertEquals(
            SendReason.MANUAL,
            coordinator.onLinkReady(autoSendDue = true, autoWakeEnabled = true)
        )
        assertEquals(SendState.AwaitingFix(SendReason.MANUAL), coordinator.state)
    }

    @Test
    fun anAutomaticSendIsChosenWhenDueAndAllowed() {
        assertEquals(
            SendReason.AUTO,
            coordinator.onLinkReady(autoSendDue = true, autoWakeEnabled = true)
        )
        assertEquals(SendState.AwaitingFix(SendReason.AUTO), coordinator.state)
    }

    @Test
    fun aDueSendBecomesCatchUpWhenWakeInSleepIsOff() {
        assertEquals(
            SendReason.CATCH_UP,
            coordinator.onLinkReady(autoSendDue = true, autoWakeEnabled = false)
        )
    }

    @Test
    fun aReconnectBeforeTheIntervalDoesNotCatchUp() {
        nowMillis = 1_000L
        coordinator.beginSend(SendReason.AUTO)
        coordinator.beginWrite()
        coordinator.onWriteQueued()
        coordinator.onWriteSucceeded()

        // The link dropped and came back, but the next automatic send is not due yet.
        nowMillis = 1_000L + 30_000L
        assertNull(coordinator.onLinkReady(autoSendDue = false, autoWakeEnabled = false))

        // Once the interval has elapsed, the missed send is caught up.
        nowMillis = 1_000L + 60_000L
        assertEquals(
            SendReason.CATCH_UP,
            coordinator.onLinkReady(autoSendDue = true, autoWakeEnabled = false)
        )
    }

    @Test
    fun aDueCatchUpWaitsForTheMinimumAge() {
        nowMillis = 1_000L
        coordinator.beginSend(SendReason.AUTO)
        coordinator.beginWrite()
        coordinator.onWriteQueued()
        coordinator.onWriteSucceeded()

        // A short interval can make the send due before the minimum age has passed.
        nowMillis = 1_000L + SendCoordinator.CATCH_UP_MIN_AGE_MS - 1
        assertNull(coordinator.onLinkReady(autoSendDue = true, autoWakeEnabled = false))

        nowMillis = 1_000L + SendCoordinator.CATCH_UP_MIN_AGE_MS
        assertEquals(
            SendReason.CATCH_UP,
            coordinator.onLinkReady(autoSendDue = true, autoWakeEnabled = false)
        )
    }

    @Test
    fun aRestoredSendTimeSuppressesTheImmediateCatchUp() {
        val restored = SendCoordinator(now = { nowMillis }, initialLastSentAtMillis = 1_000L)
        assertEquals(1_000L, restored.lastSentAtMillis)

        nowMillis = 1_000L + SendCoordinator.CATCH_UP_MIN_AGE_MS - 1
        assertNull(restored.onLinkReady(autoSendDue = false, autoWakeEnabled = false))
    }

    @Test
    fun linkReadyDoesNotRestartAnInFlightSend() {
        coordinator.beginSend(SendReason.MANUAL)
        coordinator.beginWrite()
        assertNull(coordinator.onLinkReady(autoSendDue = true, autoWakeEnabled = true))
        assertEquals(SendState.Writing(SendReason.MANUAL), coordinator.state)
    }

    @Test
    fun onlyAManualSendReportsAMissingFix() {
        coordinator.beginSend(SendReason.MANUAL)
        assertEquals(SendReason.MANUAL, coordinator.onFixMissing())
        assertEquals(
            SendState.Failed(SendReason.MANUAL, SendFailure.NO_FIX),
            coordinator.state
        )

        coordinator.beginSend(SendReason.AUTO)
        assertNull(coordinator.onFixMissing())
        assertEquals(
            SendState.Failed(SendReason.AUTO, SendFailure.NO_FIX),
            coordinator.state
        )
    }

    @Test
    fun onlyAManualSendReportsALinkLostBeforeWriting() {
        coordinator.beginSend(SendReason.MANUAL)
        assertEquals(SendReason.MANUAL, coordinator.onLinkLostBeforeWrite())

        coordinator.beginSend(SendReason.CATCH_UP)
        assertNull(coordinator.onLinkLostBeforeWrite())
    }

    @Test
    fun queueingRecordsTheSendTimeAndSuccessClearsTheState() {
        nowMillis = 5_000L
        coordinator.beginSend(SendReason.MANUAL)
        coordinator.beginWrite()
        coordinator.onWriteQueued()
        assertEquals(5_000L, coordinator.lastSentAtMillis)

        assertEquals(SendReason.MANUAL, coordinator.onWriteSucceeded())
        assertEquals(SendState.Idle, coordinator.state)
    }

    @Test
    fun aWriteTimeoutFailsTheAttempt() {
        coordinator.beginSend(SendReason.AUTO)
        coordinator.beginWrite()
        assertEquals(
            SendReason.AUTO,
            coordinator.onWriteFailed(SendFailure.WRITE_TIMEOUT)
        )
        assertEquals(
            SendState.Failed(SendReason.AUTO, SendFailure.WRITE_TIMEOUT),
            coordinator.state
        )
    }

    @Test
    fun wakeTimeoutStillReportsAfterAnInterruptedWrite() {
        coordinator.beginManualWake()
        assertEquals(SendReason.MANUAL, coordinator.onLinkReady(false, false))
        coordinator.beginWrite()
        coordinator.onDisconnected()
        assertEquals(SendState.Idle, coordinator.state)
        assertEquals(SendReason.MANUAL, coordinator.onWakeTimedOut())
        assertEquals(
            SendState.Failed(SendReason.MANUAL, SendFailure.WAKE_TIMEOUT),
            coordinator.state
        )
    }

    @Test
    fun aSuccessfulWakeSendEndsTheWakeBudget() {
        coordinator.beginManualWake()
        coordinator.onLinkReady(false, false)
        coordinator.beginWrite()
        coordinator.onWriteQueued()
        coordinator.onWriteSucceeded()
        assertNull(coordinator.onWakeTimedOut())
    }

    @Test
    fun aDisconnectKeepsAWakeButDropsAnInterruptedWrite() {
        coordinator.beginManualWake()
        coordinator.onDisconnected()
        assertEquals(SendState.AwaitingWake(SendReason.MANUAL), coordinator.state)

        coordinator.reset()
        coordinator.beginSend(SendReason.AUTO)
        coordinator.beginWrite()
        coordinator.onDisconnected()
        assertEquals(SendState.Idle, coordinator.state)
    }

    @Test
    fun aFailedAttemptCanBeRetried() {
        coordinator.beginSend(SendReason.AUTO)
        coordinator.onFixMissing()
        assertTrue(coordinator.beginSend(SendReason.MANUAL))
        assertEquals(SendState.AwaitingFix(SendReason.MANUAL), coordinator.state)
    }

    @Test
    fun resetReturnsToIdleAndForgetsTheSendTime() {
        nowMillis = 2_000L
        coordinator.beginSend(SendReason.AUTO)
        coordinator.beginWrite()
        coordinator.onWriteQueued()
        coordinator.reset()
        assertEquals(SendState.Idle, coordinator.state)
        assertEquals(0L, coordinator.lastSentAtMillis)
        assertFalse(coordinator.sentRecently())
    }

    @Test
    fun sendOnConnectFiresWhenNothingElseIsDue() {
        assertEquals(
            SendReason.ON_CONNECT,
            coordinator.onLinkReady(
                autoSendDue = false,
                autoWakeEnabled = false,
                sendOnConnect = true
            )
        )
        assertEquals(SendState.AwaitingFix(SendReason.ON_CONNECT), coordinator.state)
    }

    @Test
    fun onLinkReadyDoesNotSendOnConnectUnlessAsked() {
        assertNull(coordinator.onLinkReady(autoSendDue = false, autoWakeEnabled = false))
    }

    @Test
    fun sendOnConnectWaitsForTheMinimumAge() {
        nowMillis = 1_000L
        coordinator.beginSend(SendReason.AUTO)
        coordinator.beginWrite()
        coordinator.onWriteQueued()
        coordinator.onWriteSucceeded()

        val justSent = SendCoordinator.CATCH_UP_MIN_AGE_MS - 1
        nowMillis = 1_000L + justSent
        assertNull(
            coordinator.onLinkReady(
                autoSendDue = false,
                autoWakeEnabled = false,
                sendOnConnect = true
            )
        )

        nowMillis = 1_000L + SendCoordinator.CATCH_UP_MIN_AGE_MS
        assertEquals(
            SendReason.ON_CONNECT,
            coordinator.onLinkReady(
                autoSendDue = false,
                autoWakeEnabled = false,
                sendOnConnect = true
            )
        )
    }

    @Test
    fun aDueSendWinsOverSendOnConnect() {
        assertEquals(
            SendReason.CATCH_UP,
            coordinator.onLinkReady(
                autoSendDue = true,
                autoWakeEnabled = false,
                sendOnConnect = true
            )
        )
    }
}
