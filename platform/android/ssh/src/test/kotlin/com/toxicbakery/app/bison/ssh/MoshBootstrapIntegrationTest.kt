package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.mosh.ssp.DatagramPort
import com.toxicbakery.app.bison.store.InMemoryStoreIOProvider
import com.toxicbakery.app.bison.store.KnownHostsStore
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.AssumptionViolatedException

/**
 * Integration tests for [MoshBootstrap] and [RealHerdrSshClient] against [TestSshServer], a fake `herdr` installed
 * with [TestSshServer.installHerdr], and a real local `mosh-server`.
 *
 * When `mosh-server` is absent on `PATH`, each test skips. When `BISON_REQUIRE_MOSH=1`, each test fails instead.
 * Every test cleans up all started `mosh-server` processes in a `finally` block.
 */
class MoshBootstrapIntegrationTest {

    @Test
    fun startsTwoPanesVerifiesGateAndDecryptedRepliesAndStopsBothPids() = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            server.installHerdr(FAKE_ATTACH_HERDR_SCRIPT)
            val (client, machine, route) = connectClient(server, sessionName = "work")
            val bootstrap = MoshBootstrap(client = client, attachCheckWindow = 300.milliseconds)
            val installId = "install-two-panes"
            val panes = listOf(
                MoshPaneTarget(paneId = "w1:p1", terminalId = "term-1", columns = 80, rows = 24),
                MoshPaneTarget(paneId = "w1:p2", terminalId = "term-2", columns = 80, rows = 24),
            )
            val pidsToClean = mutableListOf<Long>()
            try {
                assertEquals("127.0.0.1", client.peerIpAddress(machine.id))
                assertTrue(client.refreshSnapshotAndSurface(machine, route))
                val preflight = bootstrap.checkHostSupport(machine, route)
                assertEquals(
                    MoshPreflightResult.Ready(HerdrVersion(0, 9, 5), requireMoshServer()),
                    preflight,
                )

                val result = bootstrap.bootstrapPanes(
                    machine = machine,
                    route = route,
                    peerIp = checkNotNull(client.peerIpAddress(machine.id)),
                    panes = panes,
                    installId = installId,
                    stopAllExisting = true,
                    scope = this,
                )
                assertNull(result.udpBlockedReason)

                val p1 = assertIs<MoshPaneAttachResult.Attached>(result.paneResults["w1:p1"])
                val p2 = assertIs<MoshPaneAttachResult.Attached>(result.paneResults["w1:p2"])
                pidsToClean += listOf(p1.pid, p2.pid)

                awaitScreenContains(p1, "READY:term-1:work")
                awaitScreenContains(p2, "READY:term-2:work")

                p1.connection.sendKeys("alpha\n".encodeToByteArray())
                p2.connection.sendKeys("beta\n".encodeToByteArray())
                awaitScreenContains(p1, "ECHO:term-1:alpha")
                awaitScreenContains(p2, "ECHO:term-2:beta")

                p1.connection.close()
                p2.connection.close()

                val stopped = bootstrap.stopServers(
                    machine = machine,
                    route = route,
                    processes = listOf(
                        MoshServerProcess("term-1", p1.pid),
                        MoshServerProcess("term-2", p2.pid),
                    ),
                    installId = installId,
                )
                assertEquals(setOf("term-1", "term-2"), stopped)
                assertFalse(isProcessAlive(p1.pid), "PID ${p1.pid} must exit after stopServers")
                assertFalse(isProcessAlive(p2.pid), "PID ${p2.pid} must exit after stopServers")

                val pidFile = pidFileIn(server.commandHome, installId, machine.id)
                assertTrue(pidFile.exists())
                assertTrue(pidFile.readText().isBlank())
            } finally {
                forceStopMoshPids(pidsToClean)
                client.disconnect(machine.id)
            }
        }
    }

    @Test
    fun blockedUdpNeverSendsGateKeyAndStopsStartedServers() = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            server.installHerdr(FAKE_ATTACH_HERDR_SCRIPT)
            val (client, machine, route) = connectClient(server)
            val bootstrap = MoshBootstrap(
                client = client,
                connectTimeout = 900.milliseconds,
                attachCheckWindow = 250.milliseconds,
            )
            val installId = "install-blocked-udp"
            val panes = listOf(
                MoshPaneTarget(paneId = "w1:p1", terminalId = "term-block-1", columns = 80, rows = 24),
                MoshPaneTarget(paneId = "w1:p2", terminalId = "term-block-2", columns = 80, rows = 24),
            )
            try {
                val result = bootstrap.bootstrapPanes(
                    machine = machine,
                    route = route,
                    peerIp = checkNotNull(client.peerIpAddress(machine.id)),
                    panes = panes,
                    installId = installId,
                    stopAllExisting = true,
                    scope = this,
                    portFactory = { host, port, _ -> DroppingDatagramPort("$host:$port") },
                )

                val reason = assertNotNull(result.udpBlockedReason)
                assertTrue(reason.contains("127.0.0.1:"), reason)
                assertIs<MoshPaneAttachResult.UdpBlocked>(result.paneResults["w1:p1"])
                assertIs<MoshPaneAttachResult.UdpBlocked>(result.paneResults["w1:p2"])

                // The gate key never went out, so fake herdr never ran terminal attach.
                val attachLog = File(server.commandHome, "attached.log")
                assertFalse(attachLog.exists(), "Gate must prevent terminal attach when UDP is blocked")

                // The stop script cleared the PID file after it stopped both servers.
                val pidFile = pidFileIn(server.commandHome, installId, machine.id)
                assertTrue(pidFile.readText().isBlank())
            } finally {
                stopAllFromPidFile(server.commandHome, installId, machine.id)
                client.disconnect(machine.id)
            }
        }
    }

    @Test
    fun attachCheckClassifiesWrappedInUseReadInProgressRetryAndFailures() = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            server.installHerdr(FAKE_ATTACH_HERDR_SCRIPT)
            File(server.commandHome, "attach-behavior-term-inuse").writeText("in_use\n")
            File(server.commandHome, "attach-behavior-term-read").writeText("read_in_progress_once\n")
            File(server.commandHome, "attach-behavior-term-connfail").writeText("connect_failed\n")
            File(server.commandHome, "attach-behavior-term-exit").writeText("exit_immediately\n")

            val (client, machine, route) = connectClient(server)
            val bootstrap = MoshBootstrap(
                executeScript = { m, r, script -> client.execOneShot(m, r, script) },
                attachCheckWindow = 400.milliseconds,
                readInProgressRetryDelay = 100.milliseconds,
            )
            val installId = "install-attach-errors"
            // 40 columns forces "already has an attached client; retry with --takeover" to soft-wrap across rows.
            val panes = listOf(
                MoshPaneTarget(paneId = "w1:p1", terminalId = "term-inuse", columns = 40, rows = 12),
                MoshPaneTarget(paneId = "w1:p2", terminalId = "term-read", columns = 40, rows = 12),
                MoshPaneTarget(paneId = "w1:p3", terminalId = "term-connfail", columns = 40, rows = 12),
                MoshPaneTarget(paneId = "w1:p4", terminalId = "term-exit", columns = 40, rows = 12),
            )
            val pidsToClean = mutableListOf<Long>()
            try {
                val result = bootstrap.bootstrapPanes(
                    machine = machine,
                    route = route,
                    peerIp = checkNotNull(client.peerIpAddress(machine.id)),
                    panes = panes,
                    installId = installId,
                    stopAllExisting = true,
                    scope = this,
                )
                assertNull(result.udpBlockedReason)

                val inUse = assertIs<MoshPaneAttachResult.InUseElsewhere>(result.paneResults["w1:p1"])
                assertEquals(MoshBootstrap.PANE_IN_USE_REASON, inUse.reason)

                val readRetry = assertIs<MoshPaneAttachResult.Attached>(result.paneResults["w1:p2"])
                pidsToClean += readRetry.pid
                awaitScreenContains(readRetry, "READY:term-read")

                val connFail = assertIs<MoshPaneAttachResult.Failed>(result.paneResults["w1:p3"])
                assertTrue(connFail.reason.contains("failed to connect to server", ignoreCase = true), connFail.reason)

                assertIs<MoshPaneAttachResult.Failed>(result.paneResults["w1:p4"])

                // Without a stopped stale PID, term-inuse must not retry; term-read retried once.
                val attachLines = File(server.commandHome, "attached.log").readLines()
                assertEquals(1, attachLines.count { it == "term-inuse" })
                assertEquals(2, attachLines.count { it == "term-read" })

                readRetry.connection.close()
                bootstrap.stopServers(
                    machine = machine,
                    route = route,
                    processes = listOf(MoshServerProcess("term-read", readRetry.pid)),
                    installId = installId,
                )
                assertFalse(isProcessAlive(readRetry.pid))
            } finally {
                forceStopMoshPids(pidsToClean)
                stopAllFromPidFile(server.commandHome, installId, machine.id)
                client.disconnect(machine.id)
            }
        }
    }

    @Test
    fun staleServerOfThisInstallIsStoppedAndEnablesInUseRetryWhileUnrelatedPidIsSpared() = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            server.installHerdr(FAKE_ATTACH_HERDR_SCRIPT)
            val (client, machine, route) = connectClient(server)
            val bootstrap = MoshBootstrap(
                executeScript = { m, r, script -> client.execOneShot(m, r, script) },
                attachCheckWindow = 350.milliseconds,
                staleAttachRetryDelay = 150.milliseconds,
            )
            val installId = "install-stale"
            val pane = MoshPaneTarget(paneId = "w1:p1", terminalId = "term-stale", columns = 40, rows = 12)
            val pidsToClean = mutableListOf<Long>()
            val decoyProcess = ProcessBuilder("sh", "-c", "echo $$; exec sleep 30").start()
            val decoyPid = decoyProcess.inputStream.bufferedReader().readLine().trim().toLong()
            try {
                // Start an initial mosh-server for term-stale (simulates a stale server from before Doze).
                val firstStart = bootstrap.startServers(
                    machine = machine,
                    route = route,
                    panes = listOf(pane),
                    installId = installId,
                    stopAllExisting = true,
                )
                val staleLaunched = assertIs<MoshPaneStartResult.Launched>(firstStart.panes["w1:p1"])
                pidsToClean += staleLaunched.pid
                assertTrue(isProcessAlive(staleLaunched.pid))

                // First attach reports "already has an attached client", second succeeds.
                File(server.commandHome, "attach-behavior-term-stale").writeText("in_use_once\n")

                val result = bootstrap.bootstrapPanes(
                    machine = machine,
                    route = route,
                    peerIp = checkNotNull(client.peerIpAddress(machine.id)),
                    panes = listOf(pane),
                    installId = installId,
                    stopAllExisting = false,
                    scope = this,
                )

                // The stale PID of this install must be dead, and the step-4 retry must succeed.
                assertFalse(isProcessAlive(staleLaunched.pid), "Stale PID ${staleLaunched.pid} must be killed")
                val attached = assertIs<MoshPaneAttachResult.Attached>(result.paneResults["w1:p1"])
                pidsToClean += attached.pid
                awaitScreenContains(attached, "READY:term-stale")

                val attachLines = File(server.commandHome, "attached.log").readLines()
                assertEquals(2, attachLines.count { it == "term-stale" })

                attached.connection.close()
                bootstrap.stopServers(
                    machine = machine,
                    route = route,
                    processes = listOf(MoshServerProcess("term-stale", attached.pid)),
                    installId = installId,
                )
                assertFalse(isProcessAlive(attached.pid))

                // Put an unrelated live PID into the PID file; ps check must refuse to kill it.
                val stoppedDecoy = bootstrap.stopServers(
                    machine = machine,
                    route = route,
                    processes = listOf(MoshServerProcess("term-decoy", decoyPid)),
                    installId = installId,
                )
                assertTrue(stoppedDecoy.isEmpty())
                assertTrue(decoyProcess.isAlive, "ps check must not kill an unrelated PID")
            } finally {
                decoyProcess.destroyForcibly()
                decoyProcess.waitFor(5, TimeUnit.SECONDS)
                forceStopMoshPids(pidsToClean)
                stopAllFromPidFile(server.commandHome, installId, machine.id)
                client.disconnect(machine.id)
            }
        }
    }

    @Test
    fun concurrentStartScriptsKeepBothPidsUnderFlockAndLockDirAndBreakStaleLockDir() = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            server.installHerdr(FAKE_ATTACH_HERDR_SCRIPT)
            val (client, machine, route) = connectClient(server)
            val pidsToClean = mutableListOf<Long>()
            try {
                for (strategy in listOf(MoshPidLockStrategy.Auto, MoshPidLockStrategy.LockDir)) {
                    val installId = "install-concurrent-${strategy.name.lowercase()}"
                    val bootstrap = MoshBootstrap(client = client, lockStrategy = strategy)
                    val paneA = MoshPaneTarget(paneId = "w1:p1", terminalId = "term-a", columns = 80, rows = 24)
                    val paneB = MoshPaneTarget(paneId = "w1:p2", terminalId = "term-b", columns = 80, rows = 24)

                    val jobA = async {
                        bootstrap.startServers(machine, route, listOf(paneA), installId, stopAllExisting = false)
                    }
                    val jobB = async {
                        bootstrap.startServers(machine, route, listOf(paneB), installId, stopAllExisting = false)
                    }
                    val resultA = jobA.await()
                    val resultB = jobB.await()

                    val launchedA = assertIs<MoshPaneStartResult.Launched>(resultA.panes["w1:p1"])
                    val launchedB = assertIs<MoshPaneStartResult.Launched>(resultB.panes["w1:p2"])
                    pidsToClean += listOf(launchedA.pid, launchedB.pid)

                    val pidFile = pidFileIn(server.commandHome, installId, machine.id)
                    val lines = pidFile.readLines().filter { it.isNotBlank() }.toSet()
                    assertEquals(
                        setOf("term-a\t${launchedA.pid}", "term-b\t${launchedB.pid}"),
                        lines,
                        "Both PIDs must persist in the PID file under $strategy",
                    )

                    val stopped = bootstrap.stopServers(
                        machine = machine,
                        route = route,
                        processes = emptyList(),
                        installId = installId,
                        stopAll = true,
                    )
                    assertEquals(setOf("term-a", "term-b"), stopped)
                    assertFalse(isProcessAlive(launchedA.pid))
                    assertFalse(isProcessAlive(launchedB.pid))
                }

                // Stale lock directory (dead PID and old timestamp) must be broken atomically.
                val staleInstallId = "install-stale-lockdir"
                val pidFile = pidFileIn(server.commandHome, staleInstallId, machine.id)
                val lockDir = File("${pidFile.absolutePath}.lockdir").apply { mkdirs() }
                File(lockDir, "pid").writeText("99999999\n")
                File(lockDir, "ts").writeText("1\n")

                val lockDirBootstrap = MoshBootstrap(client = client, lockStrategy = MoshPidLockStrategy.LockDir)
                val pane = MoshPaneTarget(paneId = "w1:p1", terminalId = "term-lock", columns = 80, rows = 24)
                val started = lockDirBootstrap.startServers(machine, route, listOf(pane), staleInstallId, stopAllExisting = true)
                val launched = assertIs<MoshPaneStartResult.Launched>(started.panes["w1:p1"])
                pidsToClean += launched.pid
                assertFalse(lockDir.exists(), "Lock directory must be removed after script exit")

                lockDirBootstrap.stopServers(
                    machine = machine,
                    route = route,
                    processes = listOf(MoshServerProcess("term-lock", launched.pid)),
                    installId = staleInstallId,
                )
                assertFalse(isProcessAlive(launched.pid))
            } finally {
                forceStopMoshPids(pidsToClean)
                client.disconnect(machine.id)
            }
        }
    }

    @Test
    fun snapshotParsesTerminalIdAndBastionHasNoDirectPeerIp() = runBlocking {
        TestSshServer().start().use { target ->
            TestSshServer(keyManager = target.keyManager, allowTcpForwarding = true, name = "bastion").start().use { bastion ->
                target.installHerdr(FAKE_ATTACH_HERDR_SCRIPT)
                val snapshotBus = EndpointSnapshotBus()
                val (directClient, directMachine, directRoute) = connectClient(target, snapshotBus = snapshotBus)
                try {
                    assertEquals("127.0.0.1", directClient.peerIpAddress(directMachine.id))
                    assertTrue(directClient.refreshSnapshotAndSurface(directMachine, directRoute))
                    val snapshot = assertNotNull(snapshotBus.snapshotFor(directMachine.id))
                    assertEquals("term-1", snapshot.panes.first().terminalId)
                } finally {
                    directClient.disconnect(directMachine.id)
                }

                val bastionKnownHosts = KnownHostsStore(InMemoryStoreIOProvider()).apply {
                    awaitLoaded()
                    put(target.knownHost())
                    put(bastion.knownHost())
                }
                val bastionClient = RealHerdrSshClient(
                    localNetworkGuard = permittedLocalNetwork(),
                    sshDebugLog = SshDebugLog(),
                    endpointSnapshotBus = EndpointSnapshotBus(),
                    paneSurfaceBus = PaneSurfaceBus(),
                    semanticNotificationBus = SemanticNotificationBus(),
                    knownHostsStore = bastionKnownHosts,
                    keystoreKeyManagerProvider = { target.keyManager },
                    secretStore = InMemorySecretStore(),
                )
                val viaBastionMachine = target.machine(
                    id = "via-bastion",
                    username = TestSshServer.KEY_USER,
                    authMethod = target.keyAuthMethod,
                ).copy(
                    proxyJump = com.toxicbakery.app.bison.model.ProxyJumpConfig(
                        bastionHost = TestSshServer.HOST,
                        bastionPort = bastion.port,
                        bastionUser = TestSshServer.KEY_USER,
                    ),
                )
                val viaBastionRoute = ProxyJumpTunnel().resolveRoute(viaBastionMachine)
                try {
                    assertTrue(bastionClient.connectAndVerify(viaBastionMachine, viaBastionRoute).isSuccess)
                    assertNull(bastionClient.peerIpAddress(viaBastionMachine.id))
                } finally {
                    bastionClient.disconnect(viaBastionMachine.id)
                }
            }
        }
    }

    private suspend fun connectClient(
        server: TestSshServer,
        sessionName: String? = null,
        snapshotBus: EndpointSnapshotBus = EndpointSnapshotBus(),
    ): Triple<RealHerdrSshClient, HostMachine, ResolvedSshRoute> {
        val knownHosts = KnownHostsStore(InMemoryStoreIOProvider()).apply {
            awaitLoaded()
            put(server.knownHost())
        }
        val client = RealHerdrSshClient(
            localNetworkGuard = permittedLocalNetwork(),
            sshDebugLog = SshDebugLog(),
            endpointSnapshotBus = snapshotBus,
            paneSurfaceBus = PaneSurfaceBus(),
            semanticNotificationBus = SemanticNotificationBus(),
            knownHostsStore = knownHosts,
            keystoreKeyManagerProvider = { server.keyManager },
            secretStore = InMemorySecretStore(),
        )
        val machine = server.machine(
            id = "mosh-test-box",
            username = TestSshServer.KEY_USER,
            authMethod = server.keyAuthMethod,
        ).copy(herdrSessionName = sessionName)
        val route = ProxyJumpTunnel().resolveRoute(machine)
        val connected = client.connectAndVerify(machine, route)
        assertTrue(connected.isSuccess, "SSH connect failed: ${connected.exceptionOrNull()}")
        return Triple(client, machine, route)
    }

    private suspend fun awaitScreenContains(attached: MoshPaneAttachResult.Attached, expected: String) {
        withTimeout(5.seconds) {
            attached.connection.hostState.first { screen -> expected in screen.text() }
        }
    }

    private fun pidFileIn(home: File, installId: String, machineId: String): File =
        File(home, ".cache/bison-herdr/mosh-${MoshBootstrap.sanitizeInstallId(installId)}-${MoshBootstrap.machineKeyOf(machineId)}.pids")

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

        /**
         * Fake `herdr` 0.9.5 for Mosh bootstrap integration tests.
         * Supports `--session <name>`, `--version`, `api snapshot`, `remote-api-bridge`, and `terminal attach <tid>`.
         */
        val FAKE_ATTACH_HERDR_SCRIPT: String =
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
                  printf '%s\n' '{"id":"snap","result":{"type":"session_snapshot","snapshot":{"focused_workspace_id":"w1","focused_tab_id":"w1:t1","focused_pane_id":"w1:p1","workspaces":[{"workspace_id":"w1","active_tab_id":"w1:t1","label":"main","focused":true}],"tabs":[{"tab_id":"w1:t1","workspace_id":"w1","number":1,"label":"1","focused":true}],"panes":[{"pane_id":"w1:p1","workspace_id":"w1","tab_id":"w1:t1","terminal_id":"term-1","focused":true},{"pane_id":"w1:p2","workspace_id":"w1","tab_id":"w1:t1","terminal_id":"term-2","focused":false}],"agents":[],"layouts":[{"workspace_id":"w1","tab_id":"w1:t1","zoomed":false,"panes":[{"pane_id":"w1:p1","rect":{"x":0,"y":0,"width":40,"height":24},"focused":true},{"pane_id":"w1:p2","rect":{"x":40,"y":0,"width":40,"height":24},"focused":false}],"splits":[]}]}}}'
                  exit 0
                fi
                ;;
              remote-api-bridge)
                IFS= read -r request
                printf '{"id":"1","result":{"type":"pane_read","read":{"pane_id":"w1:p1","text":"$ "}}}\n'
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
                    in_use_once)
                      if [ "${'$'}count" -eq 1 ]; then
                        printf 'error: terminal attach failed: terminal already has an attached client; retry with --takeover\r\n'
                        exit 1
                      fi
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
                    exit_immediately)
                      exit 0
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
