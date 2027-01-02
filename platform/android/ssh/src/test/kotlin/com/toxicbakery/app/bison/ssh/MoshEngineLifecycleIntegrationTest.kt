package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.FeatureFlags
import com.toxicbakery.app.bison.model.TransportMode
import com.toxicbakery.app.bison.mosh.ssp.DatagramPort
import com.toxicbakery.app.bison.mosh.ssp.JvmDatagramPort
import com.toxicbakery.app.bison.protocol.ClientKeyCode
import com.toxicbakery.app.bison.protocol.ClientKeyEvent
import com.toxicbakery.app.bison.protocol.ClientPaneInputEvent
import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame
import com.toxicbakery.app.bison.store.InMemoryStoreIOProvider
import com.toxicbakery.app.bison.store.KnownHostsStore
import java.io.File
import java.net.DatagramSocket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.AssumptionViolatedException

/**
 * Integration tests 8, 9, 10, 11, and 14 of decision 7 against [TestSshServer], a fake `herdr` with raw `0x02 q`
 * detach support, and a real local `mosh-server`.
 *
 * When `mosh-server` is absent on `PATH`, each test skips. When `BISON_REQUIRE_MOSH=1`, each test fails instead.
 * Every test disconnects cleanly and stops any `mosh-server` process from its PID file in a `finally` block.
 */
class MoshEngineLifecycleIntegrationTest {

    /**
     * Test 8: Lifecycle:
     * - A pane leaves the screen, and its session detaches after the hidden delay.
     * - A session ends while its pane stays on the screen, and it starts again.
     * - A stale `mosh-server` of this install for the same terminal stops before the start.
     */
    @Test
    fun test8_hiddenPaneDetachesEndedSessionRestartsAndStaleServerStopsBeforeStart(): Unit = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            val snapshotFile = File(server.commandHome, "snapshot.json")
            snapshotFile.writeText(TWO_PANE_SNAPSHOT_JSON)
            server.installHerdr(fakeRawHerdrScript())
            val installId = "install-test8"
            val h = createHarness(
                server = server,
                installId = installId,
                hiddenPaneDetachDelay = 600.milliseconds,
                restartBackoffDelays = listOf(150.milliseconds, 300.milliseconds, 600.milliseconds),
            )
            val machine = server.machine(
                id = "mosh-test-8",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod,
                transportMode = TransportMode.AutoPreferMosh,
            )
            val route = ProxyJumpTunnel().resolveRoute(machine)
            var stalePid: Long? = null
            try {
                h.transport.setShownMachine(machine.id)
                assertTrue(h.transport.connect(machine), h.debugDump())
                assertEquals(2, h.moshEngine.activePaneIds(machine.id).size)
                awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")

                val pane2Pid = h.moshEngine.activeServerProcesses(machine.id)
                    .first { it.terminalId == "term-2" }.pid

                // 1. Pane w1:p2 leaves the screen -> detaches after hidden delay.
                snapshotFile.writeText(ONE_PANE_SNAPSHOT_JSON)
                assertTrue(h.backend.client.refreshSnapshotAndSurface(machine, route))
                withTimeout(6.seconds) {
                    while (h.moshEngine.isPaneSessionActive(machine.id, "w1:p2")) delay(50.milliseconds)
                }
                withTimeout(5.seconds) {
                    while (isProcessAlive(pane2Pid)) delay(50.milliseconds)
                }
                val detachedLog = File(server.commandHome, "detached.log")
                assertTrue(detachedLog.exists() && "term-2" in detachedLog.readText(), "Expected 0x02 q detach for term-2")

                // 2. Place a stale mosh-server of this install for term-1 in the PID file, then end w1:p1's session.
                val originalPane1Pid = h.moshEngine.activeServerProcesses(machine.id)
                    .first { it.terminalId == "term-1" }.pid
                stalePid = startStaleMoshServerForTerminal(server.commandHome, installId, machine.id, "term-1")
                assertTrue(isProcessAlive(stalePid), "Stale mosh-server must be alive before restart")

                assertTrue(
                    h.transport.sendPaneInput(
                        machineId = machine.id,
                        paneId = "w1:p1",
                        event = ClientPaneInputEvent.TextCommit("exit"),
                    ),
                )
                assertTrue(
                    h.transport.sendPaneInput(
                        machineId = machine.id,
                        paneId = "w1:p1",
                        event = ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Enter)),
                    ),
                )

                // Wait for w1:p1 to restart with a brand-new server PID.
                withTimeout(10.seconds) {
                    while (true) {
                        val currentPid = h.moshEngine.activeServerProcesses(machine.id)
                            .firstOrNull { it.terminalId == "term-1" }?.pid
                        if (currentPid != null && currentPid != originalPane1Pid && currentPid != stalePid) break
                        delay(50.milliseconds)
                    }
                }
                assertFalse(isProcessAlive(stalePid), "Stale server PID $stalePid must stop before the restart")
                awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")
            } finally {
                h.transport.disconnect(machine.id)
                stalePid?.let { forceStopMoshPids(listOf(it)) }
                stopAllFromPidFile(server.commandHome, installId, machine.id)
            }
        }
    }

    /**
     * Test 9: A dead server: SIGKILL of `mosh-server` while its pane is on the screen. The engine starts a new server
     * after the silence rule. After two failed starts, the pane uses `pane.read` with the reason.
     */
    @Test
    fun test9_sigkillDeadServerRestartsAfterSilenceAndTwoFailedStartsFallBackToPaneRead(): Unit = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            File(server.commandHome, "snapshot.json").writeText(ONE_PANE_SNAPSHOT_JSON)
            server.installHerdr(fakeRawHerdrScript())
            val installId = "install-test9"
            val h = createHarness(
                server = server,
                installId = installId,
                silenceRestartTimeout = 1_200.milliseconds,
                silencePostRoamTimeout = 500.milliseconds,
                restartBackoffDelays = listOf(150.milliseconds, 200.milliseconds, 400.milliseconds),
            )
            val machine = server.machine(
                id = "mosh-test-9",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod,
                transportMode = TransportMode.AutoPreferMosh,
            )
            try {
                h.transport.setShownMachine(machine.id)
                assertTrue(h.transport.connect(machine), h.debugDump())
                awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")

                val firstPid = h.moshEngine.activeServerProcesses(machine.id).single().pid

                // 1. SIGKILL the live mosh-server -> silence rule restarts it with a new PID.
                forceStopMoshPids(listOf(firstPid))
                awaitValue(
                    timeout = 5.seconds,
                    description = "exit of mosh-server PID $firstPid after SIGKILL",
                    diagnostics = { "PID $firstPid is still alive after SIGKILL.\n${h.debugDump()}" },
                ) {
                    if (!isProcessAlive(firstPid)) Unit else null
                }

                val restartedPid = awaitValue(
                    timeout = 10.seconds,
                    description = "new mosh-server PID after SIGKILL of $firstPid",
                    diagnostics = {
                        "active=${h.moshEngine.activeServerProcesses(machine.id)}, " +
                            "moshState=${h.stateManager.moshMachineStates.value[machine.id]}, " +
                            "backbone=${h.stateManager.activeTransportBackbone.value[machine.id]}\n${h.debugDump()}"
                    },
                ) {
                    val pid = h.moshEngine.activeServerProcesses(machine.id).firstOrNull()?.pid
                    pid?.takeIf { it != firstPid }
                }
                assertTrue(isProcessAlive(restartedPid))

                // 2. Make the next two starts fail, then SIGKILL again -> after two failed starts, falls back to pane.read.
                File(server.commandHome, "attach-behavior-term-1").writeText("connect_failed\n")
                forceStopMoshPids(listOf(restartedPid))

                awaitValue(
                    timeout = 12.seconds,
                    description = "pane mark Failed after two failed starts",
                    diagnostics = {
                        "active=${h.moshEngine.activeServerProcesses(machine.id)}, " +
                            "moshState=${h.stateManager.moshMachineStates.value[machine.id]}, " +
                            "backbone=${h.stateManager.activeTransportBackbone.value[machine.id]}\n${h.debugDump()}"
                    },
                ) {
                    h.stateManager.moshMachineStates.value[machine.id]?.paneStates?.get("w1:p1")
                        ?.takeIf { it.mark == MoshPaneStatusMark.Failed }
                }
                val paneState = assertNotNull(h.stateManager.moshMachineStates.value[machine.id]?.paneStates?.get("w1:p1"))
                assertEquals(MoshPaneStatusMark.Failed, paneState.mark)
                assertNotNull(paneState.reason)
                assertFalse(h.moshEngine.isPaneSessionActive(machine.id, "w1:p1"))
                awaitFrameContains(h.surfaceBus, machine.id, "FALLBACK:w1:p1")
            } finally {
                h.transport.disconnect(machine.id)
                stopAllFromPidFile(server.commandHome, installId, machine.id)
            }
        }
    }

    /**
     * Test 10: UDP loss after a network change, with the lease on:
     * - A relay drops all datagrams after the change. 3 s after the first datagram from the new socket, panes move to
     *   `pane.read` with the `UdpBlocked` mark, servers stop, and an unacknowledged key gives `NotConfirmed`.
     * - A dead server PID gives the restart rule, not D4.
     */
    @Test
    fun test10_d4UdpLossSwitchesToPaneReadStopsServersTracksNotConfirmedAndDeadPidRestartsInstead(): Unit = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            File(server.commandHome, "snapshot.json").writeText(ONE_PANE_SNAPSHOT_JSON)
            server.installHerdr(fakeRawHerdrScript())
            val installId = "install-test10"
            val dropUdp = AtomicBoolean(false)
            val h = createHarness(
                server = server,
                installId = installId,
                d4Window = 3.seconds,
                restartBackoffDelays = listOf(150.milliseconds, 300.milliseconds, 600.milliseconds),
                portFactory = { host, port, binder ->
                    ControllableDatagramPort(
                        delegate = JvmDatagramPort(host = host, port = port, socketBinder = binder),
                        dropFlag = dropUdp,
                    )
                },
            )
            val machine = server.machine(
                id = "mosh-test-10",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod,
                transportMode = TransportMode.AutoPreferMosh,
            )
            try {
                h.transport.setShownMachine(machine.id)
                assertTrue(h.transport.connect(machine), h.debugDump())
                awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")

                // Part A: Dead server PID + network change -> ps -p sees dead PID -> triggers restart rule, NOT D4.
                val pidBeforeKill = h.moshEngine.activeServerProcesses(machine.id).single().pid
                forceStopMoshPids(listOf(pidBeforeKill))
                h.transport.onNetworkAvailable(machine.id, NetworkBinding("net-dead-pid"))

                val restartedPid = withTimeout(15.seconds) {
                    while (true) {
                        val pid = h.moshEngine.activeServerProcesses(machine.id).firstOrNull()?.pid
                        if (pid != null && pid != pidBeforeKill) return@withTimeout pid
                        delay(50.milliseconds)
                    }
                    0L
                }
                assertIs<ActiveBackbone.MoshUdp>(
                    h.stateManager.activeTransportBackbone.value[machine.id],
                    "Dead server PID must trigger restart rule, not D4",
                )
                assertTrue(isProcessAlive(restartedPid))

                // Part B: Drop all UDP datagrams with server ALIVE, type an unacknowledged key, trigger network change.
                // With the lease on, the control lane enters 5 s NetworkSettle; D4 fires after the settle and
                // liveness check pass (decision 6, test 10 with settle).
                dropUdp.set(true)
                assertTrue(
                    h.transport.sendPaneInput(
                        machineId = machine.id,
                        paneId = "w1:p1",
                        event = ClientPaneInputEvent.TextCommit("unacked"),
                    ),
                )
                val changeStartedMs = System.nanoTime() / 1_000_000L
                h.transport.onNetworkAvailable(machine.id, NetworkBinding("net-udp-blocked"))

                withTimeout(12.seconds) {
                    while (h.stateManager.activeTransportBackbone.value[machine.id] !is ActiveBackbone.SshEndpoint) {
                        delay(50.milliseconds)
                    }
                }
                val elapsedMs = (System.nanoTime() / 1_000_000L) - changeStartedMs
                assertTrue(
                    elapsedMs >= 4_800L,
                    "D4 with foreground settle must wait 5 s settle and 3 s D4 window, fired after $elapsedMs ms",
                )

                val backbone = assertIs<ActiveBackbone.SshEndpoint>(
                    h.stateManager.activeTransportBackbone.value[machine.id],
                )
                assertEquals(MoshUdpEngine.D4_UDP_BLOCKED_REASON, backbone.fallbackReason)

                val paneState = assertNotNull(h.stateManager.moshMachineStates.value[machine.id]?.paneStates?.get("w1:p1"))
                assertEquals(MoshPaneStatusMark.UdpBlocked, paneState.mark)
                assertTrue(paneState.unconfirmedCount >= 1, "Unacknowledged key must give NotConfirmed count")
                assertEquals(MoshUdpEngine.D4_UDP_BLOCKED_REASON, paneState.reason)

                withTimeout(5.seconds) {
                    while (isProcessAlive(restartedPid)) delay(50.milliseconds)
                }
                awaitFrameContains(h.surfaceBus, machine.id, "FALLBACK:w1:p1")
            } finally {
                dropUdp.set(false)
                h.transport.disconnect(machine.id)
                stopAllFromPidFile(server.commandHome, installId, machine.id)
            }
        }
    }

    /**
     * Test 11: Background:
     * - Zero datagrams go out while parked, except for a wake by a new user state.
     * - After the background detach delay, the engine sends `0x02 q` detach and the fake attach exits.
     * - With a closed control lane, the machine has no active Mosh session (`hasActiveSession == false`).
     */
    @Test
    fun test11_backgroundParkSendsZeroDatagramsWakesForInputThenDetachesAndBecomesInactive(): Unit = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            File(server.commandHome, "snapshot.json").writeText(ONE_PANE_SNAPSHOT_JSON)
            server.installHerdr(fakeRawHerdrScript())
            val installId = "install-test11"
            val sentCounter = AtomicInteger(0)
            val foreground = MutableForegroundState(true)
            val h = createHarness(
                server = server,
                installId = installId,
                foregroundState = foreground,
                backgroundDetachDelay = 3_500.milliseconds,
                portFactory = { host, port, binder ->
                    CountingDatagramPort(
                        delegate = JvmDatagramPort(host = host, port = port, socketBinder = binder),
                        sentCounter = sentCounter,
                    )
                },
            )
            val machine = server.machine(
                id = "mosh-test-11",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod,
                transportMode = TransportMode.AutoPreferMosh,
            )
            try {
                h.transport.setShownMachine(machine.id)
                assertTrue(h.transport.connect(machine), h.debugDump())
                awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")
                val serverPid = h.moshEngine.activeServerProcesses(machine.id).single().pid

                // Park in background.
                foreground.inForeground = false
                h.transport.setSurfaceLease(machine.id, active = false)
                delay(150.milliseconds)
                val sentAfterPark = sentCounter.get()
                delay(600.milliseconds)
                assertEquals(sentAfterPark, sentCounter.get(), "No datagram may go out while parked")

                // Wake by a new user state reaches the pane in the background.
                val wakeResult = h.moshEngine.sendInputWithConfirmation(
                    machineId = machine.id,
                    paneId = "w1:p1",
                    bytes = "wake-ok\r".encodeToByteArray(),
                )
                assertEquals(MoshSendResult.Confirmed, wakeResult)
                assertTrue(sentCounter.get() > sentAfterPark, "Wake must send datagrams")
                awaitFrameContains(h.surfaceBus, machine.id, "ECHO:term-1:wake-ok")

                // After backgroundDetachDelay, engine sends 0x02 q detach and fake attach exits.
                withTimeout(6.seconds) {
                    while (h.moshEngine.isSessionActive(machine.id)) delay(50.milliseconds)
                }
                withTimeout(5.seconds) {
                    while (isProcessAlive(serverPid)) delay(50.milliseconds)
                }
                val detachedLog = File(server.commandHome, "detached.log")
                assertTrue(detachedLog.exists() && "term-1" in detachedLog.readText())

                // Simulate closed control lane: MoshMachineState has no active session and lane is Offline ->
                // ServiceStopPolicy counts the machine as inactive (covered in virtual time in ServiceStopPolicyTest).
                h.moshEngine.onControlLaneOffline(machine.id, MoshControlLaneState.Offline)
                val moshState = assertNotNull(h.stateManager.moshMachineStates.value[machine.id])
                assertEquals(MoshControlLaneState.Offline, moshState.controlLane)
                assertFalse(moshState.hasActiveSession)
            } finally {
                h.transport.disconnect(machine.id)
                stopAllFromPidFile(server.commandHome, installId, machine.id)
            }
        }
    }

    /**
     * Test 14: A network change in the background with a `Live` lane gives no D4. The unpark gives a reply and no D4.
     * Then keeping the app in the background for 3 minutes or more on the injected clock stops old servers and starts
     * new sessions at the move to the foreground, with no D4.
     */
    @Test
    fun test14_backgroundNetworkChangeWithLiveLaneGivesNoD4AndLongBackgroundClockStartsFreshSessions(): Unit = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            File(server.commandHome, "snapshot.json").writeText(ONE_PANE_SNAPSHOT_JSON)
            server.installHerdr(fakeRawHerdrScript())
            val installId = "install-test14"
            val fakeClockMs = AtomicLong(1_000L)
            val foreground = MutableForegroundState(true)
            val h = createHarness(
                server = server,
                installId = installId,
                foregroundState = foreground,
                elapsedRealtimeMs = { fakeClockMs.get() },
                d4Window = 1_500.milliseconds,
                backgroundDetachDelay = 3.minutes,
            )
            val machine = server.machine(
                id = "mosh-test-14",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod,
                transportMode = TransportMode.AutoPreferMosh,
            )
            try {
                h.transport.setShownMachine(machine.id)
                assertTrue(h.transport.connect(machine), h.debugDump())
                awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")
                val initialPid = h.moshEngine.activeServerProcesses(machine.id).single().pid

                // 1. Go to background while SSH lane is Live; network changes -> NO D4.
                foreground.inForeground = false
                h.transport.setSurfaceLease(machine.id, active = false)
                h.transport.onNetworkAvailable(machine.id, NetworkBinding("net-bg-1"))
                delay(2_000.milliseconds)
                assertIs<ActiveBackbone.MoshUdp>(
                    h.stateManager.activeTransportBackbone.value[machine.id],
                    "Network change in background with Live lane must give no D4",
                )

                // 2. Return to foreground (< 3 min) -> unpark gets a reply and NO D4.
                fakeClockMs.set(30_000L)
                foreground.inForeground = true
                h.transport.setSurfaceLease(machine.id, active = true)
                delay(2_000.milliseconds)
                assertIs<ActiveBackbone.MoshUdp>(h.stateManager.activeTransportBackbone.value[machine.id])
                assertEquals(listOf(initialPid), h.moshEngine.activeServerProcesses(machine.id).map { it.pid })

                // 3. Go to background again and advance injected clock >= 3 minutes (simulating CPU sleep).
                foreground.inForeground = false
                h.transport.setSurfaceLease(machine.id, active = false)
                fakeClockMs.set(30_000L + 3.minutes.inWholeMilliseconds + 5_000L)

                // 4. Move to foreground -> stops old server PID and starts a fresh session with a new PID, NO D4.
                foreground.inForeground = true
                h.transport.setSurfaceLease(machine.id, active = true)

                val newPid = withTimeout(10.seconds) {
                    while (true) {
                        val pid = h.moshEngine.activeServerProcesses(machine.id).firstOrNull()?.pid
                        if (pid != null && pid != initialPid) return@withTimeout pid
                        delay(50.milliseconds)
                    }
                    0L
                }
                assertIs<ActiveBackbone.MoshUdp>(h.stateManager.activeTransportBackbone.value[machine.id])
                assertFalse(isProcessAlive(initialPid), "Old server PID $initialPid must stop after long background")
                assertTrue(isProcessAlive(newPid))
                awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")
            } finally {
                h.transport.disconnect(machine.id)
                stopAllFromPidFile(server.commandHome, installId, machine.id)
            }
        }
    }

    private class MutableForegroundState(
        @Volatile var inForeground: Boolean,
    ) : ForegroundState {
        override fun isInForeground(): Boolean = inForeground
    }

    private class ControllableDatagramPort(
        private val delegate: JvmDatagramPort,
        private val dropFlag: AtomicBoolean,
    ) : DatagramPort {
        private val filteredIncoming = Channel<ByteArray>(Channel.UNLIMITED)
        private val pumpThread: Thread

        override val remoteAddress: String get() = delegate.remoteAddress
        override val incoming: ReceiveChannel<ByteArray> get() = filteredIncoming

        init {
            pumpThread = Thread(
                {
                    runBlocking {
                        for (packet in delegate.incoming) {
                            if (!dropFlag.get()) {
                                filteredIncoming.trySend(packet)
                            }
                        }
                        filteredIncoming.close()
                    }
                },
                "bison-test-udp-filter",
            ).apply {
                isDaemon = true
                start()
            }
        }

        override suspend fun send(datagram: ByteArray) {
            if (!dropFlag.get()) {
                delegate.send(datagram)
            }
        }

        override suspend fun reopen() {
            delegate.reopen()
        }

        override fun close() {
            delegate.close()
            filteredIncoming.close()
        }
    }

    private class CountingDatagramPort(
        private val delegate: JvmDatagramPort,
        private val sentCounter: AtomicInteger,
    ) : DatagramPort {
        override val remoteAddress: String get() = delegate.remoteAddress
        override val incoming: ReceiveChannel<ByteArray> get() = delegate.incoming

        override suspend fun send(datagram: ByteArray) {
            sentCounter.incrementAndGet()
            delegate.send(datagram)
        }

        override suspend fun reopen() {
            delegate.reopen()
        }

        override fun close() {
            delegate.close()
        }
    }

    private data class Harness(
        val debugLog: SshDebugLog,
        val stateManager: SshStateManager,
        val surfaceBus: PaneSurfaceBus,
        val moshEngine: MoshUdpEngine,
        val backend: RealSshBackend,
        val transport: SshTransportManager,
    ) {
        fun debugDump(): String =
            debugLog.entries.value.joinToString("\n") { "[${it.tag}] ${it.message}" }
    }

    private fun createHarness(
        server: TestSshServer,
        installId: String,
        foregroundState: ForegroundState = ForegroundState.ALWAYS,
        elapsedRealtimeMs: (() -> Long)? = null,
        hiddenPaneDetachDelay: Duration = MoshUdpEngine.HIDDEN_PANE_DETACH_DELAY,
        backgroundDetachDelay: Duration = MoshUdpEngine.BACKGROUND_DETACH_DELAY,
        silenceRestartTimeout: Duration = MoshUdpEngine.SILENCE_RESTART_TIMEOUT,
        silencePostRoamTimeout: Duration = MoshUdpEngine.SILENCE_POST_ROAM_TIMEOUT,
        d4Window: Duration = MoshUdpEngine.D4_WINDOW,
        restartBackoffDelays: List<Duration> = MoshUdpEngine.RESTART_BACKOFF_DELAYS,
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
        val surfaceBus = PaneSurfaceBus()
        val notificationBus = SemanticNotificationBus()
        val knownHostsStore = KnownHostsStore(InMemoryStoreIOProvider()).apply {
            runBlocking { put(server.knownHost()) }
        }
        val flags = FeatureFlags(moshTransport = true)
        val moshEngine = MoshUdpEngine(
            sshDebugLog = debugLog,
            paneSurfaceBus = surfaceBus,
            sshStateManager = stateManager,
            elapsedRealtimeMs = elapsedRealtimeMs,
            hiddenPaneDetachDelay = hiddenPaneDetachDelay,
            backgroundDetachDelay = backgroundDetachDelay,
            silenceRestartTimeout = silenceRestartTimeout,
            silencePostRoamTimeout = silencePostRoamTimeout,
            d4Window = d4Window,
            restartBackoffDelays = restartBackoffDelays,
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
            localNetworkGuard = permittedLocalNetwork(),
            moshUdpEngine = moshEngine,
            featureFlags = flags,
            moshPortFactory = portFactory,
            moshAttachCheckWindow = 300.milliseconds,
            moshInstallIdProvider = { installId },
        )
        val transport = SshTransportManager(
            backend = backend,
            moshUdpEngine = moshEngine,
            sshStateManager = stateManager,
            sshDebugLog = debugLog,
            paneSurfaceBus = surfaceBus,
            foregroundState = foregroundState,
            featureFlags = flags,
        )
        return Harness(debugLog, stateManager, surfaceBus, moshEngine, backend, transport)
    }

    private fun startStaleMoshServerForTerminal(
        home: File,
        installId: String,
        machineId: String,
        terminalId: String,
    ): Long {
        val process = ProcessBuilder(
            "mosh-server",
            "new",
            "-i",
            "127.0.0.1",
            "-c",
            "256",
            "-l",
            "LANG=C.UTF-8",
            "--",
            "sh",
            "-c",
            "sleep 60 # terminal attach $terminalId",
        ).redirectErrorStream(true).start()
        val output = process.inputStream.readBytes().decodeToString()
        process.waitFor(5, TimeUnit.SECONDS)
        val pid = Regex("""\[mosh-server detached, pid = (\d+)]""").find(output)?.groupValues?.get(1)?.toLong()
            ?: error("Could not parse stale mosh-server PID from:\n$output")
        val pidFile = pidFileIn(home, installId, machineId)
        pidFile.parentFile?.mkdirs()
        pidFile.appendText("$terminalId\t$pid\n")
        return pid
    }

    private suspend fun <T : Any> awaitValue(
        timeout: Duration,
        description: String,
        diagnostics: () -> String,
        poll: () -> T?,
    ): T {
        var found: T? = null
        withTimeoutOrNull(timeout) {
            while (found == null) {
                found = poll()
                if (found == null) delay(50.milliseconds)
            }
        }
        return found ?: fail("Did not get $description in $timeout.\n${diagnostics()}")
    }

    private suspend fun awaitFrameContains(
        bus: PaneSurfaceBus,
        machineId: String,
        expected: String,
    ): PaneSurfaceFrame = withTimeout(8.seconds) {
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

    private companion object {
        const val REQUIRE_VARIABLE = "BISON_REQUIRE_MOSH"

        const val ONE_PANE_SNAPSHOT_JSON =
            """{"id":"snap","result":{"type":"session_snapshot","snapshot":{"focused_workspace_id":"w1","focused_tab_id":"w1:t1","focused_pane_id":"w1:p1","workspaces":[{"workspace_id":"w1","active_tab_id":"w1:t1","label":"main","focused":true}],"tabs":[{"tab_id":"w1:t1","workspace_id":"w1","number":1,"label":"1","focused":true}],"panes":[{"pane_id":"w1:p1","workspace_id":"w1","tab_id":"w1:t1","terminal_id":"term-1","focused":true}],"agents":[],"layouts":[{"workspace_id":"w1","tab_id":"w1:t1","zoomed":false,"panes":[{"pane_id":"w1:p1","rect":{"x":0,"y":0,"width":80,"height":24},"focused":true}],"splits":[]}]}}}"""

        const val TWO_PANE_SNAPSHOT_JSON =
            """{"id":"snap","result":{"type":"session_snapshot","snapshot":{"focused_workspace_id":"w1","focused_tab_id":"w1:t1","focused_pane_id":"w1:p1","workspaces":[{"workspace_id":"w1","active_tab_id":"w1:t1","label":"main","focused":true}],"tabs":[{"tab_id":"w1:t1","workspace_id":"w1","number":1,"label":"1","focused":true}],"panes":[{"pane_id":"w1:p1","workspace_id":"w1","tab_id":"w1:t1","terminal_id":"term-1","focused":true},{"pane_id":"w1:p2","workspace_id":"w1","tab_id":"w1:t1","terminal_id":"term-2","focused":false}],"agents":[],"layouts":[{"workspace_id":"w1","tab_id":"w1:t1","zoomed":false,"panes":[{"pane_id":"w1:p1","rect":{"x":0,"y":0,"width":40,"height":24},"focused":true},{"pane_id":"w1:p2","rect":{"x":40,"y":0,"width":40,"height":24},"focused":false}],"splits":[]}]}}}"""

        fun fakeRawHerdrScript(): String =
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
                echo "herdr 0.9.5 (fake)"
                exit 0
                ;;
              api)
                if [ "${'$'}2" = "snapshot" ]; then
                  cat "${'$'}HOME/snapshot.json"
                  printf '\n'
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
                  case "${'$'}behavior" in
                    connect_failed)
                      printf 'error: failed to connect to server\r\n'
                      exit 1
                      ;;
                  esac
                  stty raw -echo 2>/dev/null || true
                  printf 'READY:%s:%s\r\n' "${'$'}tid" "${'$'}session"
                  prev_ctrl_b=0
                  buf=""
                  while :; do
                    hex=$(dd bs=1 count=1 2>/dev/null | od -An -tx1 | tr -d ' \n')
                    [ -z "${'$'}hex" ] && exit 0
                    if [ "${'$'}prev_ctrl_b" -eq 1 ]; then
                      if [ "${'$'}hex" = "71" ]; then
                        printf '%s\n' "${'$'}tid" >> "${'$'}HOME/detached.log"
                        exit 0
                      fi
                      prev_ctrl_b=0
                    fi
                    if [ "${'$'}hex" = "02" ]; then
                      prev_ctrl_b=1
                      continue
                    fi
                    if [ "${'$'}hex" = "0d" ] || [ "${'$'}hex" = "0a" ]; then
                      if [ "${'$'}buf" = "exit" ]; then
                        exit 0
                      fi
                      printf 'ECHO:%s:%s\r\n' "${'$'}tid" "${'$'}buf"
                      buf=""
                    else
                      oct=$(printf '%03o' "0x${'$'}hex")
                      ch=$(printf "\\${'$'}oct")
                      buf="${'$'}{buf}${'$'}ch"
                    fi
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
