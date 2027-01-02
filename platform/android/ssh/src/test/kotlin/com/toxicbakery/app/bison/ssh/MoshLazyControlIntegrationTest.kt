package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.FeatureFlags
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.SshAuthMethod
import com.toxicbakery.app.bison.model.TransportMode
import com.toxicbakery.app.bison.mosh.ssp.DatagramPort
import com.toxicbakery.app.bison.mosh.ssp.JvmDatagramPort
import com.toxicbakery.app.bison.protocol.ClientKeyCode
import com.toxicbakery.app.bison.protocol.ClientKeyEvent
import com.toxicbakery.app.bison.protocol.ClientPaneInputEvent
import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame
import com.toxicbakery.app.bison.store.InMemoryStoreIOProvider
import com.toxicbakery.app.bison.store.KnownHostsStore
import java.io.Closeable
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.AssumptionViolatedException

/**
 * Integration tests 12 and 13 of decision 7 against [TestSshServer], a fake `herdr`, a real local `mosh-server`,
 * a local TCP relay (reset and silent-drop IP-change variants), and a local UDP relay (source-port change).
 *
 * When `mosh-server` is absent on `PATH`, each test skips. When `BISON_REQUIRE_MOSH=1`, each test fails instead.
 */
class MoshLazyControlIntegrationTest {

    private enum class IpChangeVariant {
        Reset,
        SilentDrop,
    }

    /** Test 12, foreground run (Reset variant). */
    @Test
    fun test12_foregroundNetworkChangeResetVariant(): Unit = runBlocking {
        runForegroundIpChange(IpChangeVariant.Reset)
    }

    /** Test 12, foreground run (Silent drop variant). */
    @Test
    fun test12_foregroundNetworkChangeSilentDropVariant(): Unit = runBlocking {
        runForegroundIpChange(IpChangeVariant.SilentDrop)
    }

    private suspend fun runForegroundIpChange(variant: IpChangeVariant) {
        requireMoshServer()
        TestSshServer().start().use { server ->
            LocalTcpRelay(TestSshServer.HOST, server.port).use { tcpRelay ->
                File(server.commandHome, "snapshot.json").writeText(ONE_PANE_SNAPSHOT_JSON)
                server.installHerdr(fakeRawHerdrScript())
                val installId = "install-t12-fg-${variant.name.lowercase()}"
                val udpRelays = CopyOnWriteArrayList<LocalUdpRelay>()
                val h = createHarness(
                    server = server,
                    installId = installId,
                    knownHostPort = tcpRelay.port,
                    portFactory = { host, port, binder ->
                        val relay = LocalUdpRelay(host, port)
                        udpRelays += relay
                        JvmDatagramPort(host = TestSshServer.HOST, port = relay.clientPort, socketBinder = binder)
                    },
                )
                val machine = server.machine(
                    id = "mosh-t12-fg-${variant.name.lowercase()}",
                    username = TestSshServer.KEY_USER,
                    authMethod = server.keyAuthMethod,
                    transportMode = TransportMode.AutoPreferMosh,
                ).copy(port = tcpRelay.port)
                try {
                    h.transport.setShownMachine(machine.id)
                    assertTrue(h.transport.connect(machine), h.debugDump())
                    awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")
                    val initialSessions = server.openedSessions
                    assertTrue(initialSessions >= 1)

                    // 1. Lease is on. Make IP change (TCP variant + UDP source port change) and call onNetworkAvailable.
                    val changeAtMs = nowMs()
                    when (variant) {
                        IpChangeVariant.Reset -> tcpRelay.resetActiveConnections()
                        IpChangeVariant.SilentDrop -> tcpRelay.silentDropActiveConnections()
                    }
                    udpRelays.forEach { it.changeSourcePort() }
                    h.transport.onNetworkAvailable(machine.id, NetworkBinding("net-fg-${variant.name}"))

                    // 2. Type text + Enter. Output shows within 2 s and SSH session count has NOT changed.
                    val marker = "fg_${variant.name.lowercase()}"
                    assertTrue(
                        h.transport.sendPaneInput(machine.id, "w1:p1", ClientPaneInputEvent.TextCommit(marker)),
                    )
                    assertTrue(
                        h.transport.sendPaneInput(
                            machine.id,
                            "w1:p1",
                            ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Enter)),
                        ),
                    )
                    withTimeout(2.seconds) {
                        awaitFrameContains(h.surfaceBus, machine.id, "ECHO:term-1:$marker")
                    }
                    assertEquals(
                        initialSessions,
                        server.openedSessions,
                        "Mosh terminal must show output with zero new SSH sessions during settle ($variant)",
                    )

                    // 3. Reset: +1 session in 5 s to 6 s; SilentDrop: +1 session in 5 s to 9 s.
                    withTimeout(11.seconds) {
                        while (server.openedSessions < initialSessions + 1) delay(50.milliseconds)
                    }
                    val elapsedMs = nowMs() - changeAtMs
                    val maxExpectedMs = if (variant == IpChangeVariant.Reset) 6_200L else 9_200L
                    assertTrue(
                        elapsedMs in 4_800L..maxExpectedMs,
                        "Expected new SSH session in 5..${maxExpectedMs / 1000} s for $variant, got $elapsedMs ms",
                    )
                    awaitCondition(10.seconds) {
                        h.stateManager.moshMachineStates.value[machine.id]?.controlLane == MoshControlLaneState.Open
                    }
                    delay(500.milliseconds)
                    assertEquals(
                        initialSessions + 1,
                        server.openedSessions,
                        "Foreground IP change ($variant) must open exactly one new SSH session",
                    )
                } finally {
                    h.transport.disconnect(machine.id)
                    udpRelays.forEach { it.close() }
                    stopAllFromPidFile(server.commandHome, installId, machine.id)
                }
            }
        }
    }

    /** Test 12, foreground run with the loss first (500 ms before onNetworkAvailable). */
    @Test
    fun test12_foregroundLossFirstWaitsForFullSettleAndOpensOneSession(): Unit = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            LocalTcpRelay(TestSshServer.HOST, server.port).use { tcpRelay ->
                File(server.commandHome, "snapshot.json").writeText(ONE_PANE_SNAPSHOT_JSON)
                server.installHerdr(fakeRawHerdrScript())
                val installId = "install-t12-loss-first"
                val udpRelays = CopyOnWriteArrayList<LocalUdpRelay>()
                val h = createHarness(
                    server = server,
                    installId = installId,
                    knownHostPort = tcpRelay.port,
                    portFactory = { host, port, binder ->
                        val relay = LocalUdpRelay(host, port)
                        udpRelays += relay
                        JvmDatagramPort(host = TestSshServer.HOST, port = relay.clientPort, socketBinder = binder)
                    },
                )
                val machine = server.machine(
                    id = "mosh-t12-loss-first",
                    username = TestSshServer.KEY_USER,
                    authMethod = server.keyAuthMethod,
                    transportMode = TransportMode.AutoPreferMosh,
                ).copy(port = tcpRelay.port)
                try {
                    h.transport.setShownMachine(machine.id)
                    assertTrue(h.transport.connect(machine), h.debugDump())
                    awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")
                    val initialSessions = server.openedSessions

                    // Close SSH 500 ms BEFORE onNetworkAvailable.
                    tcpRelay.resetActiveConnections()
                    delay(500.milliseconds)
                    assertEquals(initialSessions, server.openedSessions, "LossHold must prevent attempt in first 500 ms")

                    val netChangeAtMs = nowMs()
                    udpRelays.forEach { it.changeSourcePort() }
                    h.transport.onNetworkAvailable(machine.id, NetworkBinding("net-loss-first"))

                    // Verify no attempt occurs before the 5 s settle ends.
                    delay(4_200.milliseconds)
                    assertEquals(initialSessions, server.openedSessions, "No attempt may occur before settle ends")

                    withTimeout(4.seconds) {
                        while (server.openedSessions < initialSessions + 1) delay(50.milliseconds)
                    }
                    val elapsedSinceNetMs = nowMs() - netChangeAtMs
                    assertTrue(elapsedSinceNetMs >= 4_800L, "Expected reconnect after 5 s settle, got $elapsedSinceNetMs ms")
                    delay(400.milliseconds)
                    assertEquals(initialSessions + 1, server.openedSessions)
                } finally {
                    h.transport.disconnect(machine.id)
                    udpRelays.forEach { it.close() }
                    stopAllFromPidFile(server.commandHome, installId, machine.id)
                }
            }
        }
    }

    /** Test 12, foreground run with two changes (second change at +3 s resets 5 s timer). */
    @Test
    fun test12_foregroundTwoChangesResetsSettleTimerAndOpensOneSession(): Unit = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            LocalTcpRelay(TestSshServer.HOST, server.port).use { tcpRelay ->
                File(server.commandHome, "snapshot.json").writeText(ONE_PANE_SNAPSHOT_JSON)
                server.installHerdr(fakeRawHerdrScript())
                val installId = "install-t12-two-changes"
                val udpRelays = CopyOnWriteArrayList<LocalUdpRelay>()
                val h = createHarness(
                    server = server,
                    installId = installId,
                    knownHostPort = tcpRelay.port,
                    portFactory = { host, port, binder ->
                        val relay = LocalUdpRelay(host, port)
                        udpRelays += relay
                        JvmDatagramPort(host = TestSshServer.HOST, port = relay.clientPort, socketBinder = binder)
                    },
                )
                val machine = server.machine(
                    id = "mosh-t12-two-changes",
                    username = TestSshServer.KEY_USER,
                    authMethod = server.keyAuthMethod,
                    transportMode = TransportMode.AutoPreferMosh,
                ).copy(port = tcpRelay.port)
                try {
                    h.transport.setShownMachine(machine.id)
                    assertTrue(h.transport.connect(machine), h.debugDump())
                    awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")
                    val initialSessions = server.openedSessions

                    // First IP change at t = 0.
                    tcpRelay.resetActiveConnections()
                    udpRelays.forEach { it.changeSourcePort() }
                    h.transport.onNetworkAvailable(machine.id, NetworkBinding("net-change-1"))

                    // Second IP change 3 s later resets the 5 s settle timer.
                    delay(3.seconds)
                    assertEquals(initialSessions, server.openedSessions)
                    val secondChangeAtMs = nowMs()
                    udpRelays.forEach { it.changeSourcePort() }
                    h.transport.onNetworkAvailable(machine.id, NetworkBinding("net-change-2"))

                    // Still zero new sessions 3.5 s after the second change (6.5 s after the first).
                    delay(3_500.milliseconds)
                    assertEquals(initialSessions, server.openedSessions, "Second change must reset the 5 s timer")

                    withTimeout(4.seconds) {
                        while (server.openedSessions < initialSessions + 1) delay(50.milliseconds)
                    }
                    val elapsedAfterSecondMs = nowMs() - secondChangeAtMs
                    assertTrue(
                        elapsedAfterSecondMs >= 4_800L,
                        "Expected >= 5 s after second change, got $elapsedAfterSecondMs ms",
                    )
                    delay(400.milliseconds)
                    assertEquals(initialSessions + 1, server.openedSessions)
                } finally {
                    h.transport.disconnect(machine.id)
                    udpRelays.forEach { it.close() }
                    stopAllFromPidFile(server.commandHome, installId, machine.id)
                }
            }
        }
    }

    /** Test 12, foreground loss with no network change (first attempt starts 2 s later, D2). */
    @Test
    fun test12_foregroundLossWithNoNetworkChangeWaitsTwoSecondsThenReconnects(): Unit = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            LocalTcpRelay(TestSshServer.HOST, server.port).use { tcpRelay ->
                File(server.commandHome, "snapshot.json").writeText(ONE_PANE_SNAPSHOT_JSON)
                server.installHerdr(fakeRawHerdrScript())
                val installId = "install-t12-loss-only"
                val h = createHarness(
                    server = server,
                    installId = installId,
                    knownHostPort = tcpRelay.port,
                )
                val machine = server.machine(
                    id = "mosh-t12-loss-only",
                    username = TestSshServer.KEY_USER,
                    authMethod = server.keyAuthMethod,
                    transportMode = TransportMode.AutoPreferMosh,
                ).copy(port = tcpRelay.port)
                try {
                    h.transport.setShownMachine(machine.id)
                    assertTrue(h.transport.connect(machine), h.debugDump())
                    awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")
                    val initialSessions = server.openedSessions

                    val closedAtMs = nowMs()
                    tcpRelay.resetActiveConnections()

                    // Must hold 2 s (D2) with zero attempts before reconnecting.
                    delay(1_500.milliseconds)
                    assertEquals(initialSessions, server.openedSessions, "No attempt may run during 2 s LossHold")

                    withTimeout(4.seconds) {
                        while (server.openedSessions < initialSessions + 1) delay(50.milliseconds)
                    }
                    val elapsedMs = nowMs() - closedAtMs
                    assertTrue(
                        elapsedMs in 1_850L..3_200L,
                        "First attempt after foreground loss must start ~2 s later, got $elapsedMs ms",
                    )
                    delay(400.milliseconds)
                    assertEquals(initialSessions + 1, server.openedSessions)
                } finally {
                    h.transport.disconnect(machine.id)
                    stopAllFromPidFile(server.commandHome, installId, machine.id)
                }
            }
        }
    }

    /** Test 12, background run (Reset variant). */
    @Test
    fun test12_backgroundNetworkChangeResetVariant(): Unit = runBlocking {
        runBackgroundIpChange(IpChangeVariant.Reset)
    }

    /** Test 12, background run (Silent drop variant). */
    @Test
    fun test12_backgroundNetworkChangeSilentDropVariant(): Unit = runBlocking {
        runBackgroundIpChange(IpChangeVariant.SilentDrop)
    }

    private suspend fun runBackgroundIpChange(variant: IpChangeVariant) {
        requireMoshServer()
        TestSshServer().start().use { server ->
            LocalTcpRelay(TestSshServer.HOST, server.port).use { tcpRelay ->
                File(server.commandHome, "snapshot.json").writeText(ONE_PANE_SNAPSHOT_JSON)
                server.installHerdr(fakeRawHerdrScript())
                val installId = "install-t12-bg-${variant.name.lowercase()}"
                val foreground = MutableForegroundState(true)
                val udpRelays = CopyOnWriteArrayList<LocalUdpRelay>()
                val h = createHarness(
                    server = server,
                    installId = installId,
                    knownHostPort = tcpRelay.port,
                    foregroundState = foreground,
                    portFactory = { host, port, binder ->
                        val relay = LocalUdpRelay(host, port)
                        udpRelays += relay
                        JvmDatagramPort(host = TestSshServer.HOST, port = relay.clientPort, socketBinder = binder)
                    },
                )
                val machine = server.machine(
                    id = "mosh-t12-bg-${variant.name.lowercase()}",
                    username = TestSshServer.KEY_USER,
                    authMethod = server.keyAuthMethod,
                    transportMode = TransportMode.AutoPreferMosh,
                ).copy(port = tcpRelay.port)
                try {
                    h.transport.setShownMachine(machine.id)
                    assertTrue(h.transport.connect(machine), h.debugDump())
                    awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")
                    val initialSessions = server.openedSessions

                    // 1. Surface lease is off. Make IP change.
                    foreground.inForeground = false
                    h.transport.setSurfaceLease(machine.id, active = false)
                    delay(150.milliseconds)

                    when (variant) {
                        IpChangeVariant.Reset -> tcpRelay.resetActiveConnections()
                        IpChangeVariant.SilentDrop -> tcpRelay.silentDropActiveConnections()
                    }
                    udpRelays.forEach { it.changeSourcePort() }
                    h.transport.onNetworkAvailable(machine.id, NetworkBinding("net-bg-${variant.name}"))

                    // 2. For 10 s, do no SSH-only operation. Session count does not change; supervisor makes no attempt.
                    delay(10.seconds)
                    assertEquals(
                        initialSessions,
                        server.openedSessions,
                        "Zero new SSH sessions may open in the background during 10 s ($variant)",
                    )
                    assertFalse(
                        h.backend.client.reconnectState(machine.id) is SessionSupervisor.State.Reconnecting,
                        "Supervisor must make no reconnect attempt in background ($variant)",
                    )

                    // 3. Set lease on -> Mosh paints after unpark, D4 does not act, and session count increases by 1.
                    foreground.inForeground = true
                    h.transport.setSurfaceLease(machine.id, active = true)

                    val marker = "bg_resume_${variant.name.lowercase()}"
                    assertTrue(
                        h.transport.sendPaneInput(machine.id, "w1:p1", ClientPaneInputEvent.TextCommit(marker)),
                    )
                    assertTrue(
                        h.transport.sendPaneInput(
                            machine.id,
                            "w1:p1",
                            ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Enter)),
                        ),
                    )
                    awaitFrameContains(h.surfaceBus, machine.id, "ECHO:term-1:$marker")

                    withTimeout(10.seconds) {
                        while (server.openedSessions < initialSessions + 1) delay(50.milliseconds)
                    }
                    awaitCondition(10.seconds) {
                        h.stateManager.moshMachineStates.value[machine.id]?.controlLane == MoshControlLaneState.Open
                    }
                    assertIs<ActiveBackbone.MoshUdp>(
                        h.stateManager.activeTransportBackbone.value[machine.id],
                        "D4 must not act after unpark reply ($variant)",
                    )
                    delay(400.milliseconds)
                    assertEquals(
                        initialSessions + 1,
                        server.openedSessions,
                        "Foreground return must open exactly one new SSH session ($variant)",
                    )
                } finally {
                    h.transport.disconnect(machine.id)
                    udpRelays.forEach { it.close() }
                    stopAllFromPidFile(server.commandHome, installId, machine.id)
                }
            }
        }
    }

    /**
     * Test 13: Cause classes and control-lane login:
     * - `TimeBound` key + closed SSH session:
     *   - In background: no prompt shows, and Mosh session continues.
     *   - In foreground: control-lane login asks for prompt, and `negotiateBackbone` does not run again.
     *   - A declined prompt gives `NeedsLogin` and does NOT come back at the next arrow key (arrow key goes over
     *     Mosh in CSI form!).
     *   - Tapping the mark and confirming restores `Live` without running `negotiateBackbone`.
     * - A changed host key gives `Stopped` (`HostKeyPrompt.Changed`, `NeedsUserCause.HostKeyChanged`, Mosh stays open,
     *   foreground move starts no attempt).
     * - No stored password gives `NeedsLogin` (Mosh stays open).
     */
    @Test
    fun test13_causeClassesTimeBoundKeyDeclinedArrowChangedHostKeyAndMissingPassword(): Unit = runBlocking {
        requireMoshServer()

        // Part A & B: TimeBound key + changed host key.
        val keyManager = AndroidKeystoreKeyManager(
            allowSoftwareKeys = true,
            keyUserAuthReader = { KeyUserAuth.TimeBound },
        )
        TestSshServer(keyManager = keyManager).start().use { server ->
            File(server.commandHome, "snapshot.json").writeText(ONE_PANE_SNAPSHOT_JSON)
            server.installHerdr(fakeRawHerdrScript())
            val installId = "install-t13-key"
            val foreground = MutableForegroundState(true)
            val promptOutcome = AtomicReference<UserAuthOutcome>(UserAuthOutcome.Confirmed)
            val promptCount = AtomicInteger(0)
            val h = createHarness(
                server = server,
                installId = installId,
                foregroundState = foreground,
                lossHoldDelay = 300.milliseconds,
            )
            val uiJob = launch(start = CoroutineStart.UNDISPATCHED) {
                h.stateManager.hostUserAuthPrompts {
                    promptCount.incrementAndGet()
                    promptOutcome.get()
                }
            }
            val machine = server.machine(
                id = "mosh-t13-key",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod.copy(requireBiometric = true),
                transportMode = TransportMode.AutoPreferMosh,
            )
            try {
                h.transport.setShownMachine(machine.id)
                assertTrue(h.transport.connect(machine), h.debugDump())
                awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")
                assertEquals(1, h.negotiateBackboneCount.get())
                assertEquals(1, promptCount.get())
                val moshPid = h.moshEngine.activeServerProcesses(machine.id).single().pid
                val inputLog = File(server.commandHome, "mosh-input-term-1.log")

                // 1. Background + closed SSH session -> trigger SSH operation -> NO prompt shows, Mosh continues.
                foreground.inForeground = false
                h.transport.setSurfaceLease(machine.id, active = false)
                server.closeSessions()
                awaitCondition(10.seconds) {
                    h.backend.client.reconnectState(machine.id) == SessionSupervisor.State.Dormant
                }
                // Trigger an SSH-only RPC in background: reconnectControlLane must show no prompt -> NeedsLogin.
                h.transport.sendEndpointCommand(machine.id, "workspace.list", "{}")
                awaitCondition(10.seconds) {
                    h.stateManager.moshMachineStates.value[machine.id]?.controlLane == MoshControlLaneState.NeedsLogin
                }
                assertEquals(1, promptCount.get(), "No user-auth prompt may show in the background")
                assertTrue(h.moshEngine.isPaneSessionActive(machine.id, "w1:p1"), "Mosh session must stay open")

                // 2. Foreground -> control-lane login asks for prompt; user declines -> NeedsLogin; no negotiateBackbone.
                promptOutcome.set(UserAuthOutcome.Cancelled)
                foreground.inForeground = true
                h.transport.setSurfaceLease(machine.id, active = true)
                awaitCondition(10.seconds) { promptCount.get() == 2 }
                awaitCondition(10.seconds) {
                    h.stateManager.moshMachineStates.value[machine.id]?.controlLane == MoshControlLaneState.NeedsLogin
                }
                assertEquals(1, h.negotiateBackboneCount.get(), "negotiateBackbone must not run again")
                assertEquals(listOf(moshPid), h.moshEngine.activeServerProcesses(machine.id).map { it.pid })

                // 3. Arrow key (SSH-class key) while NeedsLogin: goes over Mosh as CSI A, declined prompt does NOT return!
                val logMark = if (inputLog.isFile) inputLog.readText().length else 0
                assertTrue(
                    h.transport.sendPaneInput(
                        machine.id,
                        "w1:p1",
                        ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Up)),
                    ),
                )
                awaitFileSuffixContains(inputLog, logMark, "1b5b41")
                // Clear the fake shell buffer so CSI A does not prefix later echo lines.
                assertTrue(
                    h.transport.sendPaneInput(
                        machine.id,
                        "w1:p1",
                        ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Enter)),
                    ),
                )
                delay(200.milliseconds)
                assertEquals(2, promptCount.get(), "Declined prompt must not come back on an arrow key")
                assertEquals(
                    MoshControlLaneState.NeedsLogin,
                    h.stateManager.moshMachineStates.value[machine.id]?.controlLane,
                )

                // 4. Tap control-lane mark and confirm -> control lane returns to Open; negotiateBackbone STILL 1!
                promptOutcome.set(UserAuthOutcome.Confirmed)
                h.transport.handleRequest(SshRequest.TriggerNetworkRoam(machine.id))
                awaitCondition(10.seconds) {
                    h.stateManager.moshMachineStates.value[machine.id]?.controlLane == MoshControlLaneState.Open
                }
                assertEquals(3, promptCount.get())
                assertEquals(1, h.negotiateBackboneCount.get(), "Control-lane login must not run negotiateBackbone")
                assertEquals(listOf(moshPid), h.moshEngine.activeServerProcesses(machine.id).map { it.pid })

                // 5. Changed host key -> Stopped (HostKeyPrompt.Changed, NeedsUserCause.HostKeyChanged), Mosh stays open!
                server.hostKey = TestSshServer.newHostKey()
                val sessionsBeforeHostKey = server.openedSessions
                server.closeSessions()
                awaitCondition(10.seconds) {
                    h.stateManager.moshMachineStates.value[machine.id]?.controlLane == MoshControlLaneState.Stopped
                }
                assertIs<HostKeyPrompt.Changed>(h.stateManager.hostKeyPrompts.value[machine.id])
                assertIs<NeedsUserCause.HostKeyChanged>(h.stateManager.needsUser.value[machine.id])
                assertTrue(h.stateManager.isMachineConnected(machine.id), "Mosh machine stays connected on Stopped lane")
                assertTrue(h.moshEngine.isPaneSessionActive(machine.id, "w1:p1"), "Mosh session must stay open")

                // Foreground move must NOT start an attempt in Stopped.
                val promptsAtStop = promptCount.get()
                val sessionsAtStop = server.openedSessions
                assertTrue(sessionsAtStop >= sessionsBeforeHostKey + 1)
                foreground.inForeground = false
                h.transport.setSurfaceLease(machine.id, active = false)
                foreground.inForeground = true
                h.transport.setSurfaceLease(machine.id, active = true)
                delay(400.milliseconds)
                assertEquals(promptsAtStop, promptCount.get(), "Stopped must not prompt on foreground move")
                assertEquals(sessionsAtStop, server.openedSessions, "Stopped must not attempt on foreground move")

                // Mosh input still works even with Stopped control lane.
                assertTrue(h.transport.sendPaneInput(machine.id, "w1:p1", ClientPaneInputEvent.TextCommit("still_alive")))
                assertTrue(
                    h.transport.sendPaneInput(
                        machine.id,
                        "w1:p1",
                        ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Enter)),
                    ),
                )
                awaitFrameContains(h.surfaceBus, machine.id, "ECHO:term-1:still_alive")
            } finally {
                uiJob.cancel()
                h.transport.disconnect(machine.id)
                stopAllFromPidFile(server.commandHome, installId, machine.id)
            }
        }

        // Part C: No stored password gives NeedsLogin, and Mosh session stays open.
        TestSshServer().start().use { server ->
            File(server.commandHome, "snapshot.json").writeText(ONE_PANE_SNAPSHOT_JSON)
            server.installHerdr(fakeRawHerdrScript())
            val installId = "install-t13-nopass"
            val secretStore = InMemorySecretStore().apply {
                put("pw_ref", TestSshServer.PASSWORD.encodeToByteArray())
            }
            val h = createHarness(
                server = server,
                installId = installId,
                secretStore = secretStore,
                lossHoldDelay = 300.milliseconds,
            )
            val machine = server.machine(
                id = "mosh-t13-nopass",
                username = TestSshServer.PASSWORD_USER,
                authMethod = SshAuthMethod.Password(encryptedPasswordRef = SecretRef.format("pw_ref")),
                transportMode = TransportMode.AutoPreferMosh,
            )
            try {
                h.transport.setShownMachine(machine.id)
                assertTrue(h.transport.connect(machine), h.debugDump())
                awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")

                // Remove stored password (no UI hosted) and close SSH -> MissingSecretException -> NeedsLogin.
                secretStore.remove("pw_ref")
                server.closeSessions()
                awaitCondition(10.seconds) {
                    h.stateManager.moshMachineStates.value[machine.id]?.controlLane == MoshControlLaneState.NeedsLogin
                }
                assertTrue(h.moshEngine.isPaneSessionActive(machine.id, "w1:p1"), "Mosh session must stay open")
                assertTrue(h.stateManager.isMachineConnected(machine.id))
            } finally {
                h.transport.disconnect(machine.id)
                stopAllFromPidFile(server.commandHome, installId, machine.id)
            }
        }
    }

    /**
     * Local TCP relay that forwards `127.0.0.1:<port>` to [targetHost]:[targetPort] and supports both IP-change
     * variants: hard reset ([resetActiveConnections]) and silent drop ([silentDropActiveConnections]).
     */
    private class LocalTcpRelay(
        private val targetHost: String,
        private val targetPort: Int,
    ) : Closeable {
        private val serverSocket = ServerSocket(0, 16, InetAddress.getByName(TestSshServer.HOST))
        val port: Int = serverSocket.localPort
        private val closed = AtomicBoolean(false)
        private val activePairs = CopyOnWriteArrayList<RelayPair>()

        private class RelayPair(
            val client: Socket,
            val upstream: Socket,
            val silentDrop: AtomicBoolean = AtomicBoolean(false),
        ) {
            fun resetHard() {
                val _ = runCatching { client.setSoLinger(true, 0) }
                val _ = runCatching { upstream.setSoLinger(true, 0) }
                val _ = runCatching { client.close() }
                val _ = runCatching { upstream.close() }
            }

            fun closeQuietly() {
                val _ = runCatching { client.close() }
                val _ = runCatching { upstream.close() }
            }
        }

        private val acceptThread = Thread(
            {
                while (!closed.get()) {
                    val client = runCatching { serverSocket.accept() }.getOrNull() ?: break
                    val upstream = runCatching { Socket(targetHost, targetPort) }.getOrNull()
                    if (upstream == null) {
                        val _ = runCatching { client.close() }
                        continue
                    }
                    val _ = runCatching {
                        client.tcpNoDelay = true
                        upstream.tcpNoDelay = true
                    }
                    val pair = RelayPair(client, upstream)
                    activePairs += pair
                    startPump(pair, client, upstream)
                    startPump(pair, upstream, client)
                }
            },
            "bison-test-tcp-relay-accept",
        ).apply {
            isDaemon = true
            start()
        }

        private fun startPump(pair: RelayPair, from: Socket, to: Socket) {
            Thread(
                {
                    val buf = ByteArray(8192)
                    try {
                        val input = from.getInputStream()
                        val output = to.getOutputStream()
                        while (!closed.get()) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            if (!pair.silentDrop.get()) {
                                output.write(buf, 0, read)
                                output.flush()
                            }
                        }
                    } catch (_: Exception) {
                        // Socket closed or reset.
                    } finally {
                        if (!pair.silentDrop.get()) {
                            pair.closeQuietly()
                            activePairs.remove(pair)
                        }
                    }
                },
                "bison-test-tcp-relay-pump",
            ).apply {
                isDaemon = true
                start()
            }
        }

        /** Hard-resets all currently open connections while keeping the relay accepting new connections. */
        fun resetActiveConnections() {
            val snapshot = activePairs.toList()
            activePairs.removeAll(snapshot.toSet())
            snapshot.forEach { it.resetHard() }
        }

        /** Keeps all currently open connections open but drops all bytes in both directions without reset. */
        fun silentDropActiveConnections() {
            for (pair in activePairs) {
                pair.silentDrop.set(true)
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            val _ = runCatching { serverSocket.close() }
            activePairs.forEach { it.closeQuietly() }
            activePairs.clear()
            acceptThread.interrupt()
        }
    }

    /**
     * Local UDP relay that forwards datagrams between a Mosh client and a `mosh-server`, and simulates an IP/NAT
     * change by replacing its outbound [DatagramSocket] with a new ephemeral source port ([changeSourcePort]).
     */
    private class LocalUdpRelay(
        targetHost: String,
        private val targetPort: Int,
    ) : Closeable {
        private val targetAddress: InetAddress = InetAddress.getByName(targetHost)
        private val clientFacingSocket = DatagramSocket(0, InetAddress.getByName(TestSshServer.HOST))
        val clientPort: Int = clientFacingSocket.localPort
        private val closed = AtomicBoolean(false)
        private val lastClientEndpoint = AtomicReference<InetSocketAddress?>(null)
        private val outboundSocket = AtomicReference<DatagramSocket>()

        private val clientToServerThread: Thread

        init {
            openNewOutboundSocket()
            clientToServerThread = Thread(
                {
                    val buf = ByteArray(4096)
                    val pkt = DatagramPacket(buf, buf.size)
                    while (!closed.get()) {
                        try {
                            clientFacingSocket.receive(pkt)
                            lastClientEndpoint.set(InetSocketAddress(pkt.address, pkt.port))
                            val out = outboundSocket.get() ?: continue
                            val forwarded = DatagramPacket(buf.copyOf(pkt.length), pkt.length, targetAddress, targetPort)
                            out.send(forwarded)
                        } catch (_: Exception) {
                            if (closed.get()) break
                        }
                    }
                },
                "bison-test-udp-relay-c2s",
            ).apply {
                isDaemon = true
                start()
            }
        }

        /** Moves the server-facing socket to a brand-new ephemeral source port. */
        fun changeSourcePort() {
            if (closed.get()) return
            openNewOutboundSocket()
        }

        private fun openNewOutboundSocket() {
            val next = DatagramSocket(0, InetAddress.getByName(TestSshServer.HOST))
            val prev = outboundSocket.getAndSet(next)
            val _ = runCatching { prev?.close() }
            Thread(
                {
                    val buf = ByteArray(4096)
                    val pkt = DatagramPacket(buf, buf.size)
                    while (!closed.get() && !next.isClosed) {
                        try {
                            next.receive(pkt)
                            val clientEp = lastClientEndpoint.get() ?: continue
                            val back = DatagramPacket(
                                buf.copyOf(pkt.length),
                                pkt.length,
                                clientEp.address,
                                clientEp.port,
                            )
                            clientFacingSocket.send(back)
                        } catch (_: Exception) {
                            break
                        }
                    }
                },
                "bison-test-udp-relay-s2c",
            ).apply {
                isDaemon = true
                start()
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            val _ = runCatching { clientFacingSocket.close() }
            val _ = runCatching { outboundSocket.getAndSet(null)?.close() }
            clientToServerThread.interrupt()
        }
    }

    private class MutableForegroundState(
        @Volatile var inForeground: Boolean,
    ) : ForegroundState {
        override fun isInForeground(): Boolean = inForeground
    }

    private class CountingNegotiateBackend(
        private val delegate: RealSshBackend,
        val negotiateBackboneCount: AtomicInteger,
    ) : SshBackend by delegate {
        override suspend fun negotiateBackbone(machine: HostMachine, route: ResolvedSshRoute): ActiveBackbone? {
            negotiateBackboneCount.incrementAndGet()
            return delegate.negotiateBackbone(machine, route)
        }
    }

    private data class Harness(
        val debugLog: SshDebugLog,
        val stateManager: SshStateManager,
        val surfaceBus: PaneSurfaceBus,
        val moshEngine: MoshUdpEngine,
        val backend: RealSshBackend,
        val transport: SshTransportManager,
        val negotiateBackboneCount: AtomicInteger,
    ) {
        fun debugDump(): String =
            debugLog.entries.value.joinToString("\n") { "[${it.tag}] ${it.message}" }
    }

    private fun createHarness(
        server: TestSshServer,
        installId: String,
        knownHostPort: Int = server.port,
        foregroundState: ForegroundState = ForegroundState.ALWAYS,
        secretStore: SecretStore = InMemorySecretStore(),
        lossHoldDelay: Duration = SessionSupervisor.DEFAULT_LOSS_HOLD_DELAY,
        networkSettleDelay: Duration = SessionSupervisor.DEFAULT_NETWORK_SETTLE_DELAY,
        networkSettleCap: Duration = SessionSupervisor.DEFAULT_NETWORK_SETTLE_CAP,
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
            runBlocking { put(server.knownHost().copy(port = knownHostPort)) }
        }
        val flags = FeatureFlags(moshTransport = true)
        val moshEngine = MoshUdpEngine(
            sshDebugLog = debugLog,
            paneSurfaceBus = surfaceBus,
            sshStateManager = stateManager,
        )
        val realBackend = RealSshBackend(
            sshStateManager = stateManager,
            sshDebugLog = debugLog,
            endpointSnapshotBus = snapshotBus,
            paneSurfaceBus = surfaceBus,
            semanticNotificationBus = notificationBus,
            keystoreKeyManager = server.keyManager,
            knownHostsStore = knownHostsStore,
            secretStore = secretStore,
            localNetworkGuard = permittedLocalNetwork(),
            moshUdpEngine = moshEngine,
            featureFlags = flags,
            moshPortFactory = portFactory,
            moshAttachCheckWindow = 300.milliseconds,
            moshInstallIdProvider = { installId },
            lossHoldDelay = lossHoldDelay,
            networkSettleDelay = networkSettleDelay,
            networkSettleCap = networkSettleCap,
        )
        val negotiateCount = AtomicInteger(0)
        val wrappedBackend = CountingNegotiateBackend(realBackend, negotiateCount)
        val transport = SshTransportManager(
            backend = wrappedBackend,
            moshUdpEngine = moshEngine,
            sshStateManager = stateManager,
            sshDebugLog = debugLog,
            paneSurfaceBus = surfaceBus,
            foregroundState = foregroundState,
            featureFlags = flags,
        )
        return Harness(debugLog, stateManager, surfaceBus, moshEngine, realBackend, transport, negotiateCount)
    }

    private fun nowMs(): Long = System.nanoTime() / 1_000_000L

    private suspend fun awaitCondition(timeout: Duration, predicate: () -> Boolean) {
        withTimeout(timeout) {
            while (!predicate()) delay(30.milliseconds)
        }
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

    private suspend fun awaitFileSuffixContains(file: File, fromOffset: Int, expected: String): String =
        withTimeout(6.seconds) {
            while (true) {
                if (file.isFile) {
                    val content = file.readText()
                    if (content.length >= fromOffset) {
                        val suffix = content.substring(fromOffset)
                        if (suffix.contains(expected)) return@withTimeout suffix
                    }
                }
                delay(30.milliseconds)
            }
            ""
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

    private fun stopAllFromPidFile(home: File, installId: String, machineId: String) {
        val pidFile = pidFileIn(home, installId, machineId)
        if (!pidFile.exists()) return
        val pids = pidFile.readLines().mapNotNull { line -> line.substringAfter('\t', "").trim().toLongOrNull() }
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

        fun fakeRawHerdrScript(): String =
            """
            #!/bin/sh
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
                  stty raw -echo 2>/dev/null || true
                  printf 'READY:%s:%s\r\n' "${'$'}tid" "${'$'}session"
                  prev_ctrl_b=0
                  buf=""
                  while :; do
                    hex=$(dd bs=1 count=1 2>/dev/null | od -An -tx1 | tr -d ' \n')
                    [ -z "${'$'}hex" ] && exit 0
                    printf '%s' "${'$'}hex" >> "${'$'}HOME/mosh-input-${'$'}tid.log"
                    if [ "${'$'}prev_ctrl_b" -eq 1 ]; then
                      if [ "${'$'}hex" = "71" ]; then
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
                      ch=$(printf "\\$(printf '%03o' "0x${'$'}hex")")
                      buf="${'$'}buf${'$'}ch"
                    fi
                  done
                fi
                ;;
            esac
            exit 1
            """.trimIndent() + "\n"
    }
}
