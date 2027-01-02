package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.model.KnownHost
import com.toxicbakery.app.bison.mosh.input.SshLaneState
import com.toxicbakery.app.bison.ssh.SessionSupervisor.Companion.toSshLaneState
import java.io.IOException
import java.net.ConnectException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

/**
 * Unit tests of the full lazy control-lane state table of [SessionSupervisor] in virtual time (decision 6,
 * D2, R3, R6, R8).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LazySessionSupervisorTest {

    private val events = RecordingLazyEvents()
    private val networkError = SshAuthResult.NetworkError(ConnectException("Connection refused"))

    @Volatile
    private var sessionLive = true

    @Volatile
    private var inForeground = true

    @Volatile
    private var livenessAnswer: LivenessResult = LivenessResult.Live

    @Test
    fun liveSessionCloseInForegroundHoldsTwoSecondsThenReconnects() = runTest {
        val attempts = ScriptedAttempts(this, listOf(SshAuthResult.Success))
        val supervisor = lazySupervisor(attempts)
        sessionLive = false

        supervisor.sessionLost(IOException("reset"))
        assertEquals(SessionSupervisor.State.LossHold, supervisor.state.value)
        assertEquals(SshLaneState.LossHold, supervisor.state.value.toSshLaneState())

        // No attempt starts before 2 s (D2).
        advanceTimeBy(1_900.milliseconds)
        runCurrent()
        assertEquals(SessionSupervisor.State.LossHold, supervisor.state.value)
        assertTrue(attempts.times.isEmpty())

        advanceTimeBy(100.milliseconds)
        runCurrent()
        assertEquals(listOf(2_000L), attempts.times)
        assertEquals(SessionSupervisor.State.Live, supervisor.state.value)
        assertTrue("reconnected" in events.log)
    }

    @Test
    fun liveSessionCloseInBackgroundMovesToDormantWithZeroAttempts() = runTest {
        inForeground = false
        sessionLive = false
        val attempts = ScriptedAttempts(this, listOf(SshAuthResult.Success))
        val supervisor = lazySupervisor(attempts)

        supervisor.sessionLost(IOException("reset"))
        advanceTimeBy(10.minutes)
        runCurrent()

        assertEquals(SessionSupervisor.State.Dormant, supervisor.state.value)
        assertTrue(attempts.times.isEmpty())
    }

    @Test
    fun livenessFailureInForegroundMovesToLossHoldAndInBackgroundMovesToDormant() = runTest {
        val attempts = ScriptedAttempts(this, listOf(SshAuthResult.Success))
        val fgSupervisor = lazySupervisor(attempts)
        sessionLive = true

        // Foreground liveness failure enters LossHold even while isSessionLive() is still true.
        fgSupervisor.livenessFailed()
        assertEquals(SessionSupervisor.State.LossHold, fgSupervisor.state.value)
        advanceTimeBy(2.seconds)
        runCurrent()
        assertEquals(listOf(2_000L), attempts.times)
        assertEquals(SessionSupervisor.State.Live, fgSupervisor.state.value)

        // Background liveness failure enters Dormant with zero attempts.
        inForeground = false
        fgSupervisor.livenessFailed()
        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(SessionSupervisor.State.Dormant, fgSupervisor.state.value)
        assertEquals(1, attempts.times.size)
    }

    @Test
    fun lossHoldRulesForNetworkEventBackgroundSshKeyAndOperation() = runTest {
        // 1. Network event in 2 s moves LossHold -> NetworkSettle (no attempt at 2 s).
        val attempts1 = ScriptedAttempts(this, listOf(SshAuthResult.Success))
        val s1 = lazySupervisor(attempts1)
        sessionLive = false
        s1.sessionLost()
        assertEquals(SessionSupervisor.State.LossHold, s1.state.value)
        advanceTimeBy(500.milliseconds)
        runCurrent()
        s1.networkChanged()
        assertEquals(SessionSupervisor.State.NetworkSettle, s1.state.value)
        advanceTimeBy(4_900.milliseconds)
        runCurrent()
        assertTrue(attempts1.times.isEmpty(), "No attempt before 5 s settle ends")
        advanceTimeBy(100.milliseconds)
        runCurrent()
        assertEquals(listOf(5_500L), attempts1.times)
        assertEquals(SessionSupervisor.State.Live, s1.state.value)

        // 2. SSH key in LossHold does NOT start a reconnect (R8).
        val attempts2 = ScriptedAttempts(this, listOf(SshAuthResult.Success))
        val s2 = lazySupervisor(attempts2)
        s2.sessionLost()
        assertEquals(SessionSupervisor.State.LossHold, s2.state.value)
        s2.triggerReconnect(SessionSupervisor.ReconnectTrigger.SshKey)
        runCurrent()
        assertEquals(SessionSupervisor.State.LossHold, s2.state.value)
        assertTrue(attempts2.times.isEmpty())

        // 3. SSH operation in LossHold starts Reconnecting at once.
        s2.triggerReconnect(SessionSupervisor.ReconnectTrigger.SshOperation)
        runCurrent()
        assertEquals(SessionSupervisor.State.Live, s2.state.value)
        assertEquals(1, attempts2.times.size)

        // 4. Background move in LossHold moves to Dormant with no attempt.
        val attempts3 = ScriptedAttempts(this, listOf(SshAuthResult.Success))
        val s3 = lazySupervisor(attempts3)
        s3.sessionLost()
        assertEquals(SessionSupervisor.State.LossHold, s3.state.value)
        inForeground = false
        s3.onForegroundChanged(inForeground = false)
        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(SessionSupervisor.State.Dormant, s3.state.value)
        assertTrue(attempts3.times.isEmpty())
    }

    @Test
    fun dormantTriggersAndNetworkEvents() = runTest {
        inForeground = false
        sessionLive = false

        // 1. Network event in background keeps Dormant with zero attempts.
        val attempts1 = ScriptedAttempts(this, listOf(SshAuthResult.Success))
        val s1 = lazySupervisor(attempts1)
        s1.sessionLost()
        assertEquals(SessionSupervisor.State.Dormant, s1.state.value)
        s1.networkChanged()
        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(SessionSupervisor.State.Dormant, s1.state.value)
        assertTrue(attempts1.times.isEmpty())

        // 2. SSH key in Dormant starts Reconnecting (only state where SshKey triggers reconnect).
        s1.triggerReconnect(SessionSupervisor.ReconnectTrigger.SshKey)
        runCurrent()
        assertEquals(SessionSupervisor.State.Live, s1.state.value)
        assertEquals(1, attempts1.times.size)

        // 3. Foreground move in Dormant starts Reconnecting at once.
        val attempts2 = ScriptedAttempts(this, listOf(SshAuthResult.Success))
        val s2 = lazySupervisor(attempts2)
        s2.sessionLost()
        assertEquals(SessionSupervisor.State.Dormant, s2.state.value)
        inForeground = true
        assertFalse(s2.onForegroundChanged(inForeground = true))
        runCurrent()
        assertEquals(SessionSupervisor.State.Live, s2.state.value)
        assertEquals(1, attempts2.times.size)

        // 4. Network change in foreground moves Dormant -> NetworkSettle -> Reconnecting after 5 s.
        val attempts3 = ScriptedAttempts(this, listOf(SshAuthResult.Success))
        val s3 = lazySupervisor(attempts3)
        inForeground = false
        s3.sessionLost()
        assertEquals(SessionSupervisor.State.Dormant, s3.state.value)
        inForeground = true
        s3.networkChanged()
        assertEquals(SessionSupervisor.State.NetworkSettle, s3.state.value)
        advanceTimeBy(5.seconds)
        runCurrent()
        assertEquals(SessionSupervisor.State.Live, s3.state.value)
        assertEquals(1, attempts3.times.size)
    }

    @Test
    fun networkSettleResetsUpToFifteenSecondCapAndIgnoresSessionCloseAndSshKeys() = runTest {
        sessionLive = true
        val attempts = ScriptedAttempts(this, listOf(SshAuthResult.Success))
        val supervisor = lazySupervisor(attempts)

        // Change at t = 0 s -> enters NetworkSettle.
        supervisor.networkChanged()
        assertEquals(SessionSupervisor.State.NetworkSettle, supervisor.state.value)

        // Session close does nothing in NetworkSettle.
        sessionLive = false
        supervisor.sessionLost(IOException("reset during settle"))
        assertEquals(SessionSupervisor.State.NetworkSettle, supervisor.state.value)

        // SSH key does nothing in NetworkSettle (R6).
        supervisor.triggerReconnect(SessionSupervisor.ReconnectTrigger.SshKey)
        assertEquals(SessionSupervisor.State.NetworkSettle, supervisor.state.value)

        // Repeated network changes every 3 s reset the 5 s timer up to the 15 s cap.
        for (tick in 1..4) {
            advanceTimeBy(3.seconds)
            runCurrent()
            assertEquals(SessionSupervisor.State.NetworkSettle, supervisor.state.value, "Still settling at ${tick * 3} s")
            assertTrue(attempts.times.isEmpty())
            supervisor.networkChanged()
        }
        // At t = 12 s, remaining cap is 3 s (15 s total), NOT 5 s.
        advanceTimeBy(2_900.milliseconds)
        runCurrent()
        assertEquals(SessionSupervisor.State.NetworkSettle, supervisor.state.value)
        assertTrue(attempts.times.isEmpty())

        advanceTimeBy(100.milliseconds)
        runCurrent()
        assertEquals(listOf(15_000L), attempts.times)
        assertEquals(SessionSupervisor.State.Live, supervisor.state.value)
    }

    @Test
    fun networkSettleEndsWithLivenessCheckWhenSessionIsOpen() = runTest {
        sessionLive = true
        livenessAnswer = LivenessResult.Live
        var livenessCalls = 0
        val attempts = ScriptedAttempts(this, listOf(SshAuthResult.Success))
        val supervisor = lazySupervisor(
            attempts = attempts,
            checkLiveness = {
                livenessCalls++
                livenessAnswer
            },
        )

        // Pass: returns to Live with onLivenessVerified and zero reconnect attempts.
        supervisor.networkChanged()
        advanceTimeBy(5.seconds)
        runCurrent()
        assertEquals(1, livenessCalls)
        assertEquals(SessionSupervisor.State.Live, supervisor.state.value)
        assertTrue(attempts.times.isEmpty())
        assertTrue("liveness verified true" in events.log)

        // Fail: moves straight to Reconnecting without an extra 2 s LossHold.
        livenessAnswer = LivenessResult.Dead(sessionId = 1L)
        supervisor.networkChanged()
        advanceTimeBy(5.seconds)
        runCurrent()
        assertEquals(2, livenessCalls)
        assertEquals(listOf(10_000L), attempts.times)
        assertEquals(SessionSupervisor.State.Live, supervisor.state.value)
    }

    @Test
    fun networkSettleExitsOnBackgroundMoveNetworkLostAndSshOperation() = runTest {
        val attempts = ScriptedAttempts(this, listOf(SshAuthResult.Success))
        val supervisor = lazySupervisor(attempts)

        // 1. Background move while session open -> Live.
        sessionLive = true
        supervisor.networkChanged()
        assertEquals(SessionSupervisor.State.NetworkSettle, supervisor.state.value)
        inForeground = false
        supervisor.onForegroundChanged(inForeground = false)
        assertEquals(SessionSupervisor.State.Live, supervisor.state.value)

        // 2. Background move while session closed -> Dormant.
        inForeground = true
        supervisor.networkChanged()
        sessionLive = false
        inForeground = false
        supervisor.onForegroundChanged(inForeground = false)
        assertEquals(SessionSupervisor.State.Dormant, supervisor.state.value)

        // 3. Network lost in NetworkSettle -> Dormant.
        inForeground = true
        supervisor.networkChanged()
        assertEquals(SessionSupervisor.State.NetworkSettle, supervisor.state.value)
        supervisor.networkLost()
        assertEquals(SessionSupervisor.State.Dormant, supervisor.state.value)

        // 4. SSH operation in NetworkSettle -> Reconnecting at once.
        supervisor.networkChanged()
        assertEquals(SessionSupervisor.State.NetworkSettle, supervisor.state.value)
        supervisor.triggerReconnect(SessionSupervisor.ReconnectTrigger.SshOperation)
        runCurrent()
        assertEquals(SessionSupervisor.State.Live, supervisor.state.value)
        assertEquals(1, attempts.times.size)
    }

    @Test
    fun reconnectingMovesToNetworkSettleInForegroundAndDormantInBackgroundWhenNoOperationWaits() = runTest {
        // 1. Reconnecting -> NetworkSettle on foreground network change.
        val attempts1 = ScriptedAttempts(this, listOf(networkError, SshAuthResult.Success))
        val s1 = lazySupervisor(attempts1)
        sessionLive = false
        s1.triggerReconnect(SessionSupervisor.ReconnectTrigger.UserOrForeground)
        runCurrent()
        assertIs<SessionSupervisor.State.Reconnecting>(s1.state.value)
        s1.networkChanged()
        assertEquals(SessionSupervisor.State.NetworkSettle, s1.state.value)
        advanceTimeBy(5.seconds)
        runCurrent()
        assertEquals(SessionSupervisor.State.Live, s1.state.value)

        // 2. Reconnecting -> Dormant on background move when no SSH-only operation waits.
        val attempts2 = ScriptedAttempts(this, listOf(networkError, networkError, SshAuthResult.Success))
        val s2 = lazySupervisor(attempts2)
        s2.triggerReconnect(SessionSupervisor.ReconnectTrigger.UserOrForeground)
        runCurrent()
        assertIs<SessionSupervisor.State.Reconnecting>(s2.state.value)
        inForeground = false
        s2.onForegroundChanged(inForeground = false)
        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(SessionSupervisor.State.Dormant, s2.state.value)
        assertEquals(1, attempts2.times.size)

        // 3. While an SSH-only operation waits in background, Reconnecting completes the attempt then goes Dormant.
        val gate = CompletableDeferred<SshAuthResult>()
        val s3 = lazySupervisor(attempt = { gate.await() })
        inForeground = false
        s3.sessionLost()
        assertEquals(SessionSupervisor.State.Dormant, s3.state.value)
        val opResult = async {
            s3.withPendingSshOperation {
                s3.triggerReconnect(SessionSupervisor.ReconnectTrigger.SshOperation)
                s3.awaitCurrentAttempt()
            }
        }
        runCurrent()
        assertIs<SessionSupervisor.State.Reconnecting>(s3.state.value)
        // Background notification does not cancel while op waits.
        s3.onForegroundChanged(inForeground = false)
        assertIs<SessionSupervisor.State.Reconnecting>(s3.state.value)
        gate.complete(networkError)
        runCurrent()
        assertFalse(opResult.await())
        assertEquals(SessionSupervisor.State.Dormant, s3.state.value)
    }

    @Test
    fun causeClassesClassifyEveryResultCorrectly() {
        val key = KnownHost(
            host = "devbox",
            port = 22,
            keyType = "ssh-ed25519",
            fingerprint = "SHA256:a",
            publicKey = "AAAA",
        )

        // NeedsLogin class.
        assertEquals(
            SessionSupervisor.LazyFailureClass.NeedsLogin,
            SessionSupervisor.classifyLazyFailure(
                SshAuthResult.UserAuthRequired("k", UserAuthOutcome.NoUi, keyNeedsUserForEachSign = false),
            ),
        )
        assertEquals(
            SessionSupervisor.LazyFailureClass.NeedsLogin,
            SessionSupervisor.classifyLazyFailure(SshAuthResult.InputRequired("devbox:22", timedOut = false)),
        )
        assertEquals(
            SessionSupervisor.LazyFailureClass.NeedsLogin,
            SessionSupervisor.classifyLazyFailure(SshAuthResult.InputCancelled("devbox:22")),
        )
        assertEquals(
            SessionSupervisor.LazyFailureClass.NeedsLogin,
            SessionSupervisor.classifyLazyFailure(SshAuthResult.Failed(MissingSecretException("devbox"))),
        )
        assertEquals(
            SessionSupervisor.LazyFailureClass.NeedsLogin,
            SessionSupervisor.classifyLazyFailure(
                SshAuthResult.Failed(RuntimeException("outer", MissingSecretException("devbox"))),
            ),
        )

        // Stopped class.
        val stoppedResults = listOf(
            SshAuthResult.HostKeyUnknown(key),
            SshAuthResult.HostKeyChanged(known = key, presented = key.copy(fingerprint = "SHA256:b")),
            SshAuthResult.AuthFailed("Auth fail"),
            SshAuthResult.KeyMissing("k"),
            SshAuthResult.UserAuthRequired("k", keyNeedsUserForEachSign = true),
            SshAuthResult.LocalNetworkBlocked("192.168.1.5:22"),
        )
        for (res in stoppedResults) {
            assertEquals(
                SessionSupervisor.LazyFailureClass.Stopped,
                SessionSupervisor.classifyLazyFailure(res),
                "Expected Stopped for $res",
            )
        }

        // Failed class.
        assertEquals(
            SessionSupervisor.LazyFailureClass.Failed,
            SessionSupervisor.classifyLazyFailure(SshAuthResult.Failed(IllegalStateException("Algorithm mismatch"))),
        )
    }

    @Test
    fun needsLoginAndFailedRetryOnlyOnTapOrForegroundMoveAndStoppedNeverRetries() = runTest {
        sessionLive = false

        // 1. NeedsLogin: ignores SshKey, SshOperation, networkChanged; retries on UserOrForeground.
        val needsLoginResult = SshAuthResult.UserAuthRequired("k", UserAuthOutcome.Cancelled)
        val attemptsLogin = ScriptedAttempts(this, listOf(needsLoginResult, SshAuthResult.Success))
        val sLogin = lazySupervisor(attemptsLogin)
        sLogin.triggerReconnect(SessionSupervisor.ReconnectTrigger.UserOrForeground)
        runCurrent()
        assertEquals(SessionSupervisor.State.NeedsLogin(needsLoginResult), sLogin.state.value)

        sLogin.triggerReconnect(SessionSupervisor.ReconnectTrigger.SshKey)
        sLogin.triggerReconnect(SessionSupervisor.ReconnectTrigger.SshOperation)
        sLogin.networkChanged()
        sLogin.networkLost()
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(1, attemptsLogin.times.size)
        assertEquals(SessionSupervisor.State.NeedsLogin(needsLoginResult), sLogin.state.value)

        assertFalse(sLogin.onForegroundChanged(inForeground = true))
        runCurrent()
        assertEquals(2, attemptsLogin.times.size)
        assertEquals(SessionSupervisor.State.Live, sLogin.state.value)

        // 2. Failed (R3): ignores SshKey, SshOperation, networkChanged; retries on UserOrForeground.
        val failedResult = SshAuthResult.Failed(IllegalStateException("kex fail"))
        val attemptsFailed = ScriptedAttempts(this, listOf(failedResult, SshAuthResult.Success))
        val sFailed = lazySupervisor(attemptsFailed)
        sFailed.triggerReconnect(SessionSupervisor.ReconnectTrigger.UserOrForeground)
        runCurrent()
        assertEquals(SessionSupervisor.State.Failed(failedResult), sFailed.state.value)

        sFailed.triggerReconnect(SessionSupervisor.ReconnectTrigger.SshKey)
        sFailed.triggerReconnect(SessionSupervisor.ReconnectTrigger.SshOperation)
        sFailed.networkChanged()
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(1, attemptsFailed.times.size)
        assertEquals(SessionSupervisor.State.Failed(failedResult), sFailed.state.value)

        sFailed.triggerReconnect(SessionSupervisor.ReconnectTrigger.UserOrForeground)
        runCurrent()
        assertEquals(2, attemptsFailed.times.size)
        assertEquals(SessionSupervisor.State.Live, sFailed.state.value)

        // 3. Stopped: foreground move and tap on mark do nothing.
        val stoppedResult = SshAuthResult.AuthFailed("Auth fail")
        val attemptsStopped = ScriptedAttempts(this, listOf(stoppedResult, SshAuthResult.Success))
        val sStopped = lazySupervisor(attemptsStopped)
        sStopped.triggerReconnect(SessionSupervisor.ReconnectTrigger.UserOrForeground)
        runCurrent()
        assertEquals(SessionSupervisor.State.Stopped, sStopped.state.value)

        assertFalse(sStopped.onForegroundChanged(inForeground = true))
        sStopped.triggerReconnect(SessionSupervisor.ReconnectTrigger.UserOrForeground)
        sStopped.networkChanged()
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(1, attemptsStopped.times.size)
        assertEquals(SessionSupervisor.State.Stopped, sStopped.state.value)
    }

    @Test
    fun controlPollSuspendsThroughAllNonLiveStatesAndExitsOnlyOnStopped() = runTest {
        sessionLive = false
        val attempts = ScriptedAttempts(
            this,
            listOf(
                SshAuthResult.UserAuthRequired("k", UserAuthOutcome.NoUi),
                SshAuthResult.Success,
                SshAuthResult.AuthFailed("refused"),
            ),
        )
        val supervisor = lazySupervisor(attempts)

        // Move Live -> LossHold -> Reconnecting -> NeedsLogin.
        supervisor.sessionLost()
        val pollWaiting = async { supervisor.awaitLive() }
        runCurrent()
        assertFalse(pollWaiting.isCompleted, "Poll must pause in LossHold")

        advanceTimeBy(2.seconds)
        runCurrent()
        assertIs<SessionSupervisor.State.NeedsLogin>(supervisor.state.value)
        assertFalse(pollWaiting.isCompleted, "Poll must stay paused in NeedsLogin, not exit")

        // Move NeedsLogin -> Reconnecting -> Live: poll resumes with true.
        supervisor.triggerReconnect(SessionSupervisor.ReconnectTrigger.UserOrForeground)
        runCurrent()
        assertTrue(pollWaiting.await(), "Poll must resume when state returns to Live")

        // Move Live -> LossHold -> Reconnecting -> Stopped: poll exits with false.
        supervisor.sessionLost()
        val pollStopped = async { supervisor.awaitLive() }
        advanceTimeBy(2.seconds)
        runCurrent()
        assertEquals(SessionSupervisor.State.Stopped, supervisor.state.value)
        assertFalse(pollStopped.await(), "Poll must exit on Stopped")
    }

    @Test
    fun fastFailureInLazyAttemptNeverOvertakesInitialReconnectingNotification() = runBlocking {
        // Real threads: a fast non-network failure on Dispatchers.IO must not finish before onReconnecting runs.
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            repeat(200) {
                val trace = CopyOnWriteArrayList<String>()
                var observedLane: MoshControlLaneState = MoshControlLaneState.Open
                var observedSshLane: SshLaneState = SshLaneState.Live
                val needsUserDone = CompletableDeferred<Unit>()
                val lazyNeedsLoginDone = CompletableDeferred<Unit>()
                val raceEvents = object : SessionEvents {
                    override fun onReconnecting(machineId: String, cause: Throwable?) {
                        trace += "reconnecting"
                        observedLane = MoshControlLaneState.Offline
                        observedSshLane = SshLaneState.Reconnecting
                    }

                    override fun onReconnectFailed(
                        machineId: String,
                        failures: Int,
                        result: SshAuthResult.NetworkError,
                        nextDelay: Duration,
                    ) = Unit

                    override suspend fun onReconnected(machineId: String) = Unit

                    override suspend fun onNeedsUser(machineId: String, result: SshAuthResult) {
                        trace += "needs_user"
                        needsUserDone.complete(Unit)
                    }

                    override fun onLazyStateChanged(
                        machineId: String,
                        laneState: MoshControlLaneState,
                        sshLaneState: SshLaneState,
                        cause: String?,
                    ) {
                        trace += "state:$laneState/$sshLaneState"
                        observedLane = laneState
                        observedSshLane = sshLaneState
                        if (laneState == MoshControlLaneState.NeedsLogin) {
                            lazyNeedsLoginDone.complete(Unit)
                        }
                    }
                }
                val supervisor = SessionSupervisor(
                    machineId = MACHINE_ID,
                    scope = ioScope,
                    delayAfter = ::noJitterDelay,
                    isSessionLive = { false },
                    attempt = { SshAuthResult.UserAuthRequired("k1", UserAuthOutcome.NoUi) },
                    events = raceEvents,
                    lazyMode = true,
                    isInForeground = { false },
                )
                try {
                    supervisor.sessionLost()
                    assertEquals(SessionSupervisor.State.Dormant, supervisor.state.value)
                    supervisor.triggerReconnect(SessionSupervisor.ReconnectTrigger.SshOperation)
                    withTimeout(2.seconds) {
                        supervisor.state.first { it is SessionSupervisor.State.NeedsLogin }
                        needsUserDone.await()
                        lazyNeedsLoginDone.await()
                    }
                    assertEquals(
                        listOf(
                            "state:Offline/Dormant",
                            "state:Offline/Reconnecting",
                            "reconnecting",
                            "needs_user",
                            "state:NeedsLogin/NeedsLogin",
                        ),
                        trace,
                    )
                    assertEquals(MoshControlLaneState.NeedsLogin, observedLane)
                    assertEquals(SshLaneState.NeedsLogin, observedSshLane)
                } finally {
                    supervisor.stop()
                }
            }
        } finally {
            ioScope.cancel()
        }
    }

    private fun TestScope.lazySupervisor(
        attempts: ScriptedAttempts,
        checkLiveness: (suspend () -> LivenessResult)? = { livenessAnswer },
    ): SessionSupervisor = lazySupervisor(attempt = attempts::next, checkLiveness = checkLiveness)

    private fun TestScope.lazySupervisor(
        attempt: suspend () -> SshAuthResult,
        checkLiveness: (suspend () -> LivenessResult)? = { livenessAnswer },
    ): SessionSupervisor =
        SessionSupervisor(
            machineId = MACHINE_ID,
            scope = backgroundScope,
            delayAfter = ::noJitterDelay,
            isSessionLive = { sessionLive },
            attempt = attempt,
            events = events,
            lazyMode = true,
            isInForeground = { inForeground },
            checkLiveness = checkLiveness,
            timeSource = testScheduler.timeSource,
        )

    private fun noJitterDelay(failures: Int): Duration =
        ReconnectBackoff.BASE_DELAYS[(failures - 1).coerceAtMost(ReconnectBackoff.BASE_DELAYS.lastIndex)]

    private inner class ScriptedAttempts(private val testScope: TestScope, results: List<SshAuthResult>) {
        val times: MutableList<Long> = CopyOnWriteArrayList()
        private val remaining = ArrayDeque(results)

        fun next(): SshAuthResult {
            times += testScope.testScheduler.currentTime
            return remaining.removeFirstOrNull() ?: networkError
        }
    }

    private class RecordingLazyEvents : SessionEvents {
        val log: MutableList<String> = CopyOnWriteArrayList()

        override fun onReconnecting(machineId: String, cause: Throwable?) {
            log += "reconnecting"
        }

        override fun onReconnectFailed(
            machineId: String,
            failures: Int,
            result: SshAuthResult.NetworkError,
            nextDelay: Duration,
        ) {
            log += "failed $failures $nextDelay"
        }

        override suspend fun onReconnected(machineId: String) {
            log += "reconnected"
        }

        override suspend fun onNeedsUser(machineId: String, result: SshAuthResult) {
            log += "needs user $result"
        }

        override fun onLazyStateChanged(
            machineId: String,
            laneState: MoshControlLaneState,
            sshLaneState: SshLaneState,
            cause: String?,
        ) {
            log += "state $laneState/$sshLaneState"
        }

        override suspend fun onLivenessVerified(machineId: String, afterNetworkChange: Boolean) {
            log += "liveness verified $afterNetworkChange"
        }
    }

    private companion object {
        const val MACHINE_ID = "workbox"
    }
}
