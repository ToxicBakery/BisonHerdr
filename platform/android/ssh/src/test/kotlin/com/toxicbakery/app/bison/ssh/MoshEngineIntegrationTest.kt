package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.ConnectionProgress
import com.toxicbakery.app.bison.model.FeatureFlags
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.ProxyJumpConfig
import com.toxicbakery.app.bison.model.TransportMode
import com.toxicbakery.app.bison.mosh.ssp.DatagramPort
import com.toxicbakery.app.bison.mosh.ssp.JvmDatagramPort
import com.toxicbakery.app.bison.protocol.ClientKeyCode
import com.toxicbakery.app.bison.protocol.ClientKeyEvent
import com.toxicbakery.app.bison.protocol.ClientPaneInputEvent
import com.toxicbakery.app.bison.protocol.HerdrRpcBuilder
import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame
import com.toxicbakery.app.bison.store.InMemoryStoreIOProvider
import com.toxicbakery.app.bison.store.KnownHostsStore
import java.io.File
import java.net.DatagramSocket
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.AssumptionViolatedException

/**
 * Integration tests 1 to 7 of decision 7 for [MoshUdpEngine], [RealSshBackend], [RealHerdrSshClient], and
 * [SshTransportManager] against [TestSshServer], a fake `herdr`, and a real local `mosh-server`.
 *
 * When `mosh-server` is absent on `PATH`, each test skips. When `BISON_REQUIRE_MOSH=1`, each test fails instead.
 * Every test disconnects cleanly and stops any `mosh-server` process from its PID file in a `finally` block.
 */
class MoshEngineIntegrationTest {

    /** Test 1: Flag on -> MoshUdp only after a decrypted reply and attach, and typed Mosh keys appear on the frame. */
    @Test
    fun test1_flagOnNegotiatesMoshUdpAfterReplyAndAttachAndShowsMoshKeysOnFrame(): Unit = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            server.installHerdr(fakeHerdrScript())
            val installId = "install-test1"
            val h = createHarness(
                server = server,
                featureFlags = FeatureFlags(moshTransport = true),
                installId = installId,
            )
            val machine = server.machine(
                id = "mosh-test-1",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod,
                transportMode = TransportMode.AutoPreferMosh,
            )
            try {
                h.transport.setShownMachine(machine.id)
                assertTrue(h.transport.connect(machine), h.debugDump())

                val backbone = assertIs<ActiveBackbone.MoshUdp>(
                    h.stateManager.activeTransportBackbone.value[machine.id],
                )
                assertEquals(2, backbone.sessionCount)
                assertTrue(backbone.udpPort in 1..65535)
                assertTrue(h.moshEngine.isSessionActive(machine.id))
                assertTrue(h.moshEngine.isPaneSessionActive(machine.id, "w1:p1"))
                assertTrue(h.moshEngine.isPaneSessionActive(machine.id, "w1:p2"))

                val moshState = assertNotNull(h.stateManager.moshMachineStates.value[machine.id])
                assertEquals(MoshControlLaneState.Open, moshState.controlLane)
                assertEquals(MoshPaneStatusMark.Mosh, moshState.paneStates["w1:p1"]?.mark)
                assertEquals(MoshPaneStatusMark.Mosh, moshState.paneStates["w1:p2"]?.mark)
                assertNotNull(moshState.lastReplyByPane["w1:p1"])
                assertNotNull(moshState.lastReplyByPane["w1:p2"])

                awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")

                assertTrue(
                    h.transport.sendPaneInput(
                        machineId = machine.id,
                        paneId = "w1:p1",
                        event = ClientPaneInputEvent.TextCommit("hello-mosh"),
                    ),
                )
                assertTrue(
                    h.transport.sendPaneInput(
                        machineId = machine.id,
                        paneId = "w1:p1",
                        event = ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Enter)),
                    ),
                )
                awaitFrameContains(h.surfaceBus, machine.id, "ECHO:term-1:hello-mosh")

                // Control-mode poll does not record SSH poll times or overwrite Mosh RTT, and SSH reconnect does
                // not reset the RTT meter of a Mosh machine (decision 6).
                h.backend.client.recordMoshRoundTrip(machine.id, 37.milliseconds)
                val rttBeforeReconnect = assertIs<ActiveBackbone.MoshUdp>(
                    h.stateManager.activeTransportBackbone.value[machine.id],
                ).rttMs
                assertTrue(rttBeforeReconnect > 0, "Expected measured Mosh RTT, got $rttBeforeReconnect")

                server.closeSessions()
                withTimeout(5.seconds) {
                    while (h.backend.client.hasLiveSession(machine.id)) delay(20.milliseconds)
                }
                h.backend.client.refreshSnapshotAndSurface(machine, ProxyJumpTunnel().resolveRoute(machine))
                withTimeout(5.seconds) {
                    while (h.backend.client.reconnectState(machine.id) != SessionSupervisor.State.Live) {
                        delay(20.milliseconds)
                    }
                }
                val rttAfterReconnect = assertIs<ActiveBackbone.MoshUdp>(
                    h.stateManager.activeTransportBackbone.value[machine.id],
                ).rttMs
                assertTrue(
                    rttAfterReconnect > ActiveBackbone.UNMEASURED_RTT_MS,
                    "SSH reconnect must not reset Mosh RTT to UNMEASURED_RTT_MS",
                )
            } finally {
                h.transport.disconnect(machine.id)
                stopAllFromPidFile(server.commandHome, installId, machine.id)
            }
        }
    }

    /** Test 2: Flag off -> result is the same as today (SshEndpoint with MOSH_SERVER_FOUND and no Mosh session). */
    @Test
    fun test2_flagOffReturnsSameSshEndpointResultAsToday(): Unit = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            server.installHerdr(fakeHerdrScript())
            val installId = "install-test2"
            val h = createHarness(
                server = server,
                featureFlags = FeatureFlags(moshTransport = false),
                installId = installId,
            )
            val machine = server.machine(
                id = "mosh-test-2",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod,
                transportMode = TransportMode.AutoPreferMosh,
            )
            try {
                h.transport.setShownMachine(machine.id)
                assertTrue(h.transport.connect(machine), h.debugDump())

                val backbone = assertIs<ActiveBackbone.SshEndpoint>(
                    h.stateManager.activeTransportBackbone.value[machine.id],
                )
                assertEquals(MoshSessionEngine.MOSH_SERVER_FOUND, backbone.fallbackReason)
                assertFalse(h.moshEngine.isSessionActive(machine.id))
                assertFalse(
                    File(server.commandHome, "attached.log").exists(),
                    "Flag off must never start mosh-server or terminal attach",
                )
            } finally {
                h.transport.disconnect(machine.id)
                stopAllFromPidFile(server.commandHome, installId, machine.id)
            }
        }
    }

    /**
     * Test 3: Blocked UDP at connect gives SshEndpoint with the reason and sends no gate key; MoshOnly gives
     * NeedsUserCause.Other with the same reason; a second connect on the same network uses the stored failure.
     */
    @Test
    fun test3_blockedUdpFallsBackStoresFailureAndFailsMoshOnlyWithNeedsUser(): Unit = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            server.installHerdr(fakeHerdrScript())
            val installId = "install-test3"
            val portOpens = AtomicInteger(0)
            val blockUdp = AtomicBoolean(true)
            val networkKey = arrayOf("wifi-corp")
            val h = createHarness(
                server = server,
                featureFlags = FeatureFlags(moshTransport = true),
                installId = installId,
                connectTimeout = 900.milliseconds,
                networkKeyProvider = { networkKey[0] },
                portFactory = { host, port, binder ->
                    portOpens.incrementAndGet()
                    if (blockUdp.get()) {
                        DroppingDatagramPort("$host:$port")
                    } else {
                        JvmDatagramPort(host = host, port = port, socketBinder = binder)
                    }
                },
            )
            val autoMachine = server.machine(
                id = "mosh-test-3-auto",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod,
                transportMode = TransportMode.AutoPreferMosh,
            )
            val moshOnlyMachine = server.machine(
                id = "mosh-test-3-only",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod,
                transportMode = TransportMode.MoshOnly,
            )
            try {
                // 1. First connect with blocked UDP falls back to SshEndpoint and sends no gate key.
                h.transport.setShownMachine(autoMachine.id)
                assertTrue(h.transport.connect(autoMachine), h.debugDump())

                val firstBackbone = assertIs<ActiveBackbone.SshEndpoint>(
                    h.stateManager.activeTransportBackbone.value[autoMachine.id],
                )
                val reason = assertNotNull(firstBackbone.fallbackReason)
                assertTrue("No UDP reply from 127.0.0.1:" in reason, reason)
                assertTrue("The network can block UDP." in reason, reason)
                assertFalse(h.moshEngine.isSessionActive(autoMachine.id))
                assertFalse(
                    File(server.commandHome, "attached.log").exists(),
                    "No gate key may go out when UDP is blocked",
                )
                val opensAfterFirst = portOpens.get()
                assertTrue(opensAfterFirst >= 1)

                // 2. Second connect on the SAME network uses stored failure memory without opening any UDP port.
                h.transport.disconnect(autoMachine.id)
                blockUdp.set(false)
                assertTrue(h.transport.connect(autoMachine), h.debugDump())
                val secondBackbone = assertIs<ActiveBackbone.SshEndpoint>(
                    h.stateManager.activeTransportBackbone.value[autoMachine.id],
                )
                assertEquals(reason, secondBackbone.fallbackReason)
                assertEquals(opensAfterFirst, portOpens.get(), "Second connect on same network must use stored failure")

                // 3. MoshOnly on the same blocked network fails with NeedsUserCause.Other containing the reason.
                h.transport.disconnect(autoMachine.id)
                h.transport.setShownMachine(moshOnlyMachine.id)
                assertFalse(h.transport.connect(moshOnlyMachine))
                val cause = assertIs<NeedsUserCause.Other>(h.stateManager.needsUser.value[moshOnlyMachine.id])
                assertEquals(reason, cause.detail)
                assertFalse(h.stateManager.isMachineConnected(moshOnlyMachine.id))
            } finally {
                h.transport.disconnect(autoMachine.id)
                h.transport.disconnect(moshOnlyMachine.id)
                stopAllFromPidFile(server.commandHome, installId, autoMachine.id)
                stopAllFromPidFile(server.commandHome, installId, moshOnlyMachine.id)
            }
        }
    }

    /**
     * Test 4: Attach errors at 40 columns (with soft wrap):
     * - "already has an attached client" -> InUseElsewhere mark, no second attempt;
     * - "has a read in progress" -> retries and attaches;
     * - "failed to connect to server" -> Failed mark;
     * - no command ever passes `--takeover`.
     */
    @Test
    fun test4_attachErrorsAt40ColumnsClassifyWrappedTextAndNeverPassTakeover(): Unit = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            val threePaneSnapshot =
                """{"id":"snap","result":{"type":"session_snapshot","snapshot":{"focused_workspace_id":"w1","focused_tab_id":"w1:t1","focused_pane_id":"w1:p2","workspaces":[{"workspace_id":"w1","active_tab_id":"w1:t1","label":"main","focused":true}],"tabs":[{"tab_id":"w1:t1","workspace_id":"w1","number":1,"label":"1","focused":true}],"panes":[{"pane_id":"w1:p1","workspace_id":"w1","tab_id":"w1:t1","terminal_id":"term-inuse","focused":false},{"pane_id":"w1:p2","workspace_id":"w1","tab_id":"w1:t1","terminal_id":"term-read","focused":true},{"pane_id":"w1:p3","workspace_id":"w1","tab_id":"w1:t1","terminal_id":"term-connfail","focused":false}],"agents":[],"layouts":[{"workspace_id":"w1","tab_id":"w1:t1","zoomed":false,"panes":[{"pane_id":"w1:p1","rect":{"x":0,"y":0,"width":40,"height":12},"focused":false},{"pane_id":"w1:p2","rect":{"x":40,"y":0,"width":40,"height":12},"focused":true},{"pane_id":"w1:p3","rect":{"x":0,"y":12,"width":40,"height":12},"focused":false}],"splits":[]}]}}}"""
            server.installHerdr(fakeHerdrScript(snapshotJson = threePaneSnapshot))
            File(server.commandHome, "attach-behavior-term-inuse").writeText("in_use\n")
            File(server.commandHome, "attach-behavior-term-read").writeText("read_in_progress_once\n")
            File(server.commandHome, "attach-behavior-term-connfail").writeText("connect_failed\n")

            val installId = "install-test4"
            val h = createHarness(
                server = server,
                featureFlags = FeatureFlags(moshTransport = true),
                installId = installId,
                attachCheckWindow = 400.milliseconds,
            )
            val machine = server.machine(
                id = "mosh-test-4",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod,
                transportMode = TransportMode.AutoPreferMosh,
            )
            try {
                h.transport.setShownMachine(machine.id)
                assertTrue(h.transport.connect(machine), h.debugDump())

                val backbone = assertIs<ActiveBackbone.MoshUdp>(
                    h.stateManager.activeTransportBackbone.value[machine.id],
                )
                assertEquals(1, backbone.sessionCount)
                assertFalse(h.moshEngine.isPaneSessionActive(machine.id, "w1:p1"))
                assertTrue(h.moshEngine.isPaneSessionActive(machine.id, "w1:p2"))
                assertFalse(h.moshEngine.isPaneSessionActive(machine.id, "w1:p3"))

                val moshState = assertNotNull(h.stateManager.moshMachineStates.value[machine.id])
                assertEquals(MoshPaneStatusMark.InUseElsewhere, moshState.paneStates["w1:p1"]?.mark)
                assertEquals(MoshBootstrap.PANE_IN_USE_REASON, moshState.paneStates["w1:p1"]?.reason)
                assertEquals(MoshPaneStatusMark.Mosh, moshState.paneStates["w1:p2"]?.mark)
                assertEquals(MoshPaneStatusMark.Failed, moshState.paneStates["w1:p3"]?.mark)

                val attachLines = File(server.commandHome, "attached.log").readLines()
                assertEquals(1, attachLines.count { it == "term-inuse" }, "In-use pane must not retry")
                assertEquals(2, attachLines.count { it == "term-read" }, "Read-in-progress pane must retry")

                val herdrArgs = File(server.commandHome, "herdr-args.log").readText()
                assertFalse("--takeover" in herdrArgs, "No command may pass --takeover:\n$herdrArgs")

                // Fallback panes render their pane.read text into the composed surface frame.
                assertNotNull(awaitFrameContains(h.surfaceBus, machine.id, "FALLBACK:w1:p1"))
            } finally {
                h.transport.disconnect(machine.id)
                stopAllFromPidFile(server.commandHome, installId, machine.id)
            }
        }
    }

    /**
     * Test 5: Every frame published on PaneSurfaceBus for a Mosh machine across poll, resize, Mosh keys, SSH keys,
     * scroll, focus change, and surface lease toggle must be an engine frame or its lease copy.
     */
    @Test
    fun test5_allPublishedFramesForMoshMachineAreEngineFramesOrLeaseCopies(): Unit = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            server.installHerdr(fakeHerdrScript())
            val installId = "install-test5"
            val recordingBus = RecordingPaneSurfaceBus()
            val engineFrames = Collections.synchronizedList(mutableListOf<PaneSurfaceFrame>())
            val h = createHarness(
                server = server,
                featureFlags = FeatureFlags(moshTransport = true),
                installId = installId,
                surfaceBus = recordingBus,
            )
            h.moshEngine.onEngineFramePublished = { _, frame -> engineFrames.add(frame) }
            val machine = server.machine(
                id = "mosh-test-5",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod,
                transportMode = TransportMode.AutoPreferMosh,
            )
            val route = ProxyJumpTunnel().resolveRoute(machine)
            try {
                h.transport.setShownMachine(machine.id)
                assertTrue(h.transport.connect(machine), h.debugDump())
                assertIs<ActiveBackbone.MoshUdp>(h.stateManager.activeTransportBackbone.value[machine.id])
                awaitFrameContains(recordingBus, machine.id, "READY:term-1")

                // 1. Control-mode poll.
                assertTrue(h.backend.client.refreshSnapshotAndSurface(machine, route))

                // 2. Viewport resize.
                h.transport.resizeShell(machine.id, cols = 100u, rows = 30u)

                // 3. Mosh keys.
                assertTrue(
                    h.transport.sendPaneInput(
                        machineId = machine.id,
                        paneId = "w1:p1",
                        event = ClientPaneInputEvent.TextCommit("frame-check"),
                    ),
                )
                assertTrue(
                    h.transport.sendPaneInput(
                        machineId = machine.id,
                        paneId = "w1:p1",
                        event = ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Enter)),
                    ),
                )
                awaitFrameContains(recordingBus, machine.id, "ECHO:term-1:frame-check")

                // 4. SSH key (Up arrow goes over SSH with no optimistic edit and no pane.read).
                assertTrue(
                    h.transport.sendPaneInput(
                        machineId = machine.id,
                        paneId = "w1:p1",
                        event = ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Up)),
                    ),
                )
                h.backend.client.awaitInputFlush(machine.id)

                // 5. Scroll RPC.
                h.transport.sendEndpointCommand(machine.id, HerdrRpcBuilder.paneScroll("w1:p1", 4))

                // 6. Focus change RPC.
                h.transport.sendEndpointCommand(machine.id, HerdrRpcBuilder.paneFocus("w1:p2"))
                withTimeout(5.seconds) {
                    recordingBus.surfaces
                        .mapNotNull { it[machine.id] }
                        .first { frame -> frame.panes.firstOrNull { it.paneId == "w1:p2" }?.focused == true }
                }

                // 7. Surface lease off then on (produces a lease copy with presentationEpoch != null).
                h.transport.setSurfaceLease(machine.id, active = false)
                h.transport.setSurfaceLease(machine.id, active = true)

                val allPublished = recordingBus.framesFor(machine.id)
                val engineSnapshot = synchronized(engineFrames) { engineFrames.toList() }
                assertTrue(allPublished.isNotEmpty(), "Expected published frames for ${machine.id}")
                assertTrue(engineSnapshot.isNotEmpty(), "Expected MoshUdpEngine frames for ${machine.id}")
                assertTrue(
                    allPublished.any { frame -> frame.presentationEpoch != null },
                    "Expected a lease copy frame after setSurfaceLease(active = true)",
                )

                for (frame in allPublished) {
                    val isEngineFrame = engineSnapshot.any { candidate -> candidate === frame }
                    val isLeaseCopy = frame.presentationEpoch != null &&
                        engineSnapshot.any { candidate ->
                            candidate.bootId == frame.bootId &&
                                candidate.revision == frame.revision &&
                                candidate.frame == frame.frame
                        }
                    assertTrue(
                        isEngineFrame || isLeaseCopy,
                        "Non-engine frame published on PaneSurfaceBus: revision=${frame.revision} epoch=${frame.presentationEpoch}",
                    )
                }
            } finally {
                h.transport.disconnect(machine.id)
                stopAllFromPidFile(server.commandHome, installId, machine.id)
            }
        }
    }

    /** Test 6: A connected machine that the screen does not show gets no Mosh session, also with the lease on. */
    @Test
    fun test6_hiddenConnectedMachineGetsNoMoshSessionEvenWithLeaseOn(): Unit = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            server.installHerdr(fakeHerdrScript())
            val installId = "install-test6"
            val h = createHarness(
                server = server,
                featureFlags = FeatureFlags(moshTransport = true),
                installId = installId,
            )
            val machineA = server.machine(
                id = "mosh-test-6-a",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod,
                transportMode = TransportMode.AutoPreferMosh,
            )
            try {
                // Case A: Connect while another machine is shown and surface lease is active.
                h.transport.setShownMachine("some-other-machine")
                assertTrue(h.transport.connect(machineA), h.debugDump())
                h.transport.setSurfaceLease(machineA.id, active = true)

                assertIs<ActiveBackbone.SshEndpoint>(h.stateManager.activeTransportBackbone.value[machineA.id])
                assertFalse(h.moshEngine.isSessionActive(machineA.id))
                assertFalse(
                    File(server.commandHome, "attached.log").exists(),
                    "A hidden machine must not start mosh-server or attach panes",
                )

                // Case B: Show machineA, connect -> gets Mosh sessions; then switch shown machine -> stops sessions.
                h.transport.disconnect(machineA.id)
                h.transport.setShownMachine(machineA.id)
                assertTrue(h.transport.connect(machineA), h.debugDump())
                assertIs<ActiveBackbone.MoshUdp>(h.stateManager.activeTransportBackbone.value[machineA.id])
                val startedPids = h.moshEngine.activeServerProcesses(machineA.id).map { it.pid }
                assertTrue(startedPids.isNotEmpty())

                h.transport.setShownMachine("some-other-machine")
                h.transport.setSurfaceLease(machineA.id, active = true)
                assertFalse(h.moshEngine.isSessionActive(machineA.id))
                assertIs<ActiveBackbone.SshEndpoint>(h.stateManager.activeTransportBackbone.value[machineA.id])
                for (pid in startedPids) {
                    assertFalse(isProcessAlive(pid), "Hidden machine Mosh server PID $pid must exit")
                }
            } finally {
                h.transport.disconnect(machineA.id)
                stopAllFromPidFile(server.commandHome, installId, machineA.id)
            }
        }
    }

    /**
     * A null shown machine resets a stale MoshUdp backbone to SshEndpoint. A later shown machine call attaches Mosh
     * again, or reports SshEndpoint with the failure reason when UDP fails.
     */
    @Test
    fun test6b_leavingTerminalResetsMoshBackboneAndReturningRestoresMoshOrReportsSsh(): Unit = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            server.installHerdr(fakeHerdrScript())
            val installId = "install-test6b"
            val blockUdp = AtomicBoolean(false)
            val portOpens = AtomicInteger(0)
            val h = createHarness(
                server = server,
                featureFlags = FeatureFlags(moshTransport = true),
                installId = installId,
                connectTimeout = 900.milliseconds,
                portFactory = { host, port, binder ->
                    portOpens.incrementAndGet()
                    if (blockUdp.get()) {
                        DroppingDatagramPort("$host:$port")
                    } else {
                        JvmDatagramPort(host = host, port = port, socketBinder = binder)
                    }
                },
            )
            val machine = server.machine(
                id = "mosh-test-6b",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod,
                transportMode = TransportMode.AutoPreferMosh,
            )
            try {
                h.transport.setShownMachine(machine.id)
                assertTrue(h.transport.connect(machine), h.debugDump())
                assertIs<ActiveBackbone.MoshUdp>(h.stateManager.activeTransportBackbone.value[machine.id])
                awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")
                val initialPids = h.moshEngine.activeServerProcesses(machine.id).map { it.pid }
                assertTrue(initialPids.isNotEmpty())

                // 1. Navigate back to host list -> setShownMachine(null) stops Mosh and clears stale MoshUdp.
                h.transport.setShownMachine(null)
                assertFalse(h.moshEngine.isSessionActive(machine.id))
                assertNull(h.stateManager.moshMachineStates.value[machine.id])
                val hiddenBackbone = assertIs<ActiveBackbone.SshEndpoint>(
                    h.stateManager.activeTransportBackbone.value[machine.id],
                )
                assertNull(hiddenBackbone.fallbackReason)
                for (pid in initialPids) {
                    assertFalse(isProcessAlive(pid), "Stopped Mosh server PID $pid must exit")
                }

                // 2. Return to terminal -> setShownMachine(machine.id) re-attaches Mosh cleanly without reconnect.
                h.transport.setShownMachine(machine.id)
                val restoredBackbone = assertIs<ActiveBackbone.MoshUdp>(
                    h.stateManager.activeTransportBackbone.value[machine.id],
                )
                assertEquals(2, restoredBackbone.sessionCount)
                assertEquals(ConnectionProgress.Connected, h.stateManager.connectionProgress.value[machine.id])
                assertTrue(h.moshEngine.isSessionActive(machine.id))
                val restoredPids = h.moshEngine.activeServerProcesses(machine.id).map { it.pid }
                assertTrue(restoredPids.isNotEmpty())
                assertTrue(restoredPids.none { it in initialPids })

                assertTrue(
                    h.transport.sendPaneInput(
                        machineId = machine.id,
                        paneId = "w1:p1",
                        event = ClientPaneInputEvent.TextCommit("returned-mosh"),
                    ),
                )
                assertTrue(
                    h.transport.sendPaneInput(
                        machineId = machine.id,
                        paneId = "w1:p1",
                        event = ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Enter)),
                    ),
                )
                awaitFrameContains(h.surfaceBus, machine.id, "ECHO:term-1:returned-mosh")

                // 3. Leave and return while UDP is blocked -> reports SshEndpoint with reason and stores memory.
                h.transport.setShownMachine(null)
                assertIs<ActiveBackbone.SshEndpoint>(h.stateManager.activeTransportBackbone.value[machine.id])
                blockUdp.set(true)

                h.transport.setShownMachine(machine.id)
                val blockedBackbone = assertIs<ActiveBackbone.SshEndpoint>(
                    h.stateManager.activeTransportBackbone.value[machine.id],
                )
                val reason = assertNotNull(blockedBackbone.fallbackReason)
                assertTrue("No UDP reply from 127.0.0.1:" in reason, reason)
                assertFalse(h.moshEngine.isSessionActive(machine.id))

                // Subsequent return on the same blocked network uses failure memory with zero new UDP ports.
                val opensAfterBlock = portOpens.get()
                h.transport.setShownMachine(null)
                h.transport.setShownMachine(machine.id)
                assertEquals(opensAfterBlock, portOpens.get(), "Failure memory must skip new UDP ports")
                assertEquals(
                    reason,
                    assertIs<ActiveBackbone.SshEndpoint>(
                        h.stateManager.activeTransportBackbone.value[machine.id],
                    ).fallbackReason,
                )
            } finally {
                h.transport.disconnect(machine.id)
                stopAllFromPidFile(server.commandHome, installId, machine.id)
            }
        }
    }

    /** Test 7: A ProxyJump bastion route and an old Herdr version give the documented fallback reasons. */
    @Test
    fun test7_bastionRouteOldHerdrVersionAndLocalNetworkOffGiveDocumentedReasons(): Unit = runBlocking {
        // Part A: ProxyJump bastion route.
        val sharedKeyManager = AndroidKeystoreKeyManager(allowSoftwareKeys = true)
        TestSshServer(keyManager = sharedKeyManager, allowTcpForwarding = true).start().use { bastion ->
            TestSshServer(keyManager = sharedKeyManager).start().use { target ->
                val h = createHarness(
                    server = target,
                    extraKnownHosts = listOf(bastion.knownHost()),
                    featureFlags = FeatureFlags(moshTransport = true),
                    installId = "install-test7-bastion",
                )
                val machine = target.machine(
                    id = "mosh-test-7-bastion",
                    username = TestSshServer.KEY_USER,
                    authMethod = target.keyAuthMethod,
                    transportMode = TransportMode.AutoPreferMosh,
                ).copy(
                    proxyJump = ProxyJumpConfig(
                        bastionHost = "127.0.0.1",
                        bastionPort = bastion.port,
                        bastionUser = TestSshServer.KEY_USER,
                    ),
                )
                try {
                    h.transport.setShownMachine(machine.id)
                    assertTrue(h.transport.connect(machine), h.debugDump())
                    val backbone = assertIs<ActiveBackbone.SshEndpoint>(
                        h.stateManager.activeTransportBackbone.value[machine.id],
                    )
                    assertEquals(MoshBootstrap.BASTION_UNSUPPORTED_REASON, backbone.fallbackReason)
                    assertFalse(h.moshEngine.isSessionActive(machine.id))
                } finally {
                    h.transport.disconnect(machine.id)
                }
            }
        }

        // Part B: Old Herdr version (0.8.2 < 0.9.0).
        requireMoshServer()
        TestSshServer().start().use { server ->
            server.installHerdr(fakeHerdrScript(version = "0.8.2"))
            val h = createHarness(
                server = server,
                featureFlags = FeatureFlags(moshTransport = true),
                installId = "install-test7-old-herdr",
            )
            val machine = server.machine(
                id = "mosh-test-7-old-herdr",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod,
                transportMode = TransportMode.AutoPreferMosh,
            )
            try {
                h.transport.setShownMachine(machine.id)
                assertTrue(h.transport.connect(machine), h.debugDump())
                val backbone = assertIs<ActiveBackbone.SshEndpoint>(
                    h.stateManager.activeTransportBackbone.value[machine.id],
                )
                assertEquals("Herdr 0.8.2 is too old for Mosh (needs 0.9.0)", backbone.fallbackReason)
                assertFalse(h.moshEngine.isSessionActive(machine.id))
            } finally {
                h.transport.disconnect(machine.id)
            }
        }

        // Part C: Local network permission off during Mosh UDP negotiation (Target SDK 37).
        TestSshServer().start().use { server ->
            server.installHerdr(fakeHerdrScript())
            val allowLocal = AtomicBoolean(true)
            val localView = LocalNetworkView(
                prefixes = listOf(AddressPrefix(byteArrayOf(127, 0, 0, 0), 8)),
                ownAddresses = emptyList(),
                isProtected = true,
            )
            val guard = LocalNetworkGuard(
                hasPermission = { allowLocal.get() },
                localNetwork = { localView },
            )
            val h = createHarness(
                server = server,
                featureFlags = FeatureFlags(moshTransport = true),
                installId = "install-test7-lan",
                localNetworkGuard = guard,
            )
            val machine = server.machine(
                id = "mosh-test-7-lan",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod,
                transportMode = TransportMode.AutoPreferMosh,
            )
            val route = ProxyJumpTunnel().resolveRoute(machine)
            try {
                h.stateManager.setShownMachine(machine.id)
                assertEquals(SshAuthResult.Success, h.backend.authenticate(machine, route))
                // Deny local network permission before UDP negotiation.
                allowLocal.set(false)
                val backbone = assertIs<ActiveBackbone.SshEndpoint>(h.backend.negotiateBackbone(machine, route))
                assertEquals(RealSshBackend.LOCAL_NETWORK_OFF_REASON, backbone.fallbackReason)
            } finally {
                h.backend.disconnect(machine.id)
            }
        }
    }

    private data class Harness(
        val debugLog: SshDebugLog,
        val stateManager: SshStateManager,
        val snapshotBus: EndpointSnapshotBus,
        val surfaceBus: PaneSurfaceBus,
        val notificationBus: SemanticNotificationBus,
        val moshEngine: MoshUdpEngine,
        val backend: RealSshBackend,
        val transport: SshTransportManager,
    ) {
        fun debugDump(): String =
            debugLog.entries.value.joinToString("\n") { "[${it.tag}] ${it.message}" }
    }

    private fun createHarness(
        server: TestSshServer,
        extraKnownHosts: List<com.toxicbakery.app.bison.model.KnownHost> = emptyList(),
        featureFlags: FeatureFlags,
        installId: String,
        surfaceBus: PaneSurfaceBus = PaneSurfaceBus(),
        localNetworkGuard: LocalNetworkGuard = permittedLocalNetwork(),
        networkKeyProvider: () -> String = { RealSshBackend.DEFAULT_NETWORK_KEY },
        connectTimeout: Duration = 3.seconds,
        attachCheckWindow: Duration = 300.milliseconds,
        portFactory: (host: String, port: Int, binder: (DatagramSocket) -> Unit) -> DatagramPort = {
            host,
            port,
            binder,
            ->
            JvmDatagramPort(host = host, port = port, socketBinder = binder)
        },
    ): Harness {
        val debugLog = SshDebugLog()
        val stateManager = SshStateManager()
        val snapshotBus = EndpointSnapshotBus()
        val notificationBus = SemanticNotificationBus()
        val knownHostsStore = KnownHostsStore(InMemoryStoreIOProvider()).apply {
            runBlocking {
                put(server.knownHost())
                extraKnownHosts.forEach { host -> put(host) }
            }
        }
        val moshEngine = MoshUdpEngine(
            sshDebugLog = debugLog,
            paneSurfaceBus = surfaceBus,
            sshStateManager = stateManager,
        )
        val backend = RealSshBackend(
            sshStateManager = stateManager,
            sshDebugLog = debugLog,
            endpointSnapshotBus = snapshotBus,
            paneSurfaceBus = surfaceBus,
            semanticNotificationBus = notificationBus,
            keystoreKeyManager = server.keyManager,
            knownHostsStore = knownHostsStore,
            secretStore = InMemorySecretStore(),
            localNetworkGuard = localNetworkGuard,
            moshUdpEngine = moshEngine,
            featureFlags = featureFlags,
            networkKeyProvider = networkKeyProvider,
            moshPortFactory = portFactory,
            moshConnectTimeout = connectTimeout,
            moshAttachCheckWindow = attachCheckWindow,
            moshInstallIdProvider = { installId },
        )
        val transport = SshTransportManager(
            backend = backend,
            moshUdpEngine = moshEngine,
            sshStateManager = stateManager,
            sshDebugLog = debugLog,
            paneSurfaceBus = surfaceBus,
            foregroundState = ForegroundState.ALWAYS,
            featureFlags = featureFlags,
        )
        return Harness(
            debugLog = debugLog,
            stateManager = stateManager,
            snapshotBus = snapshotBus,
            surfaceBus = surfaceBus,
            notificationBus = notificationBus,
            moshEngine = moshEngine,
            backend = backend,
            transport = transport,
        )
    }

    private class RecordingPaneSurfaceBus : PaneSurfaceBus() {
        private val recorded = Collections.synchronizedList(mutableListOf<Pair<String, PaneSurfaceFrame>>())

        override fun publish(machineId: String, frame: PaneSurfaceFrame) {
            recorded.add(machineId to frame)
            super.publish(machineId, frame)
        }

        fun framesFor(machineId: String): List<PaneSurfaceFrame> =
            synchronized(recorded) { recorded.filter { it.first == machineId }.map { it.second } }
    }

    private suspend fun awaitFrameContains(
        bus: PaneSurfaceBus,
        machineId: String,
        expected: String,
    ): PaneSurfaceFrame = withTimeout(6.seconds) {
        bus.surfaces
            .mapNotNull { it[machineId] }
            .first { frame -> frameText(frame).contains(expected) }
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

    private fun pidFileIn(home: File, installId: String, machineId: String): File =
        File(
            home,
            ".cache/bison-herdr/mosh-${MoshBootstrap.sanitizeInstallId(installId)}-${MoshBootstrap.machineKeyOf(machineId)}.pids",
        )

    private fun isProcessAlive(pid: Long): Boolean {
        val process = ProcessBuilder("kill", "-0", pid.toString())
            .redirectErrorStream(true)
            .start()
        return process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0
    }

    private fun forceStopMoshPids(pids: List<Long>) {
        for (pid in pids) {
            val check = ProcessBuilder("ps", "-p", pid.toString(), "-o", "comm=")
                .redirectErrorStream(true)
                .start()
            val comm = check.inputStream.readBytes().decodeToString().trim()
            check.waitFor(5, TimeUnit.SECONDS)
            if (comm != "mosh-server") continue
            val killer = ProcessBuilder("kill", "-9", pid.toString())
                .redirectErrorStream(true)
                .start()
            killer.waitFor(5, TimeUnit.SECONDS)
        }
    }

    private fun stopAllFromPidFile(home: File, installId: String, machineId: String) {
        val pidFile = pidFileIn(home, installId, machineId)
        if (!pidFile.exists()) return
        val pids = pidFile.readLines().mapNotNull { line -> line.substringAfter('\t', "").trim().toLongOrNull() }
        forceStopMoshPids(pids)
    }

    private fun requireMoshServer(): String {
        val path = System.getenv("PATH").orEmpty().split(File.pathSeparator)
            .map { dir -> File(dir, "mosh-server") }
            .firstOrNull { file -> file.isFile && file.canExecute() }
        if (path != null) return path.absolutePath
        val message = "mosh-server is not on the PATH."
        if (System.getenv(REQUIRE_VARIABLE) == "1") fail("$message $REQUIRE_VARIABLE is 1, so the test fails.")
        throw AssumptionViolatedException("$message Set $REQUIRE_VARIABLE=1 to fail in place of a skip.")
    }

    private class DroppingDatagramPort(override val remoteAddress: String) : DatagramPort {
        private val channel = Channel<ByteArray>(Channel.RENDEZVOUS)
        override val incoming: ReceiveChannel<ByteArray> = channel
        override suspend fun send(datagram: ByteArray) = Unit
        override suspend fun reopen() = Unit
        override fun close() {
            channel.close()
        }
    }

    private companion object {
        const val REQUIRE_VARIABLE = "BISON_REQUIRE_MOSH"

        const val TWO_PANE_SNAPSHOT_JSON =
            """{"id":"snap","result":{"type":"session_snapshot","snapshot":{"focused_workspace_id":"w1","focused_tab_id":"w1:t1","focused_pane_id":"w1:p1","workspaces":[{"workspace_id":"w1","active_tab_id":"w1:t1","label":"main","focused":true}],"tabs":[{"tab_id":"w1:t1","workspace_id":"w1","number":1,"label":"1","focused":true}],"panes":[{"pane_id":"w1:p1","workspace_id":"w1","tab_id":"w1:t1","terminal_id":"term-1","focused":true},{"pane_id":"w1:p2","workspace_id":"w1","tab_id":"w1:t1","terminal_id":"term-2","focused":false}],"agents":[],"layouts":[{"workspace_id":"w1","tab_id":"w1:t1","zoomed":false,"panes":[{"pane_id":"w1:p1","rect":{"x":0,"y":0,"width":40,"height":24},"focused":true},{"pane_id":"w1:p2","rect":{"x":40,"y":0,"width":40,"height":24},"focused":false}],"splits":[]}]}}}"""

        fun fakeHerdrScript(
            version: String = "0.9.5",
            snapshotJson: String = TWO_PANE_SNAPSHOT_JSON,
        ): String =
            """
            #!/bin/sh
            printf '%s\n' "${'$'}*" >> "${'$'}HOME/herdr-args.log"
            session="default"
            if [ "${'$'}1" = "--session" ]; then
              session="${'$'}2"
              shift 2
            fi
            case "${'$'}1" in
              --version)
                echo "herdr $version (fake)"
                exit 0
                ;;
              api)
                if [ "${'$'}2" = "snapshot" ]; then
                  printf '%s\n' '$snapshotJson'
                  exit 0
                fi
                ;;
              remote-api-bridge)
                while IFS= read -r request; do
                  case "${'$'}request" in
                    *pane.read*)
                      pane=$(printf '%s' "${'$'}request" | sed -n 's/.*"pane_id":"\([^"]*\)".*/\1/p')
                      [ -z "${'$'}pane" ] && pane="w1:p1"
                      printf '{"id":"r","result":{"type":"pane_read","read":{"pane_id":"%s","text":"FALLBACK:%s"}}}\n' "${'$'}pane" "${'$'}pane"
                      ;;
                    *)
                      printf '{"id":"r","result":{"type":"ok"}}\n'
                      ;;
                  esac
                done
                exit 0
                ;;
              terminal)
                if [ "${'$'}2" = "attach" ]; then
                  tid="${'$'}3"
                  printf '%s\n' "${'$'}tid" >> "${'$'}HOME/attached.log"
                  behavior_file="${'$'}HOME/attach-behavior-${'$'}tid"
                  behavior="ok"
                  if [ -f "${'$'}behavior_file" ]; then
                    behavior=$(cat "${'$'}behavior_file")
                  fi
                  count_file="${'$'}HOME/attach-count-${'$'}tid"
                  count=0
                  if [ -f "${'$'}count_file" ]; then
                    count=$(cat "${'$'}count_file")
                  fi
                  count=$((count + 1))
                  printf '%s\n' "${'$'}count" > "${'$'}count_file"
                  case "${'$'}behavior" in
                    in_use)
                      printf 'error: terminal attach failed: terminal already has an attached client; retry with --takeover\r\n'
                      exit 1
                      ;;
                    read_in_progress_once)
                      if [ "${'$'}count" -eq 1 ]; then
                        printf 'error: terminal has a read in progress; retry\r\n'
                        exit 1
                      fi
                      ;;
                    connect_failed)
                      printf 'error: failed to connect to server\r\n'
                      exit 1
                      ;;
                  esac
                  printf 'READY:%s:%s\r\n' "${'$'}tid" "${'$'}session"
                  while IFS= read -r line; do
                    if [ "${'$'}line" = "exit" ]; then
                      exit 0
                    fi
                    printf 'ECHO:%s:%s\r\n' "${'$'}tid" "${'$'}line"
                  done
                  exit 0
                fi
                ;;
            esac
            echo "unsupported command: ${'$'}*" >&2
            exit 1
            """.trimIndent() + "\n"
    }
}
