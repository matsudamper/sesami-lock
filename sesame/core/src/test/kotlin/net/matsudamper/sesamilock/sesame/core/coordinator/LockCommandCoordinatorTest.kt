package net.matsudamper.sesamilock.sesame.core.coordinator

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import net.matsudamper.sesamilock.sesame.core.diagnostics.DiagnosticsRecorder
import net.matsudamper.sesamilock.sesame.core.model.LockClock
import net.matsudamper.sesamilock.sesame.core.model.LockId
import net.matsudamper.sesamilock.sesame.core.model.LockIntent
import net.matsudamper.sesamilock.sesame.core.model.LockRoute
import net.matsudamper.sesamilock.sesame.core.model.MechanicalState
import net.matsudamper.sesamilock.sesame.core.model.RequestId
import net.matsudamper.sesamilock.sesame.core.transport.ConnectionResult
import net.matsudamper.sesamilock.sesame.core.transport.DispatchResult
import net.matsudamper.sesamilock.sesame.core.transport.TransportError

@OptIn(ExperimentalCoroutinesApi::class)
class LockCommandCoordinatorTest {
    private val lockId = requireNotNull(LockId.of("8c9a7bb0-1b3c-4f43-9a6e-6c3c2f2b5e01", LockRoute.BLE))
    private val bleTarget = LockTarget(lockId, LockRoute.BLE)

    private class Fixture(
        val coordinator: LockCommandCoordinator,
        val ble: FakeLockTransport,
        val cloud: FakeLockTransport,
        val foreground: MutableForeground,
    )

    private class MutableForeground : ForegroundState {
        var value = true

        override fun isInForeground(): Boolean = value
    }

    private fun TestScope.fixture(): Fixture {
        val clock = object : LockClock {
            override fun elapsedRealtimeMillis(): Long = testScheduler.currentTime

            override fun currentTimeMillis(): Long = testScheduler.currentTime
        }
        val ble = FakeLockTransport(LockRoute.BLE, lockId, clock, pushesUpdatesWhileConnected = true)
        val cloud = FakeLockTransport(LockRoute.CLOUD, lockId, clock, pushesUpdatesWhileConnected = false)
        val foreground = MutableForeground()
        var counter = 0
        val coordinator = LockCommandCoordinator(
            transports = listOf(ble, cloud),
            clock = clock,
            config = LockSafetyConfig.Default,
            foregroundState = foreground,
            diagnostics = DiagnosticsRecorder(clock, capacity = 50),
            requestIdFactory = { RequestId("request-${counter++}") },
            scope = backgroundScope,
        )
        return Fixture(coordinator, ble, cloud, foreground)
    }

    private fun Fixture.startedUnlock(): RequestId {
        val result = coordinator.requestUnlock(bleTarget)
        return assertIs<StartResult.Started>(result).requestId
    }

    private fun Fixture.completedOutcome(): CommandOutcome = assertIs<CommandPhase.Completed>(coordinator.phase(lockId).value).outcome

    @Test
    fun lockFromLockedStateSendsOnlyLock() = runTest {
        val fixture = fixture()
        fixture.ble.connectNow()
        fixture.ble.observe(MechanicalState.LOCKED)

        fixture.coordinator.requestLock(bleTarget)
        advanceTimeBy(20.seconds)

        assertEquals(listOf(LockIntent.LOCK), fixture.ble.dispatched)
    }

    @Test
    fun lockFromNotLockedStateSendsOnlyLockAndVerifiesAfterNewObservation() = runTest {
        val fixture = fixture()
        fixture.ble.connectNow()
        fixture.ble.observe(MechanicalState.MOVING)
        fixture.ble.onDispatch = { fixture.ble.observe(MechanicalState.LOCKED) }

        fixture.coordinator.requestLock(bleTarget)
        advanceTimeBy(5.seconds)

        assertEquals(listOf(LockIntent.LOCK), fixture.ble.dispatched)
        assertEquals(CommandOutcome.Verified, fixture.completedOutcome())
    }

    @Test
    fun lockWithUnknownStateSendsOnlyLock() = runTest {
        val fixture = fixture()

        fixture.coordinator.requestLock(bleTarget)
        advanceTimeBy(20.seconds)

        assertEquals(listOf(LockIntent.LOCK), fixture.ble.dispatched)
        assertIs<CommandOutcome.SentButNotVerified>(fixture.completedOutcome())
    }

    @Test
    fun unlockIsNotSentWhenConnectionIsReadyAfterDeadline() = runTest {
        val fixture = fixture()
        val gate = CompletableDeferred<ConnectionResult>()
        fixture.ble.connectionGate = gate
        fixture.startedUnlock()

        advanceTimeBy(11.seconds)
        gate.complete(fixture.ble.connectNow())
        advanceTimeBy(30.seconds)

        assertEquals(listOf(), fixture.ble.dispatched)
        assertEquals(CommandOutcome.NotSent(AbortReason.SEND_DEADLINE_EXPIRED, null), fixture.completedOutcome())
    }

    @Test
    fun repeatedUnlockRequestsSendAtMostOnce() = runTest {
        val fixture = fixture()
        fixture.startedUnlock()
        repeat(9) {
            assertEquals(StartResult.Rejected(RejectReason.OPERATION_IN_PROGRESS), fixture.coordinator.requestUnlock(bleTarget))
        }

        advanceTimeBy(30.seconds)

        assertEquals(listOf(LockIntent.UNLOCK), fixture.ble.dispatched)
    }

    @Test
    fun lockIsRejectedWhileUnlockIsPending() = runTest {
        val fixture = fixture()
        fixture.ble.connectionGate = CompletableDeferred()
        fixture.startedUnlock()
        runCurrent()

        assertEquals(StartResult.Rejected(RejectReason.OPERATION_IN_PROGRESS), fixture.coordinator.requestLock(bleTarget))
        advanceTimeBy(30.seconds)

        assertEquals(listOf(), fixture.ble.dispatched)
    }

    @Test
    fun sameDeviceOnOtherRouteIsRejectedWhileUnlockIsPending() = runTest {
        val fixture = fixture()
        fixture.ble.connectionGate = CompletableDeferred()
        fixture.startedUnlock()
        runCurrent()
        val sameDeviceCloudTarget = LockTarget(requireNotNull(LockId.of(lockId.deviceUuid, LockRoute.CLOUD)), LockRoute.CLOUD)

        assertEquals(StartResult.Rejected(RejectReason.OPERATION_IN_PROGRESS), fixture.coordinator.requestLock(sameDeviceCloudTarget))
        advanceTimeBy(30.seconds)

        assertEquals(listOf(), fixture.cloud.dispatched)
    }

    @Test
    fun lostAcknowledgementIsNotRetried() = runTest {
        val fixture = fixture()
        fixture.ble.dispatchResult = DispatchResult.OutcomeUnknown(TransportError.TIMEOUT)
        fixture.startedUnlock()

        advanceTimeBy(60.seconds)

        assertEquals(listOf(LockIntent.UNLOCK), fixture.ble.dispatched)
        assertEquals(
            CommandOutcome.SentButNotVerified(DispatchResult.OutcomeUnknown(TransportError.TIMEOUT)),
            fixture.completedOutcome(),
        )
    }

    @Test
    fun lockOutcomeIsObservedEvenWhenAcknowledgementIsLost() = runTest {
        val fixture = fixture()
        fixture.ble.connectNow()
        fixture.ble.observe(MechanicalState.MOVING)
        fixture.ble.dispatchResult = DispatchResult.OutcomeUnknown(TransportError.TIMEOUT)
        fixture.ble.onDispatch = { fixture.ble.observe(MechanicalState.LOCKED) }

        fixture.coordinator.requestLock(bleTarget)
        advanceTimeBy(20.seconds)

        assertEquals(listOf(LockIntent.LOCK), fixture.ble.dispatched)
        assertEquals(CommandOutcome.Verified, fixture.completedOutcome())
    }

    @Test
    fun cancelAfterSendIsRefused() = runTest {
        val fixture = fixture()
        val requestId = fixture.startedUnlock()
        runCurrent()

        assertFalse(fixture.coordinator.cancel(requestId))
        assertEquals(listOf(LockIntent.UNLOCK), fixture.ble.dispatched)
    }

    @Test
    fun movingIsNotTreatedAsCompletedUnlock() = runTest {
        val fixture = fixture()
        fixture.ble.onDispatch = { fixture.ble.observe(MechanicalState.MOVING) }
        fixture.startedUnlock()

        advanceTimeBy(30.seconds)

        assertIs<CommandOutcome.SentButNotVerified>(fixture.completedOutcome())
    }

    @Test
    fun verifiedUnlockRequiresStrictObservation() = runTest {
        val fixture = fixture()
        fixture.ble.onDispatch = { fixture.ble.observe(MechanicalState.UNLOCKED_VERIFIED) }
        fixture.startedUnlock()

        advanceTimeBy(5.seconds)

        assertEquals(CommandOutcome.Verified, fixture.completedOutcome())
    }

    @Test
    fun bleFailureDoesNotFallBackToCloud() = runTest {
        val fixture = fixture()
        fixture.ble.connectionGate = CompletableDeferred(ConnectionResult.Failed(TransportError.BLUETOOTH_OFF))
        fixture.startedUnlock()

        advanceTimeBy(30.seconds)

        assertEquals(listOf(), fixture.ble.dispatched)
        assertEquals(listOf(), fixture.cloud.dispatched)
        assertEquals(CommandOutcome.NotSent(AbortReason.CONNECTION_FAILED, TransportError.BLUETOOTH_OFF), fixture.completedOutcome())
    }

    @Test
    fun permissionDeniedSendsNothing() = runTest {
        val fixture = fixture()
        fixture.ble.connectionGate = CompletableDeferred(ConnectionResult.Failed(TransportError.PERMISSION_DENIED))

        fixture.coordinator.requestLock(bleTarget)
        advanceTimeBy(30.seconds)

        assertEquals(listOf(), fixture.ble.dispatched)
    }

    @Test
    fun unlockIsNotSentInBackground() = runTest {
        val fixture = fixture()
        fixture.foreground.value = false
        fixture.startedUnlock()

        advanceTimeBy(30.seconds)

        assertEquals(listOf(), fixture.ble.dispatched)
        assertEquals(CommandOutcome.NotSent(AbortReason.APP_NOT_IN_FOREGROUND, null), fixture.completedOutcome())
    }

    @Test
    fun unlockIsNotSentWhenTransportLostAuthentication() = runTest {
        val fixture = fixture()
        fixture.ble.authenticated = false
        fixture.startedUnlock()

        advanceTimeBy(30.seconds)

        assertEquals(listOf(), fixture.ble.dispatched)
    }

    @Test
    fun staleLockedObservationIsNotAcceptedForPolledRoute() = runTest {
        val fixture = fixture()
        val cloudTarget = LockTarget(lockId, LockRoute.CLOUD)
        fixture.cloud.connectNow()
        fixture.cloud.observe(MechanicalState.LOCKED)
        advanceTimeBy(1.seconds)

        fixture.coordinator.requestLock(cloudTarget)
        advanceTimeBy(20.seconds)

        assertEquals(listOf(LockIntent.LOCK), fixture.cloud.dispatched)
        assertIs<CommandOutcome.SentButNotVerified>(fixture.completedOutcome())
        assertTrue(fixture.cloud.refreshCount > 0)
    }

    @Test
    fun observationFromOldConnectionIsNotUsedForVerification() = runTest {
        val fixture = fixture()
        fixture.ble.connectNow()
        fixture.ble.onDispatch = {
            fixture.ble.connectNow()
            fixture.ble.observe(MechanicalState.LOCKED, generation = 1)
        }

        fixture.coordinator.requestLock(bleTarget)
        advanceTimeBy(20.seconds)

        assertIs<CommandOutcome.SentButNotVerified>(fixture.completedOutcome())
    }

    @Test
    fun lockThatIsUndoneDuringSettleIsNotVerified() = runTest {
        val fixture = fixture()
        fixture.ble.connectNow()
        fixture.ble.observe(MechanicalState.MOVING)
        fixture.ble.onDispatch = { fixture.ble.observe(MechanicalState.LOCKED) }

        fixture.coordinator.requestLock(bleTarget)
        runCurrent()
        advanceTimeBy(500)
        fixture.ble.observe(MechanicalState.MOVING)
        advanceTimeBy(20.seconds)

        assertIs<CommandOutcome.SentButNotVerified>(fixture.completedOutcome())
    }

    @Test
    fun settleRestartsWhenStateFlickersDuringSettle() = runTest {
        val fixture = fixture()
        fixture.ble.connectNow()
        fixture.ble.observe(MechanicalState.MOVING)
        fixture.ble.onDispatch = { fixture.ble.observe(MechanicalState.LOCKED) }

        fixture.coordinator.requestLock(bleTarget)
        runCurrent()
        advanceTimeBy(500)
        fixture.ble.observe(MechanicalState.MOVING)
        advanceTimeBy(900)
        fixture.ble.observe(MechanicalState.LOCKED)
        advanceTimeBy(200)

        assertIs<CommandPhase.AwaitingStateVerification>(fixture.coordinator.phase(lockId).value)

        advanceTimeBy(2.seconds)

        assertEquals(CommandOutcome.Verified, fixture.completedOutcome())
    }

    @Test
    fun unlockIsNotSentWhenAppLeavesForegroundWhileTransportPrepares() = runTest {
        val fixture = fixture()
        fixture.ble.beforeCommit = { fixture.foreground.value = false }
        fixture.startedUnlock()

        advanceTimeBy(30.seconds)

        assertEquals(listOf(), fixture.ble.dispatched)
        assertEquals(CommandOutcome.NotSent(AbortReason.APP_NOT_IN_FOREGROUND, TransportError.NOT_CONNECTED), fixture.completedOutcome())
    }

    @Test
    fun polledRouteIsVerifiedOnlyByNewerStateVersion() = runTest {
        val fixture = fixture()
        val cloudTarget = LockTarget(lockId, LockRoute.CLOUD)
        fixture.cloud.onDispatch = {
            fixture.cloud.connectNow()
            fixture.cloud.observe(MechanicalState.LOCKED)
        }

        fixture.coordinator.requestLock(cloudTarget)
        runCurrent()
        advanceTimeBy(1)
        fixture.cloud.observe(MechanicalState.LOCKED)
        advanceTimeBy(5.seconds)

        assertEquals(CommandOutcome.Verified, fixture.completedOutcome())
    }

    @Test
    fun polledRouteIgnoresSameStateVersionFetchedAfterSend() = runTest {
        val fixture = fixture()
        val cloudTarget = LockTarget(lockId, LockRoute.CLOUD)

        fixture.coordinator.requestLock(cloudTarget)
        runCurrent()
        advanceTimeBy(1)
        fixture.cloud.observe(MechanicalState.LOCKED)
        advanceTimeBy(20.seconds)

        assertIs<CommandOutcome.SentButNotVerified>(fixture.completedOutcome())
    }

    @Test
    fun cancelledUnlockBeforeSendSendsNothing() = runTest {
        val fixture = fixture()
        val gate = CompletableDeferred<ConnectionResult>()
        fixture.ble.connectionGate = gate
        val requestId = fixture.startedUnlock()
        runCurrent()

        assertTrue(fixture.coordinator.cancel(requestId))
        gate.complete(fixture.ble.connectNow())
        advanceTimeBy(30.seconds)

        assertEquals(listOf(), fixture.ble.dispatched)
        assertEquals(CommandOutcome.NotSent(AbortReason.CANCELLED, null), fixture.completedOutcome())
    }

    @Test
    fun unlockIsCompletedWhenStoppedOutsideLockRange() = runTest {
        val fixture = fixture()
        fixture.ble.onDispatch = { fixture.ble.observe(MechanicalState.MOVING) }
        fixture.startedUnlock()
        runCurrent()
        advanceTimeBy(800)
        fixture.ble.observe(MechanicalState.OUT_OF_LOCK_RANGE)
        advanceTimeBy(2.seconds)

        assertEquals(listOf(LockIntent.UNLOCK), fixture.ble.dispatched)
        assertEquals(CommandOutcome.Verified, fixture.completedOutcome())
    }

    @Test
    fun lastCompletionRemainsAfterDismiss() = runTest {
        val fixture = fixture()
        fixture.startedUnlock()
        advanceTimeBy(30.seconds)
        val completed = assertIs<CommandPhase.Completed>(fixture.coordinator.phase(lockId).value)

        fixture.coordinator.dismissCompleted(lockId)

        assertEquals(CommandPhase.Idle, fixture.coordinator.phase(lockId).value)
        assertEquals(completed, fixture.coordinator.lastCompletion(lockId))
    }
}
