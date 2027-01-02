package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.RoamingStatus
import com.toxicbakery.app.bison.model.SshAuthMethod
import com.toxicbakery.app.bison.model.TransportMode
import com.toxicbakery.app.bison.mosh.ssp.DatagramPort
import com.toxicbakery.app.bison.mosh.ssp.MoshConnection
import com.toxicbakery.app.bison.mosh.ssp.SspTransport
import com.toxicbakery.app.bison.mosh.surface.MoshPaneMark
import com.toxicbakery.app.bison.mosh.surface.MoshPaneMarkInfo
import com.toxicbakery.app.bison.mosh.term.MoshScreen
import com.toxicbakery.app.bison.mosh.wire.Datagram
import com.toxicbakery.app.bison.mosh.wire.Direction
import com.toxicbakery.app.bison.mosh.wire.Fragment
import com.toxicbakery.app.bison.mosh.wire.FragmentAssembler
import com.toxicbakery.app.bison.mosh.wire.HostDiff
import com.toxicbakery.app.bison.mosh.wire.HostEvent
import com.toxicbakery.app.bison.mosh.wire.Instruction
import com.toxicbakery.app.bison.mosh.wire.MoshCipher
import com.toxicbakery.app.bison.mosh.wire.MoshKey
import com.toxicbakery.app.bison.mosh.wire.UserDiff
import com.toxicbakery.app.bison.mosh.wire.UserEvent
import com.toxicbakery.app.bison.mosh.wire.Zlib
import com.toxicbakery.app.bison.protocol.AgentStatus
import com.toxicbakery.app.bison.protocol.ClientShellAgent
import com.toxicbakery.app.bison.protocol.ClientShellPane
import com.toxicbakery.app.bison.protocol.ClientShellSnapshot
import com.toxicbakery.app.bison.protocol.ClientShellTab
import com.toxicbakery.app.bison.protocol.ClientShellWorkspace
import com.toxicbakery.app.bison.protocol.PaneLayoutPane
import com.toxicbakery.app.bison.protocol.PaneLayoutSnapshot
import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame
import com.toxicbakery.app.bison.protocol.PaneSurfaceScroll
import com.toxicbakery.app.bison.protocol.SurfaceRect
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Virtual-time unit tests for the PR 11 lifecycle rules in [MoshUdpEngine], [MoshBootstrap], and [SshTransportManager]:
 * hidden-pane detach, restart backoff and 2-failure limit, silence watchdog, D4 window and `ps -p` check, parked wake
 * with R10, 3-minute background detach, long-background injected clock, `MoshOnly` fallbacks, and roaming state.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MoshEngineLifecycleUnitTest {

    @Test
    fun hiddenPaneDetachesAfter15sAndReturningBefore15sCancelsDetach() = runTest {
        val h = createVirtualHarness()
        val peer1 = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 101L)
        val peer2 = h.openPeer(paneId = "w1:p2", terminalId = "term-2", pid = 102L)
        h.attach(listOf(peer1, peer2), twoPaneSnapshot(), twoPaneLayout())

        // Hide w1:p2 (switch to single-pane layout showing only w1:p1).
        h.engine.onControlSnapshot(MACHINE_ID, onePaneSnapshot("w1:p1", "term-1"), onePaneLayout("w1:p1"), emptyMap(), emptyMap())
        advanceTimeBy(14.seconds)
        runCurrent()
        assertTrue(h.engine.isPaneSessionActive(MACHINE_ID, "w1:p2"), "Hidden pane must stay active before 15 s")

        // Bring w1:p2 back at 14 s -> cancels detach timer.
        h.engine.onControlSnapshot(MACHINE_ID, twoPaneSnapshot(), twoPaneLayout(), emptyMap(), emptyMap())
        advanceTimeBy(20.seconds)
        runCurrent()
        assertTrue(h.engine.isPaneSessionActive(MACHINE_ID, "w1:p2"), "Returning pane must cancel detach")
        assertFalse(peer2.sawDetachSequence)

        // Hide w1:p2 again and let the full 15 s pass -> sends 0x02 q detach and closes session.
        h.engine.onControlSnapshot(MACHINE_ID, onePaneSnapshot("w1:p1", "term-1"), onePaneLayout("w1:p1"), emptyMap(), emptyMap())
        advanceTimeBy(15.seconds + 100.milliseconds)
        runCurrent()

        assertTrue(peer2.sawDetachSequence, "Hidden pane must receive 0x02 q detach after 15 s")
        assertFalse(h.engine.isPaneSessionActive(MACHINE_ID, "w1:p2"))
        assertTrue(h.engine.isPaneSessionActive(MACHINE_ID, "w1:p1"))
        h.closeAll()
    }

    @Test
    fun restartBackoffIs5s30s120sAndTwoFailedStartsIn10MinutesFallBackAndResetOnNetworkChange() = runTest {
        val h = createVirtualHarness()
        val peer1 = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 201L)
        h.attach(listOf(peer1), onePaneSnapshot("w1:p1", "term-1"), onePaneLayout("w1:p1"))

        val startTimesMs = mutableListOf<Long>()
        var nextBehavior: () -> MoshPaneAttachResult = {
            MoshPaneAttachResult.Failed("w1:p1", "term-1", "Mosh failed: boom")
        }
        h.hostOps.onStartPanes = { panes, _ ->
            startTimesMs += testScheduler.currentTime
            val pane = panes.first()
            MoshBootstrapBatchResult(
                paneResults = mapOf(pane.paneId to nextBehavior()),
                udpBlockedReason = null,
            )
        }

        // End session 1 -> 1st restart waits 5 s (and fails -> failure #1).
        val end1At = testScheduler.currentTime
        peer1.sendEndState()
        runCurrent()
        assertFalse(h.engine.isPaneSessionActive(MACHINE_ID, "w1:p1"))

        advanceTimeBy(4.seconds + 900.milliseconds)
        runCurrent()
        assertEquals(0, startTimesMs.size, "First restart must wait 5 s")

        advanceTimeBy(200.milliseconds)
        runCurrent()
        assertEquals(1, startTimesMs.size)
        assertEquals(end1At + 5_000L, startTimesMs[0])

        // 2nd restart waits 30 s from t=5_000 (currentTime is 5_100 -> 29_800 ms reaches 34_900 ms).
        advanceTimeBy(29.seconds + 800.milliseconds)
        runCurrent()
        assertEquals(1, startTimesMs.size, "Second restart must wait 30 s")

        advanceTimeBy(200.milliseconds)
        runCurrent()
        assertEquals(2, startTimesMs.size)
        assertEquals(end1At + 35_000L, startTimesMs[1])

        val stateAfterLimit = assertNotNull(h.stateManager.moshMachineStates.value[MACHINE_ID])
        assertEquals(MoshPaneStatusMark.Failed, stateAfterLimit.paneStates["w1:p1"]?.mark)
        assertTrue(h.hostOps.fallbackRefreshes >= 1)

        // No 3rd restart occurs even after 5 minutes.
        advanceTimeBy(5.minutes)
        runCurrent()
        assertEquals(2, startTimesMs.size)

        // Now test 5 s -> 30 s -> 120 s on a fresh pane where starts succeed and later end.
        h.engine.onNetworkChanged(MACHINE_ID, NetworkBinding("net-reset"))
        runCurrent()

        val peerA = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 202L)
        val peerB = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 203L)
        val peerC = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 204L)
        val peerD = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 205L)
        val queue = ArrayDeque(listOf(peerB, peerC, peerD))
        startTimesMs.clear()
        nextBehavior = {
            val next = queue.removeFirst()
            next.toAttachedResult()
        }

        h.attach(listOf(peerA), onePaneSnapshot("w1:p1", "term-1"), onePaneLayout("w1:p1"))

        val t0 = testScheduler.currentTime
        peerA.sendEndState()
        runCurrent()
        advanceTimeBy(5.seconds + 10.milliseconds)
        runCurrent()
        assertEquals(1, startTimesMs.size)
        assertEquals(t0 + 5_000L, startTimesMs[0])

        val t1 = testScheduler.currentTime
        peerB.sendEndState()
        runCurrent()
        advanceTimeBy(30.seconds + 10.milliseconds)
        runCurrent()
        assertEquals(2, startTimesMs.size)
        assertEquals(t1 + 30_000L, startTimesMs[1])

        val t2 = testScheduler.currentTime
        peerC.sendEndState()
        runCurrent()
        advanceTimeBy(119.seconds)
        runCurrent()
        assertEquals(2, startTimesMs.size, "Third restart must wait 120 s")
        advanceTimeBy(2.seconds)
        runCurrent()
        assertEquals(3, startTimesMs.size)
        assertEquals(t2 + 120_000L, startTimesMs[2])

        h.closeAll()
    }

    @Test
    fun silenceRuleOpensNewSocketAt10sThenRestartsAndIsSuppressedAfterNetworkChange() = runTest {
        val h = createVirtualHarness()
        val peer1 = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 301L)
        val peer2 = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 302L)
        h.hostOps.onStartPanes = { _, _ ->
            MoshBootstrapBatchResult(mapOf("w1:p1" to peer2.toAttachedResult()), null)
        }
        h.attach(listOf(peer1), onePaneSnapshot("w1:p1", "term-1"), onePaneLayout("w1:p1"))

        // Server stops replying -> at 10 s engine opens a new socket; after 3 s more silence it stops PID 301 and restarts.
        peer1.dropAll = true
        val reopensBefore = peer1.port.reopenCount
        advanceTimeBy(9.seconds)
        runCurrent()
        assertTrue(h.engine.isPaneSessionActive(MACHINE_ID, "w1:p1"))

        advanceTimeBy(1.seconds + 500.milliseconds)
        runCurrent()
        assertTrue(peer1.port.reopenCount > reopensBefore, "Silence rule must open a new socket at 10 s")
        assertTrue(h.engine.isPaneSessionActive(MACHINE_ID, "w1:p1"), "Must wait post-roam grace before restart")

        advanceTimeBy(3.seconds)
        runCurrent()
        assertTrue(
            h.hostOps.stoppedProcesses.any { it.pid == 301L },
            "Silence rule must stop silent server PID 301",
        )

        // After 5 s backoff, peer2 attaches.
        advanceTimeBy(5.seconds + 100.milliseconds)
        runCurrent()
        assertTrue(h.engine.isPaneSessionActive(MACHINE_ID, "w1:p1"))
        assertEquals(listOf(302L), h.engine.activeServerProcesses(MACHINE_ID).map { it.pid })
        h.closeAll()
    }

    @Test
    fun d4ChecksPsBeforeUdpBlockedRetriesFailedStopTracksNotConfirmedAndCancelsOnReply() = runTest {
        val h = createVirtualHarness()
        val peer1 = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 401L)
        h.attach(listOf(peer1), onePaneSnapshot("w1:p1", "term-1"), onePaneLayout("w1:p1"))

        // Case A: Reply arrives before SSH lane is verified -> cancels D4.
        peer1.dropAll = true
        h.engine.onNetworkChanged(MACHINE_ID, NetworkBinding("net-a"))
        advanceTimeBy(1.seconds)
        runCurrent()
        peer1.dropAll = false
        peer1.sendHeartbeat()
        runCurrent()
        advanceTimeBy(3.seconds)
        runCurrent()
        h.engine.onControlLaneLive(MACHINE_ID, verifiedAfterChange = true)
        runCurrent()
        assertIs<ActiveBackbone.MoshUdp>(h.stateManager.activeTransportBackbone.value[MACHINE_ID])
        assertTrue(h.engine.isPaneSessionActive(MACHINE_ID, "w1:p1"))

        // Case B: Dead PID from ps -p gives restart rule, NOT D4.
        val peerRestarted = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 402L)
        h.hostOps.onStartPanes = { _, _ ->
            MoshBootstrapBatchResult(mapOf("w1:p1" to peerRestarted.toAttachedResult()), null)
        }
        h.hostOps.alivePidsResult = emptySet() // ps -p reports PID 401 dead
        peer1.dropAll = true
        h.engine.onNetworkChanged(MACHINE_ID, NetworkBinding("net-b"))
        advanceTimeBy(3.seconds + 100.milliseconds)
        runCurrent()
        h.engine.onControlLaneLive(MACHINE_ID, verifiedAfterChange = true)
        runCurrent()

        assertIs<ActiveBackbone.MoshUdp>(
            h.stateManager.activeTransportBackbone.value[MACHINE_ID],
            "Dead PID must trigger restart rule, not D4 switch to SshEndpoint",
        )
        assertNull(h.hostOps.recordedUdpFailures.lastOrNull())
        advanceTimeBy(5.seconds + 100.milliseconds)
        runCurrent()
        assertEquals(listOf(402L), h.engine.activeServerProcesses(MACHINE_ID).map { it.pid })

        // Case C: Alive PID + no UDP reply + unacknowledged keys + failed stop by PID -> D4 marks UdpBlocked & NotConfirmed,
        // switches to SshEndpoint, stores UDP failure, and repeats failed stop at next Live!
        h.hostOps.alivePidsResult = setOf(402L)
        h.hostOps.stopShouldSucceed = false
        peerRestarted.dropAll = true
        assertTrue(h.engine.sendInput(MACHINE_ID, "w1:p1", "a".encodeToByteArray()))
        assertTrue(h.engine.sendInput(MACHINE_ID, "w1:p1", "b".encodeToByteArray()))

        h.engine.onNetworkChanged(MACHINE_ID, NetworkBinding("net-blocked"))
        advanceTimeBy(3.seconds + 100.milliseconds)
        runCurrent()
        // Not verified yet -> D4 must wait for onControlLaneLive(verifiedAfterChange = true).
        assertIs<ActiveBackbone.MoshUdp>(h.stateManager.activeTransportBackbone.value[MACHINE_ID])

        h.engine.onControlLaneLive(MACHINE_ID, verifiedAfterChange = true)
        runCurrent()

        val backbone = assertIs<ActiveBackbone.SshEndpoint>(h.stateManager.activeTransportBackbone.value[MACHINE_ID])
        assertEquals(MoshUdpEngine.D4_UDP_BLOCKED_REASON, backbone.fallbackReason)
        val paneState = assertNotNull(h.stateManager.moshMachineStates.value[MACHINE_ID]?.paneStates?.get("w1:p1"))
        assertEquals(MoshPaneStatusMark.UdpBlocked, paneState.mark)
        assertEquals(2, paneState.unconfirmedCount)
        assertEquals(MoshUdpEngine.D4_UDP_BLOCKED_REASON, paneState.reason)
        assertEquals(listOf(MoshUdpEngine.D4_UDP_BLOCKED_REASON), h.hostOps.recordedUdpFailures)
        assertTrue(h.engine.hasPendingServerStops(MACHINE_ID), "Failed stop must stay pending for next Live")

        // Next Live repeats the failed stop by PID and clears pending stops.
        h.hostOps.stopShouldSucceed = true
        h.engine.onControlLaneLive(MACHINE_ID, verifiedAfterChange = false)
        runCurrent()
        assertFalse(h.engine.hasPendingServerStops(MACHINE_ID))
        assertTrue(h.hostOps.stoppedProcesses.any { it.pid == 402L })

        // Step 4: Next network change retries Mosh with new sessions.
        val peerRecovered = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 403L)
        h.hostOps.onStartPanes = { _, _ ->
            MoshBootstrapBatchResult(mapOf("w1:p1" to peerRecovered.toAttachedResult()), null)
        }
        h.engine.onNetworkChanged(MACHINE_ID, NetworkBinding("net-open"))
        h.engine.onControlLaneLive(MACHINE_ID, verifiedAfterChange = true)
        runCurrent()

        assertIs<ActiveBackbone.MoshUdp>(h.stateManager.activeTransportBackbone.value[MACHINE_ID])
        assertEquals(listOf(403L), h.engine.activeServerProcesses(MACHINE_ID).map { it.pid })
        h.closeAll()
    }

    @Test
    fun parkedWakeWaitsForNetworkAndR10NeverUnparksOrDeliversAfterTimeout() = runTest {
        val h = createVirtualHarness()
        val peer1 = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 501L)
        h.attach(listOf(peer1), onePaneSnapshot("w1:p1", "term-1"), onePaneLayout("w1:p1"))

        // Park the session -> 0 datagrams sent while parked.
        h.engine.setSuspended(MACHINE_ID, suspended = true)
        runCurrent()
        val sentAtPark = peer1.port.sentCount
        advanceTimeBy(30.seconds)
        runCurrent()
        assertEquals(sentAtPark, peer1.port.sentCount, "Parked session must send zero datagrams")

        // Lose network, start wake, then restore network at 3 s (within 10 s limit) -> confirms!
        h.engine.onNetworkLost()
        val wakeOk = async { h.engine.sendInputWithConfirmation(MACHINE_ID, "w1:p1", "ok\r".encodeToByteArray()) }
        advanceTimeBy(3.seconds)
        runCurrent()
        assertFalse(wakeOk.isCompleted)
        h.engine.onNetworkChanged(MACHINE_ID, NetworkBinding("net-back"))
        advanceTimeBy(500.milliseconds)
        runCurrent()
        assertEquals(MoshSendResult.Confirmed, wakeOk.await())
        assertTrue(peer1.receivedUserText.contains("ok\r"))

        // Now drop all UDP replies and attempt a wake -> hits 10 s limit -> R10!
        peer1.dropAll = true
        val wakeTimeout = async { h.engine.sendInputWithConfirmation(MACHINE_ID, "w1:p1", "late\r".encodeToByteArray()) }
        advanceTimeBy(10.seconds + 100.milliseconds)
        runCurrent()
        assertEquals(MoshSendResult.NotConfirmed, wakeTimeout.await())
        assertTrue(h.engine.isPanePoisonedByR10(MACHINE_ID, "w1:p1"))
        assertFalse(h.engine.isPaneSessionActive(MACHINE_ID, "w1:p1"))
        assertTrue(peer1.connection.isClosed, "R10 must close the poisoned connection so it can never unpark")
        assertFalse(peer1.sawDetachSequence, "R10 must never send a detach diff on the poisoned stream")

        val paneState = assertNotNull(h.stateManager.moshMachineStates.value[MACHINE_ID]?.paneStates?.get("w1:p1"))
        assertEquals(MoshPaneStatusMark.NotConfirmed, paneState.mark)
        assertTrue(paneState.unconfirmedCount >= 1)

        // Restore UDP and come to foreground: poisoned session is NEVER unparked, never delivers "late\r",
        // stops old PID 501 over SSH, and starts a fresh session (PID 502).
        peer1.dropAll = false
        val peerFresh = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 502L)
        h.hostOps.onStartPanes = { _, _ ->
            MoshBootstrapBatchResult(mapOf("w1:p1" to peerFresh.toAttachedResult()), null)
        }
        h.engine.setSuspended(MACHINE_ID, suspended = false)
        h.engine.onControlLaneLive(MACHINE_ID, verifiedAfterChange = true)
        runCurrent()

        assertFalse(peer1.receivedUserText.contains("late\r"), "R10 input must never be delivered later")
        assertTrue(h.hostOps.stoppedProcesses.any { it.pid == 501L })
        assertEquals(listOf(502L), h.engine.activeServerProcesses(MACHINE_ID).map { it.pid })
        h.closeAll()
    }

    @Test
    fun backgroundDetachAt3MinutesAndLongBackgroundClockSkipsUnparkWithNoD4() = runTest {
        val fakeRealtimeMs = AtomicLong(1_000L)
        val h = createVirtualHarness(elapsedRealtimeMs = { fakeRealtimeMs.get() })
        val peer1 = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 601L)
        h.attach(listOf(peer1), onePaneSnapshot("w1:p1", "term-1"), onePaneLayout("w1:p1"))

        // Park -> after 3 minutes virtual time, background detach sends 0x02 q and clears active Mosh session.
        h.engine.setSuspended(MACHINE_ID, suspended = true)
        runCurrent()
        advanceTimeBy(3.minutes + 100.milliseconds)
        runCurrent()

        assertTrue(peer1.sawDetachSequence, "Background detach must send 0x02 q after 3 minutes")
        assertFalse(h.engine.isSessionActive(MACHINE_ID))
        assertFalse(h.stateManager.moshMachineStates.value[MACHINE_ID]?.hasActiveSession == true)

        // Attach a fresh session and simulate CPU sleep: advance injected clock by 4 minutes WITHOUT firing the 3-min timer!
        val peer2 = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 602L)
        val peer3 = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 603L)
        h.hostOps.onStartPanes = { _, _ ->
            MoshBootstrapBatchResult(mapOf("w1:p1" to peer3.toAttachedResult()), null)
        }
        h.attach(listOf(peer2), onePaneSnapshot("w1:p1", "term-1"), onePaneLayout("w1:p1"))

        fakeRealtimeMs.set(10_000L)
        h.engine.setSuspended(MACHINE_ID, suspended = true)
        runCurrent()
        val sentBeforeSleep = peer2.port.sentCount
        // Jump elapsedRealtime by 4 minutes (simulating CPU sleep).
        fakeRealtimeMs.set(10_000L + 4.minutes.inWholeMilliseconds)

        // Move to foreground -> must NOT unpark peer2, must NOT trigger D4, must stop PID 602 and start peer3.
        h.engine.setSuspended(MACHINE_ID, suspended = false)
        h.engine.onControlLaneLive(MACHINE_ID, verifiedAfterChange = true)
        runCurrent()

        assertEquals(sentBeforeSleep, peer2.port.sentCount, "Long background must not unpark or send datagrams on old session")
        assertTrue(h.hostOps.stoppedProcesses.any { it.pid == 602L })
        assertTrue(h.hostOps.recordedUdpFailures.isEmpty(), "Long background must produce no D4")
        assertEquals(listOf(603L), h.engine.activeServerProcesses(MACHINE_ID).map { it.pid })
        h.closeAll()
    }

    @Test
    fun moshOnlyFallbacksKeepLastScreenSkipPaneReadAndRetryWithBackoff() = runTest {
        val h = createVirtualHarness()
        val peer1 = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 701L)
        peer1.sendText("FROZEN-SCREEN-DATA")
        runCurrent()

        h.attach(
            peers = listOf(peer1),
            snapshot = onePaneSnapshot("w1:p1", "term-1"),
            layout = onePaneLayout("w1:p1"),
            transportMode = TransportMode.MoshOnly,
        )
        runCurrent()

        // D4 on MoshOnly: does NOT switch to SshEndpoint, does NOT use pane.read, keeps frozen screen + mark.
        h.hostOps.alivePidsResult = setOf(701L)
        peer1.dropAll = true
        h.engine.onNetworkChanged(MACHINE_ID, NetworkBinding("net-moshonly-blocked"))
        advanceTimeBy(3.seconds + 100.milliseconds)
        runCurrent()
        h.engine.onControlLaneLive(MACHINE_ID, verifiedAfterChange = true)
        runCurrent()

        assertIs<ActiveBackbone.MoshUdp>(
            h.stateManager.activeTransportBackbone.value[MACHINE_ID],
            "MoshOnly D4 must not switch backbone to SshEndpoint",
        )
        assertTrue(h.engine.isMoshActive(MACHINE_ID), "MoshOnly must stay owned by engine")
        assertTrue("w1:p1" in h.engine.paneReadSkippedIds(MACHINE_ID), "MoshOnly must skip pane.read")
        assertEquals(0, h.hostOps.fallbackRefreshes)
        assertTrue(h.engine.paneScreenText(MACHINE_ID, "w1:p1").orEmpty().contains("FROZEN-SCREEN-DATA"))
        assertEquals(MoshPaneStatusMark.UdpBlocked, h.stateManager.moshMachineStates.value[MACHINE_ID]?.paneStates?.get("w1:p1")?.mark)

        // Next network change retries Mosh with restart backoff (5 s).
        val peer2 = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 702L)
        var startCount = 0
        h.hostOps.onStartPanes = { _, _ ->
            startCount++
            MoshBootstrapBatchResult(mapOf("w1:p1" to peer2.toAttachedResult()), null)
        }
        h.engine.onNetworkChanged(MACHINE_ID, NetworkBinding("net-moshonly-open"))
        h.engine.onControlLaneLive(MACHINE_ID, verifiedAfterChange = true)
        runCurrent()
        assertEquals(0, startCount, "MoshOnly retry must use restart backoff")

        advanceTimeBy(5.seconds + 100.milliseconds)
        runCurrent()
        assertEquals(1, startCount)
        assertTrue(h.engine.isPaneSessionActive(MACHINE_ID, "w1:p1"))
        assertEquals(listOf(702L), h.engine.activeServerProcesses(MACHINE_ID).map { it.pid })
        h.closeAll()
    }

    @Test
    fun roamingStatusAndSubmitAgentPromptFollowMoshRules() = runTest {
        val debugLog = SshDebugLog()
        val stateManager = SshStateManager()
        val surfaceBus = PaneSurfaceBus()
        val backend = RecordingSshBackend()
        val engine = MoshUdpEngine(
            sshDebugLog = debugLog,
            paneSurfaceBus = surfaceBus,
            sshStateManager = stateManager,
            timeSource = testScheduler.timeSource,
            scope = backgroundScope,
        )
        val manager = SshTransportManager(
            backend = backend,
            moshUdpEngine = engine,
            sshStateManager = stateManager,
            sshDebugLog = debugLog,
            paneSurfaceBus = surfaceBus,
            foregroundState = ForegroundState.ALWAYS,
            timeSource = testScheduler.timeSource,
            promptScope = backgroundScope,
        )
        val machine = HostMachine(
            id = MACHINE_ID,
            name = "Dev",
            hostname = "10.0.0.2",
            username = "dev",
            authMethod = SshAuthMethod.Password(),
            transportMode = TransportMode.AutoPreferMosh,
        )
        assertTrue(manager.connect(machine))

        val peer1 = FakeUdpPeer(paneId = "w1:p1", terminalId = "term-1", pid = 801L, scope = backgroundScope, timeSource = testScheduler.timeSource)
        engine.attachMachine(
            machineId = MACHINE_ID,
            snapshot = twoPaneSnapshot(),
            layout = twoPaneLayout(),
            paneScrolls = emptyMap(),
            viewportSize = 80 to 24,
            attachedSessions = listOf(peer1.toAttachedResult()),
            paneMarks = mapOf("w1:p1" to MoshPaneMarkInfo(MoshPaneMark.Mosh)),
        )
        stateManager.setBackbone(MACHINE_ID, ActiveBackbone.MoshUdp(udpPort = 60001, rttMs = 10, sessionCount = 1))
        runCurrent()

        // Control lane goes offline while Mosh pane still active -> RoamingStatus stays Healthy!
        engine.onControlLaneOffline(MACHINE_ID, MoshControlLaneState.Offline)
        assertEquals(RoamingStatus.Healthy, stateManager.roamingState.value[MACHINE_ID])

        // Prompt to named agent on pane WITHOUT a Mosh session queues when control lane is Offline.
        val sent = manager.submitAgentPrompt(MACHINE_ID, paneId = "w1:p2", agentName = "codex", prompt = "status")
        assertFalse(sent)
        assertEquals(1, stateManager.queuedPromptsForPane(MACHINE_ID, "w1:p2").size)

        // Background network change on Mosh machine skips SSH checkLiveness.
        manager.setSurfaceLease(MACHINE_ID, active = false)
        assertEquals(RoamingStatus.SurfaceParked, stateManager.roamingState.value[MACHINE_ID])
        val checksBefore = backend.calls.count { it.startsWith("checkLiveness") }
        manager.onNetworkAvailable(MACHINE_ID, NetworkBinding("net-bg"))
        assertEquals(
            checksBefore,
            backend.calls.count { it.startsWith("checkLiveness") },
            "Background network change on Mosh must skip SSH checkLiveness",
        )
        assertEquals(RoamingStatus.SurfaceParked, stateManager.roamingState.value[MACHINE_ID])

        engine.closeLocalSessions(MACHINE_ID)
    }

    @Test
    fun silenceWatchdogStaysActiveWhenEngineScopeRunsEagerlyDuringAttach() = runTest {
        val eagerScope = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
        val h = createVirtualHarness(engineScope = eagerScope)
        val peer1 = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 901L)
        val peer2 = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 902L)
        h.hostOps.onStartPanes = { _, _ ->
            MoshBootstrapBatchResult(mapOf("w1:p1" to peer2.toAttachedResult()), null)
        }
        h.attach(listOf(peer1), onePaneSnapshot("w1:p1", "term-1"), onePaneLayout("w1:p1"))

        peer1.dropAll = true
        advanceTimeBy(10.seconds + 3.seconds + 5.seconds + 200.milliseconds)
        runCurrent()

        assertTrue(
            h.hostOps.stoppedProcesses.any { it.pid == 901L },
            "Eagerly scheduled silence watchdog must stop silent PID 901",
        )
        assertEquals(listOf(902L), h.engine.activeServerProcesses(MACHINE_ID).map { it.pid })
        h.closeAll()
    }

    @Test
    fun controlSnapshotDuringSilentRestartStopDoesNotStartDuplicatePane() = runTest {
        val h = createVirtualHarness()
        val peer1 = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 911L)
        val peer2 = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 912L)
        val stopGate = CompletableDeferred<Unit>()
        val stopEntered = CompletableDeferred<Unit>()
        var startCount = 0
        h.hostOps.onStopServers = {
            stopEntered.complete(Unit)
            stopGate.await()
        }
        h.hostOps.onStartPanes = { _, _ ->
            startCount++
            MoshBootstrapBatchResult(mapOf("w1:p1" to peer2.toAttachedResult()), null)
        }
        h.attach(listOf(peer1), onePaneSnapshot("w1:p1", "term-1"), onePaneLayout("w1:p1"))

        peer1.dropAll = true
        advanceTimeBy(10.seconds + 3.seconds + 100.milliseconds)
        runCurrent()
        assertTrue(stopEntered.isCompleted, "Silent restart must enter stopServers")
        assertTrue(h.engine.isMoshActive(MACHINE_ID), "Engine must stay active while silent restart stops old server")

        // A control snapshot poll arrives while stopServers is in flight.
        h.engine.onControlSnapshot(MACHINE_ID, onePaneSnapshot("w1:p1", "term-1"), onePaneLayout("w1:p1"), emptyMap(), emptyMap())
        runCurrent()
        assertEquals(0, startCount, "Control snapshot must not start a duplicate pane while restart stops old server")

        stopGate.complete(Unit)
        advanceTimeBy(5.seconds + 100.milliseconds)
        runCurrent()
        assertEquals(1, startCount)
        assertEquals(listOf(912L), h.engine.activeServerProcesses(MACHINE_ID).map { it.pid })
        h.closeAll()
    }

    @Test
    fun checkLivePidsScriptAndParserHandleAliveDeadAndIncompleteOutput() {
        val processes = listOf(
            MoshServerProcess("term-1", 1234L),
            MoshServerProcess("term-2", 5678L),
        )
        val script = MoshBootstrap.buildCheckLivePidsScript(processes)
        assertTrue("ps -ww -p" in script)
        assertTrue("mosh-server" in script)
        assertTrue("terminal attach " in script)
        assertTrue("BISON_CHECK_DONE" in script)

        assertEquals(setOf(1234L), MoshBootstrap.parseLivePidsOutput("BISON_ALIVE\t1234\nBISON_CHECK_DONE\n"))
        assertEquals(emptySet(), MoshBootstrap.parseLivePidsOutput("BISON_CHECK_DONE\n"))
        assertNull(MoshBootstrap.parseLivePidsOutput("BISON_ALIVE\t1234\n"))
    }

    @Test
    fun autoPreferMoshSilenceRestartKeepsLastScreenUntilReplacementOrFallbackArrives() = runTest {
        val h = createVirtualHarness()
        val peer1 = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 921L)
        val peer2 = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 922L)
        peer1.sendText("KEEP-ON-SILENCE")
        peer2.sendText("REPLACEMENT-READY")
        runCurrent()

        h.hostOps.onStartPanes = { _, _ ->
            MoshBootstrapBatchResult(mapOf("w1:p1" to peer2.toAttachedResult()), null)
        }

        val published = mutableListOf<PaneSurfaceFrame>()
        h.engine.onEngineFramePublished = { _, frame -> published += frame }

        h.attach(listOf(peer1), onePaneSnapshot("w1:p1", "term-1"), onePaneLayout("w1:p1"))
        runCurrent()
        assertTrue(frameText(published.last()).contains("KEEP-ON-SILENCE"))

        // Trigger silence restart in AutoPreferMosh.
        val countBeforeRestart = published.size
        peer1.dropAll = true
        advanceTimeBy(10.seconds + 3.seconds + 100.milliseconds)
        runCurrent()
        assertFalse(h.engine.isPaneSessionActive(MACHINE_ID, "w1:p1"))
        assertTrue(h.engine.isMoshActive(MACHINE_ID))

        // Control snapshots with empty fallback ANSI must not publish a black pane.
        h.engine.onControlSnapshot(
            MACHINE_ID,
            onePaneSnapshot("w1:p1", "term-1").copy(revision = 20uL),
            onePaneLayout("w1:p1"),
            emptyMap(),
            emptyMap(),
        )
        advanceTimeBy(20.milliseconds)
        runCurrent()

        val duringRestart = published.drop(countBeforeRestart)
        assertTrue(duringRestart.isNotEmpty(), "Expected a frame update on silence restart")
        for (frame in duringRestart) {
            assertTrue(
                frameText(frame).contains("KEEP-ON-SILENCE"),
                "AutoPreferMosh silence restart must keep previous screen, got:\n${frameText(frame)}",
            )
        }

        // Non-empty fallback ANSI replaces the frozen screen cleanly without a blank frame.
        h.engine.onControlSnapshot(
            MACHINE_ID,
            onePaneSnapshot("w1:p1", "term-1").copy(revision = 21uL),
            onePaneLayout("w1:p1"),
            mapOf("w1:p1" to "LIVE-FALLBACK"),
            emptyMap(),
        )
        advanceTimeBy(20.milliseconds)
        runCurrent()
        assertTrue(frameText(published.last()).contains("LIVE-FALLBACK"))

        // Replacement Mosh session attaches after backoff and displays its live screen.
        advanceTimeBy(5.seconds + 100.milliseconds)
        runCurrent()
        assertTrue(h.engine.isPaneSessionActive(MACHINE_ID, "w1:p1"))
        assertTrue(frameText(published.last()).contains("REPLACEMENT-READY"))
        h.closeAll()
    }

    @Test
    fun autoPreferMoshSessionEndAndLongBackgroundFreshStartKeepLastScreenWithoutBlackFrame() = runTest {
        val fakeRealtimeMs = AtomicLong(1_000L)
        val h = createVirtualHarness(elapsedRealtimeMs = { fakeRealtimeMs.get() })
        val peer1 = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 931L)
        val peer2 = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 932L)
        val peer3 = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 933L)
        peer1.sendText("BEFORE-END")
        peer2.sendText("BEFORE-SLEEP")
        peer3.sendText("AFTER-SLEEP")
        runCurrent()

        val published = mutableListOf<PaneSurfaceFrame>()
        h.engine.onEngineFramePublished = { _, frame -> published += frame }

        h.hostOps.onStartPanes = { _, _ ->
            MoshBootstrapBatchResult(mapOf("w1:p1" to peer2.toAttachedResult()), null)
        }
        h.attach(listOf(peer1), onePaneSnapshot("w1:p1", "term-1"), onePaneLayout("w1:p1"))
        runCurrent()
        assertTrue(frameText(published.last()).contains("BEFORE-END"))

        // Part A: Session end in AutoPreferMosh keeps last screen until peer2 attaches.
        val countBeforeEnd = published.size
        peer1.sendEndState()
        runCurrent()
        h.engine.onControlSnapshot(
            MACHINE_ID,
            onePaneSnapshot("w1:p1", "term-1").copy(revision = 30uL),
            onePaneLayout("w1:p1"),
            mapOf("w1:p1" to ""),
            emptyMap(),
        )
        advanceTimeBy(20.milliseconds)
        runCurrent()

        val duringEndRestart = published.drop(countBeforeEnd)
        assertTrue(duringEndRestart.isNotEmpty())
        for (frame in duringEndRestart) {
            assertTrue(
                frameText(frame).contains("BEFORE-END"),
                "AutoPreferMosh session end must keep previous screen, got:\n${frameText(frame)}",
            )
        }
        assertFalse(h.stateManager.moshMachineStates.value[MACHINE_ID]?.hasActiveSession == true)

        advanceTimeBy(5.seconds + 100.milliseconds)
        runCurrent()
        assertTrue(h.engine.isPaneSessionActive(MACHINE_ID, "w1:p1"))
        assertTrue(frameText(published.last()).contains("BEFORE-SLEEP"))

        // Part B: Long background fresh start in AutoPreferMosh keeps last screen until peer3 attaches.
        val freshStartGate = CompletableDeferred<Unit>()
        val freshStartEntered = CompletableDeferred<Unit>()
        h.hostOps.onStartPanesSuspend = { _, _ ->
            freshStartEntered.complete(Unit)
            freshStartGate.await()
            MoshBootstrapBatchResult(mapOf("w1:p1" to peer3.toAttachedResult()), null)
        }

        fakeRealtimeMs.set(5_000L)
        h.engine.setSuspended(MACHINE_ID, suspended = true)
        runCurrent()
        fakeRealtimeMs.set(5_000L + 4.minutes.inWholeMilliseconds)

        val countBeforeResume = published.size
        h.engine.setSuspended(MACHINE_ID, suspended = false)
        runCurrent()
        assertFalse(h.stateManager.moshMachineStates.value[MACHINE_ID]?.hasActiveSession == true)

        // Control snapshot before onControlLaneLive must not render a blank pane.
        h.engine.onControlSnapshot(
            MACHINE_ID,
            onePaneSnapshot("w1:p1", "term-1").copy(revision = 31uL),
            onePaneLayout("w1:p1"),
            emptyMap(),
            emptyMap(),
        )
        advanceTimeBy(20.milliseconds)
        runCurrent()
        assertFalse(h.stateManager.moshMachineStates.value[MACHINE_ID]?.hasActiveSession == true)

        h.engine.onControlLaneLive(MACHINE_ID, verifiedAfterChange = true)
        runCurrent()
        assertTrue(freshStartEntered.isCompleted)

        // Control snapshot while fresh start runs must still keep BEFORE-SLEEP.
        h.engine.onControlSnapshot(
            MACHINE_ID,
            onePaneSnapshot("w1:p1", "term-1").copy(revision = 32uL),
            onePaneLayout("w1:p1"),
            emptyMap(),
            emptyMap(),
        )
        advanceTimeBy(20.milliseconds)
        runCurrent()

        for (frame in published.drop(countBeforeResume)) {
            assertTrue(
                frameText(frame).contains("BEFORE-SLEEP"),
                "Long-background fresh start must keep previous screen, got:\n${frameText(frame)}",
            )
        }

        freshStartGate.complete(Unit)
        advanceTimeBy(20.milliseconds)
        runCurrent()
        assertTrue(h.engine.isPaneSessionActive(MACHINE_ID, "w1:p1"))
        assertTrue(h.stateManager.moshMachineStates.value[MACHINE_ID]?.hasActiveSession == true)
        assertTrue(frameText(published.last()).contains("AFTER-SLEEP"))
        h.closeAll()
    }

    @Test
    fun idleControlSnapshotsEmitZeroExtraFramesWhileRealChangesPublishImmediately() = runTest {
        val h = createVirtualHarness()
        val peer1 = h.openPeer(paneId = "w1:p1", terminalId = "term-1", pid = 941L)
        peer1.sendText("IDLE-START")
        runCurrent()

        val published = mutableListOf<PaneSurfaceFrame>()
        h.engine.onEngineFramePublished = { _, frame -> published += frame }

        // Attach w1:p1 on Mosh and leave w1:p2 as a non-Mosh fallback pane with no terminalId.
        val baseSnapshot = twoPaneSnapshot().copy(
            panes = twoPaneSnapshot().panes.map { pane ->
                if (pane.paneId == "w1:p2") pane.copy(terminalId = null) else pane
            },
        )
        val baseLayout = twoPaneLayout()
        h.attach(listOf(peer1), baseSnapshot, baseLayout)
        runCurrent()
        val baselineCount = published.size
        assertTrue(baselineCount >= 1)

        // 8 identical 1 Hz control snapshots (with bumped snapshot.revision) must emit ZERO extra frames.
        for (tick in 1..8) {
            advanceTimeBy(1.seconds)
            h.engine.onControlSnapshot(
                MACHINE_ID,
                baseSnapshot.copy(revision = tick.toULong()),
                baseLayout,
                emptyMap(),
                emptyMap(),
            )
            runCurrent()
        }
        assertEquals(baselineCount, published.size, "Idle control snapshots must emit zero extra frames")

        // 1. Mosh screen change publishes immediately.
        peer1.sendText("UPDATED")
        advanceTimeBy(20.milliseconds)
        runCurrent()
        assertEquals(baselineCount + 1, published.size)
        assertTrue(frameText(published.last()).contains("UPDATED"))

        // 2. Pane focus change publishes immediately.
        h.engine.onPaneFocused(MACHINE_ID, "w1:p2")
        advanceTimeBy(20.milliseconds)
        runCurrent()
        assertEquals(baselineCount + 2, published.size)
        assertTrue(published.last().panes.first { it.paneId == "w1:p2" }.focused)

        // 3. Layout change publishes immediately.
        val zoomedLayout = baseLayout.copy(
            zoomed = true,
            panes = listOf(PaneLayoutPane("w1:p1", SurfaceRect(0u, 0u, 80u, 24u), focused = true)),
        )
        h.engine.onControlSnapshot(MACHINE_ID, baseSnapshot.copy(revision = 11uL), zoomedLayout, emptyMap(), emptyMap())
        advanceTimeBy(20.milliseconds)
        runCurrent()
        assertEquals(baselineCount + 3, published.size)

        // Restore two-pane layout.
        h.engine.onControlSnapshot(MACHINE_ID, baseSnapshot.copy(revision = 12uL), baseLayout, emptyMap(), emptyMap())
        advanceTimeBy(20.milliseconds)
        runCurrent()
        assertEquals(baselineCount + 4, published.size)

        // 4. Pane label (title) change publishes immediately.
        val renamedSnapshot = baseSnapshot.copy(
            revision = 13uL,
            panes = baseSnapshot.panes.map { pane ->
                if (pane.paneId == "w1:p1") pane.copy(label = "renamed-shell") else pane
            },
        )
        h.engine.onControlSnapshot(MACHINE_ID, renamedSnapshot, baseLayout, emptyMap(), emptyMap())
        advanceTimeBy(20.milliseconds)
        runCurrent()
        assertEquals(baselineCount + 5, published.size)
        assertEquals("renamed-shell", published.last().panes.first { it.paneId == "w1:p1" }.title)

        // 5. Agent status change publishes immediately.
        val agentSnapshot = renamedSnapshot.copy(
            revision = 14uL,
            agents = listOf(
                ClientShellAgent(
                    paneId = "w1:p1",
                    displayAgent = "codex",
                    agentStatus = AgentStatus.Working,
                ),
            ),
        )
        h.engine.onControlSnapshot(MACHINE_ID, agentSnapshot, baseLayout, emptyMap(), emptyMap())
        advanceTimeBy(20.milliseconds)
        runCurrent()
        assertEquals(baselineCount + 6, published.size)
        assertEquals(AgentStatus.Working, published.last().panes.first { it.paneId == "w1:p1" }.agentStatus)

        // 6. Scroll offset change publishes immediately.
        val scrolled = mapOf("w1:p1" to PaneSurfaceScroll(offsetFromBottom = 6u, maxScrollback = 100u))
        h.engine.onControlSnapshot(MACHINE_ID, agentSnapshot.copy(revision = 15uL), baseLayout, emptyMap(), scrolled)
        advanceTimeBy(20.milliseconds)
        runCurrent()
        assertEquals(baselineCount + 7, published.size)
        assertEquals(6u, published.last().panes.first { it.paneId == "w1:p1" }.scroll.offsetFromBottom)

        // 7. Fallback ANSI change on non-Mosh pane publishes immediately.
        h.engine.onFallbackPaneAnsi(MACHINE_ID, "w1:p2", "FALLBACK-P2")
        advanceTimeBy(20.milliseconds)
        runCurrent()
        assertEquals(baselineCount + 8, published.size)
        assertTrue(frameText(published.last()).contains("FALLBACK-P2"))

        // 8. Viewport resize publishes immediately.
        h.engine.onViewportResized(MACHINE_ID, 100, 30)
        advanceTimeBy(20.milliseconds)
        runCurrent()
        assertEquals(baselineCount + 9, published.size)
        assertEquals(100u, published.last().cols)

        // More identical snapshots emit zero extra frames.
        val countAfterChanges = published.size
        for (tick in 20..24) {
            advanceTimeBy(1.seconds)
            h.engine.onControlSnapshot(
                MACHINE_ID,
                agentSnapshot.copy(revision = tick.toULong()),
                baseLayout,
                mapOf("w1:p2" to "FALLBACK-P2"),
                scrolled,
            )
            runCurrent()
        }
        assertEquals(countAfterChanges, published.size, "Idle snapshots after changes must emit zero extra frames")
        h.closeAll()
    }

    @Test
    fun setShownMachineNullClearsStaleMoshBackboneAndReturnReattachesWhenEligible() = runTest {
        val debugLog = SshDebugLog()
        val stateManager = SshStateManager()
        val surfaceBus = PaneSurfaceBus()
        val engine = MoshUdpEngine(
            sshDebugLog = debugLog,
            paneSurfaceBus = surfaceBus,
            sshStateManager = stateManager,
            timeSource = testScheduler.timeSource,
            scope = backgroundScope,
        )
        val hostOps = FakeHostOps()
        engine.setHostOperations(hostOps)

        var attachCalls = 0
        val delegate = RecordingSshBackend()
        val backend = object : SshBackend by delegate {
            override suspend fun attachMoshForShownMachine(
                machine: HostMachine,
                route: ResolvedSshRoute,
                isSurfaceActive: () -> Boolean,
            ): ActiveBackbone {
                attachCalls++
                val peer = FakeUdpPeer(
                    paneId = "w1:p1",
                    terminalId = "term-1",
                    pid = 950L + attachCalls,
                    scope = backgroundScope,
                    timeSource = testScheduler.timeSource,
                )
                engine.attachMachine(
                    machineId = machine.id,
                    snapshot = onePaneSnapshot("w1:p1", "term-1"),
                    layout = onePaneLayout("w1:p1"),
                    paneScrolls = emptyMap(),
                    viewportSize = 80 to 24,
                    attachedSessions = listOf(peer.toAttachedResult()),
                    paneMarks = mapOf("w1:p1" to MoshPaneMarkInfo(MoshPaneMark.Mosh)),
                    transportMode = machine.transportMode,
                )
                return ActiveBackbone.MoshUdp(udpPort = 60001, rttMs = 12, sessionCount = 1)
            }
        }
        val manager = SshTransportManager(
            backend = backend,
            moshUdpEngine = engine,
            sshStateManager = stateManager,
            sshDebugLog = debugLog,
            paneSurfaceBus = surfaceBus,
            foregroundState = ForegroundState.ALWAYS,
            timeSource = testScheduler.timeSource,
            promptScope = backgroundScope,
        )

        val autoMachine = HostMachine(
            id = MACHINE_ID,
            name = "Auto",
            hostname = "10.0.0.2",
            username = "dev",
            authMethod = SshAuthMethod.Password(),
            transportMode = TransportMode.AutoPreferMosh,
        )
        val sshOnlyMachine = HostMachine(
            id = "ssh-only-1",
            name = "SshOnly",
            hostname = "10.0.0.3",
            username = "dev",
            authMethod = SshAuthMethod.Password(),
            transportMode = TransportMode.SshEndpointOnly,
        )
        assertTrue(manager.connect(autoMachine))
        assertTrue(manager.connect(sshOnlyMachine))

        // Attach Mosh initially on autoMachine.
        val initialPeer = FakeUdpPeer(
            paneId = "w1:p1",
            terminalId = "term-1",
            pid = 950L,
            scope = backgroundScope,
            timeSource = testScheduler.timeSource,
        )
        engine.attachMachine(
            machineId = MACHINE_ID,
            snapshot = onePaneSnapshot("w1:p1", "term-1"),
            layout = onePaneLayout("w1:p1"),
            paneScrolls = emptyMap(),
            viewportSize = 80 to 24,
            attachedSessions = listOf(initialPeer.toAttachedResult()),
            paneMarks = mapOf("w1:p1" to MoshPaneMarkInfo(MoshPaneMark.Mosh)),
        )
        stateManager.setBackbone(MACHINE_ID, ActiveBackbone.MoshUdp(udpPort = 60001, rttMs = 15, sessionCount = 1))
        stateManager.setShownMachine(MACHINE_ID)

        // Calling setShownMachine(MACHINE_ID) while already active must be a no-op.
        manager.setShownMachine(MACHINE_ID)
        assertEquals(0, attachCalls)

        // Leave WorkspaceTerminalScreen -> setShownMachine(null) must clear stale MoshUdp backbone and reset RTT.
        manager.setShownMachine(null)
        assertFalse(engine.hasMoshMachine(MACHINE_ID))
        assertNull(stateManager.moshMachineStates.value[MACHINE_ID])
        val hiddenBackbone = assertIs<ActiveBackbone.SshEndpoint>(stateManager.activeTransportBackbone.value[MACHINE_ID])
        assertEquals(ActiveBackbone.UNMEASURED_RTT_MS, hiddenBackbone.rttMs)
        assertNull(hiddenBackbone.fallbackReason)
        assertEquals(1, hostOps.roundTripResets)
        assertTrue(hostOps.stoppedProcesses.any { it.pid == 950L })

        // Return to autoMachine -> re-attaches Mosh cleanly and restores ActiveBackbone.MoshUdp.
        manager.setShownMachine(MACHINE_ID)
        assertEquals(1, attachCalls)
        assertTrue(engine.isSessionActive(MACHINE_ID))
        assertIs<ActiveBackbone.MoshUdp>(stateManager.activeTransportBackbone.value[MACHINE_ID])

        // Switch to SshEndpointOnly machine -> stops autoMachine Mosh and does NOT attempt Mosh on sshOnlyMachine.
        manager.setShownMachine(sshOnlyMachine.id)
        assertEquals(1, attachCalls)
        assertIs<ActiveBackbone.SshEndpoint>(stateManager.activeTransportBackbone.value[MACHINE_ID])
        assertIs<ActiveBackbone.SshEndpoint>(stateManager.activeTransportBackbone.value[sshOnlyMachine.id])

        engine.closeLocalSessions(MACHINE_ID)
    }

    private fun frameText(frame: PaneSurfaceFrame): String {
        val cols = frame.frame.width.toInt()
        val rows = frame.frame.height.toInt()
        return buildString {
            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val cell = frame.frame.cellAt(c, r)
                    if (cell != null && !cell.skip) {
                        append(cell.symbol.ifEmpty { " " })
                    }
                }
                append('\n')
            }
        }
    }

    private class FakeHostOps : MoshHostOperations {
        val stoppedProcesses = mutableListOf<MoshServerProcess>()
        val recordedUdpFailures = mutableListOf<String>()
        var stopShouldSucceed: Boolean = true
        var alivePidsResult: Set<Long>? = null
        var fallbackRefreshes: Int = 0
        var roundTripResets: Int = 0
        var controlLaneLive: Boolean = true
        var onStartPanes: (List<MoshPaneTarget>, Boolean) -> MoshBootstrapBatchResult? = { _, _ -> null }
        var onStartPanesSuspend: (suspend (List<MoshPaneTarget>, Boolean) -> MoshBootstrapBatchResult?)? = null
        var onStopServers: (suspend () -> Unit)? = null

        override suspend fun stopServers(machineId: String, processes: List<MoshServerProcess>): Boolean {
            onStopServers?.invoke()
            if (!stopShouldSucceed) return false
            stoppedProcesses += processes
            return true
        }

        override suspend fun checkLiveServerPids(machineId: String, processes: List<MoshServerProcess>): Set<Long>? =
            alivePidsResult

        override suspend fun startPaneSessions(
            machineId: String,
            panes: List<MoshPaneTarget>,
            stopAllExisting: Boolean,
        ): MoshBootstrapBatchResult? = onStartPanesSuspend?.invoke(panes, stopAllExisting)
            ?: onStartPanes(panes, stopAllExisting)

        override fun recordUdpFailure(machineId: String, reason: String) {
            recordedUdpFailures += reason
        }

        override fun resetRoundTrip(machineId: String) {
            roundTripResets++
        }

        override suspend fun refreshFallbackSurface(machineId: String) {
            fallbackRefreshes++
        }

        override fun isControlLaneLive(machineId: String): Boolean = controlLaneLive
    }

    private class FakeDatagramPort(
        override val remoteAddress: String,
        private val onClientPacket: (ByteArray) -> Unit,
    ) : DatagramPort {
        private val channel = Channel<ByteArray>(Channel.UNLIMITED)
        override val incoming: ReceiveChannel<ByteArray> = channel
        var sentCount: Int = 0
            private set
        var reopenCount: Int = 0
            private set

        override suspend fun send(datagram: ByteArray) {
            sentCount++
            onClientPacket(datagram)
        }

        override suspend fun reopen() {
            reopenCount++
        }

        fun deliverFromServer(datagram: ByteArray) {
            channel.trySend(datagram)
        }

        override fun close() {
            channel.close()
        }
    }

    private class FakeUdpPeer(
        val paneId: String,
        val terminalId: String,
        val pid: Long,
        scope: CoroutineScope,
        timeSource: kotlin.time.TimeSource,
        wakeTimeout: Duration = MoshConnection.DEFAULT_WAKE_TIMEOUT,
    ) {
        private val key = MoshKey.parse("AAAAAAAAAAAAAAAAAAAAAA")!!
        private val cipher = MoshCipher(key)
        private val zlib = Zlib()
        private val assembler = FragmentAssembler()
        private var serverSeq = 0L
        private var serverInstructionId = 1uL
        private var serverHostState = 0uL
        private var ackedUserState = 0uL
        private val receivedBytes = StringBuilder()

        var dropAll: Boolean = false
        var sawDetachSequence: Boolean = false
            private set
        val receivedUserText: String get() = receivedBytes.toString()

        val port: FakeDatagramPort = FakeDatagramPort("127.0.0.1:${60000 + (pid % 1000)}") { packet ->
            onClientPacket(packet)
        }

        val connection: MoshConnection<MoshScreen> = MoshConnection.open(
            port = port,
            key = key,
            initialColumns = 40,
            initialRows = 24,
            scope = scope,
            timeSource = timeSource,
            wakeTimeout = wakeTimeout,
        )

        fun toAttachedResult(): MoshPaneAttachResult.Attached = MoshPaneAttachResult.Attached(
            paneId = paneId,
            terminalId = terminalId,
            pid = pid,
            udpPort = (60000 + (pid % 1000)).toInt(),
            firstRttMs = 10L,
            connection = connection,
        )

        private fun onClientPacket(packet: ByteArray) {
            if (dropAll) return
            val datagram = Datagram.open(packet, cipher, Direction.ToServer) ?: return
            val instruction = assembler.add(datagram.fragment)
                ?.let { compressed -> zlib.decompress(compressed, Instruction.MAX_SIZE) }
                ?.let(Instruction::decode)
                ?: return
            if (instruction.toState > ackedUserState) {
                ackedUserState = instruction.toState
                val diff = UserDiff.decode(instruction.diff)
                val keys = diff?.events?.filterIsInstance<UserEvent.Keys>().orEmpty()
                for (k in keys) {
                    if (k.bytes.contentEquals(MoshUdpEngine.DETACH_BYTES)) {
                        sawDetachSequence = true
                        sendEndState(datagram.timestamp)
                        return
                    }
                    receivedBytes.append(k.bytes.decodeToString())
                }
                sendHostInstruction(
                    events = listOf(HostEvent.EchoAck(ackedUserState)),
                    timestampReply = datagram.timestamp,
                )
            } else {
                // Pure ack (fromState == toState) does not trigger another client ack (avoids virtual-time ping-pong).
                sendPureAck(timestampReply = datagram.timestamp)
            }
        }

        private fun sendPureAck(timestampReply: Int) {
            val instruction = Instruction(
                fromState = serverHostState,
                toState = serverHostState,
                ackState = ackedUserState,
                keepState = serverHostState,
                diff = HostDiff(emptyList()).encode(),
                noise = byteArrayOf(0),
            )
            deliverInstruction(instruction, timestampReply)
        }

        fun sendText(text: String) {
            sendHostInstruction(
                events = listOf(HostEvent.HostBytes(text.encodeToByteArray())),
                timestampReply = Datagram.NO_TIMESTAMP,
            )
        }

        fun sendHeartbeat() {
            sendHostInstruction(
                events = emptyList(),
                timestampReply = Datagram.NO_TIMESTAMP,
            )
        }

        fun sendEndState(timestampReply: Int = Datagram.NO_TIMESTAMP) {
            val instruction = Instruction(
                fromState = serverHostState,
                toState = SspTransport.END_STATE,
                ackState = ackedUserState,
                keepState = serverHostState,
                diff = HostDiff(emptyList()).encode(),
                noise = byteArrayOf(0),
            )
            serverHostState = SspTransport.END_STATE
            deliverInstruction(instruction, timestampReply)
        }

        private fun sendHostInstruction(events: List<HostEvent>, timestampReply: Int) {
            val from = serverHostState
            val to = serverHostState + 1uL
            serverHostState = to
            val instruction = Instruction(
                fromState = from,
                toState = to,
                ackState = ackedUserState,
                keepState = from,
                diff = HostDiff(events).encode(),
                noise = byteArrayOf(0),
            )
            deliverInstruction(instruction, timestampReply)
        }

        private fun deliverInstruction(instruction: Instruction, timestampReply: Int) {
            val fragments = Fragment.split(serverInstructionId++, zlib.compress(instruction.encode()))
            for ((index, fragment) in fragments.withIndex()) {
                val datagram = Datagram(
                    direction = Direction.ToClient,
                    sequence = serverSeq++,
                    timestamp = 100,
                    timestampReply = if (index == 0) timestampReply else Datagram.NO_TIMESTAMP,
                    fragment = fragment,
                ).seal(cipher)
                port.deliverFromServer(datagram)
            }
        }
    }

    private class VirtualHarness(
        val scope: TestScope,
        val stateManager: SshStateManager,
        val surfaceBus: PaneSurfaceBus,
        val hostOps: FakeHostOps,
        val engine: MoshUdpEngine,
    ) {
        private val peers = mutableListOf<FakeUdpPeer>()

        fun openPeer(paneId: String, terminalId: String, pid: Long): FakeUdpPeer {
            val peer = FakeUdpPeer(
                paneId = paneId,
                terminalId = terminalId,
                pid = pid,
                scope = scope.backgroundScope,
                timeSource = scope.testScheduler.timeSource,
            )
            peers += peer
            return peer
        }

        fun attach(
            peers: List<FakeUdpPeer>,
            snapshot: ClientShellSnapshot,
            layout: PaneLayoutSnapshot,
            transportMode: TransportMode = TransportMode.AutoPreferMosh,
        ) {
            val attached = peers.map { it.toAttachedResult() }
            stateManager.markMachineConnected(
                MACHINE_ID,
                ActiveBackbone.MoshUdp(
                    udpPort = attached.first().udpPort,
                    rttMs = 10,
                    sessionCount = attached.size,
                ),
            )
            engine.attachMachine(
                machineId = MACHINE_ID,
                snapshot = snapshot,
                layout = layout,
                paneScrolls = emptyMap(),
                viewportSize = 80 to 24,
                attachedSessions = attached,
                paneMarks = attached.associate { it.paneId to MoshPaneMarkInfo(MoshPaneMark.Mosh) },
                transportMode = transportMode,
            )
        }

        fun closeAll() {
            engine.closeLocalSessions(MACHINE_ID)
            for (peer in peers) peer.connection.close()
        }
    }

    private fun TestScope.createVirtualHarness(
        elapsedRealtimeMs: (() -> Long)? = null,
        engineScope: CoroutineScope = backgroundScope,
    ): VirtualHarness {
        val debugLog = SshDebugLog()
        val stateManager = SshStateManager()
        val surfaceBus = PaneSurfaceBus()
        val hostOps = FakeHostOps()
        val engine = MoshUdpEngine(
            sshDebugLog = debugLog,
            paneSurfaceBus = surfaceBus,
            sshStateManager = stateManager,
            timeSource = testScheduler.timeSource,
            scope = engineScope,
            elapsedRealtimeMs = elapsedRealtimeMs,
        )
        engine.setHostOperations(hostOps)
        return VirtualHarness(this, stateManager, surfaceBus, hostOps, engine)
    }

    private fun onePaneSnapshot(paneId: String, terminalId: String): ClientShellSnapshot =
        ClientShellSnapshot(
            focusedWorkspaceId = "w1",
            focusedTabId = "w1:t1",
            focusedPaneId = paneId,
            workspaces = listOf(
                ClientShellWorkspace(workspaceId = "w1", activeTabId = "w1:t1", label = "main", focused = true),
            ),
            tabs = listOf(
                ClientShellTab(tabId = "w1:t1", workspaceId = "w1", number = 1, label = "1", focused = true),
            ),
            panes = listOf(
                ClientShellPane(paneId = paneId, workspaceId = "w1", tabId = "w1:t1", terminalId = terminalId, focused = true),
            ),
        )

    private fun onePaneLayout(paneId: String): PaneLayoutSnapshot =
        PaneLayoutSnapshot(
            workspaceId = "w1",
            tabId = "w1:t1",
            zoomed = false,
            panes = listOf(
                PaneLayoutPane(paneId = paneId, rect = SurfaceRect(0u, 0u, 80u, 24u), focused = true),
            ),
        )

    private fun twoPaneSnapshot(): ClientShellSnapshot =
        ClientShellSnapshot(
            focusedWorkspaceId = "w1",
            focusedTabId = "w1:t1",
            focusedPaneId = "w1:p1",
            workspaces = listOf(
                ClientShellWorkspace(workspaceId = "w1", activeTabId = "w1:t1", label = "main", focused = true),
            ),
            tabs = listOf(
                ClientShellTab(tabId = "w1:t1", workspaceId = "w1", number = 1, label = "1", focused = true),
            ),
            panes = listOf(
                ClientShellPane(paneId = "w1:p1", workspaceId = "w1", tabId = "w1:t1", terminalId = "term-1", focused = true),
                ClientShellPane(paneId = "w1:p2", workspaceId = "w1", tabId = "w1:t1", terminalId = "term-2", focused = false),
            ),
        )

    private fun twoPaneLayout(): PaneLayoutSnapshot =
        PaneLayoutSnapshot(
            workspaceId = "w1",
            tabId = "w1:t1",
            zoomed = false,
            panes = listOf(
                PaneLayoutPane(paneId = "w1:p1", rect = SurfaceRect(0u, 0u, 40u, 24u), focused = true),
                PaneLayoutPane(paneId = "w1:p2", rect = SurfaceRect(40u, 0u, 40u, 24u), focused = false),
            ),
        )

    private companion object {
        const val MACHINE_ID = "mosh-unit-1"
    }
}
