package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.ProxyJumpConfig
import com.toxicbakery.app.bison.mosh.term.MoshScreen
import com.toxicbakery.app.bison.mosh.term.MoshTerminal
import com.toxicbakery.app.bison.protocol.MoshBootstrapConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Unit tests for [MoshBootstrap] script text, banner and error parse rules, pre-flight checks, locale retry,
 * session limits, and soft-wrapped attach error classification.
 */
class MoshBootstrapScriptAndParserTest {

    @Test
    fun startScriptExportsPathQuotesArgumentsAndSetsTimeoutAndLocking() {
        val machine = HostMachine(
            id = "box-1",
            name = "Box One",
            hostname = "192.168.1.50",
            username = "ian",
            moshServerPath = "/opt/my mosh/mosh-server",
            moshUdpPortRange = "60100:60200",
            herdrSessionName = "dev's-session",
        )
        val panes = listOf(
            MoshPaneTarget(paneId = "w1:p1", terminalId = "term-1", columns = 80, rows = 24),
            MoshPaneTarget(paneId = "w1:p2", terminalId = "term 2", columns = 80, rows = 24),
        )

        val script = MoshBootstrap.buildStartScript(
            machine = machine,
            panes = panes,
            installId = "install-abc",
            stopAllExisting = true,
        )

        assertTrue(script.startsWith(RealHerdrSshClient.REMOTE_PATH_EXPORT + "\n"))
        assertTrue(script.contains("'/opt/my mosh/mosh-server' new \$BIND_FLAG -c 256 -l 'LANG=C.UTF-8' -p '60100:60200'"))
        assertTrue(script.contains("MOSH_SERVER_NETWORK_TMOUT=900"))
        assertTrue(script.contains("if [ -n \"\${SSH_CONNECTION:-}\" ]; then"))
        assertTrue(script.contains("BIND_FLAG=\"-s\""))
        assertTrue(script.contains("9>&- 2>&1"))
        assertTrue(script.contains("command -v flock"))
        assertTrue(script.contains("flock -w 30 9"))
        assertTrue(script.contains("acquire_lockdir"))
        assertTrue(script.contains("mv \"\$LOCK_DIR\" \"\$stale_dir\""))
        assertTrue(script.contains("kill -9 \"\$sp_pid\""))
        assertTrue(script.contains("ps -ww -p \"\$sp_pid\" -o args="))
        assertTrue(script.contains("mosh-install-abc-${MoshBootstrap.machineKeyOf("box-1")}.pids"))
        assertFalse(script.contains("--takeover"))

        val expectedGate1 = HerdrCommand.shellQuote(
            "IFS= read -r _ && exec herdr --session 'dev'\\''s-session' terminal attach term-1",
        )
        val expectedGate2 = HerdrCommand.shellQuote(
            "IFS= read -r _ && exec herdr --session 'dev'\\''s-session' terminal attach 'term 2'",
        )
        assertTrue(script.contains("-- sh -c $expectedGate1"))
        assertTrue(script.contains("-- sh -c $expectedGate2"))
    }

    @Test
    fun startScriptFallsBackToDefaultPortRangeAndSupportsIncrementalKeep() {
        val machine = HostMachine(
            id = "box-2",
            name = "Box Two",
            hostname = "10.0.0.2",
            username = "ian",
            moshUdpPortRange = "not-a-range; rm -rf /",
        )
        val pane = MoshPaneTarget(paneId = "w1:p1", terminalId = "term-1", columns = 80, rows = 24)

        val script = MoshBootstrap.buildStartScript(
            machine = machine,
            panes = listOf(pane),
            installId = "unsafe/../id",
            stopAllExisting = false,
            locale = MoshBootstrap.FALLBACK_LOCALE,
        )

        assertTrue(script.contains("-p '60000:61000'"))
        assertTrue(script.contains("-l 'LANG=en_US.UTF-8'"))
        assertTrue(script.contains("match_target=0"))
        assertFalse(script.contains("rm -rf /"))
        assertFalse(script.contains(".."))
    }

    @Test
    fun parserExtractsMultiPaneLaunchesStoppedStaleTerminalsAndServerErrors() {
        val panes = listOf(
            MoshPaneTarget(paneId = "w1:p1", terminalId = "term-1", columns = 80, rows = 24),
            MoshPaneTarget(paneId = "w1:p2", terminalId = "term-2", columns = 80, rows = 24),
            MoshPaneTarget(paneId = "w1:p3", terminalId = "term-3", columns = 80, rows = 24),
            MoshPaneTarget(paneId = "w1:p4", terminalId = "term-4", columns = 80, rows = 24),
        )
        val tag = MoshBootstrapConfig.PANE_TAG_PREFIX
        val output = """
            BISON_STOPPED	term-1	9001
            $tag	w1:p1	MOSH CONNECT 60001 AAAAAAAAAAAAAAAAAAAAAA
            $tag	w1:p1	mosh-server (mosh 1.4.0) [build mosh 1.4.0]
            $tag	w1:p1	[mosh-server detached, pid = 11001]
            $tag	w1:p2	The locale requested by LANG=C.UTF-8 isn't available here.
            $tag	w1:p2	mosh-server needs a UTF-8 native locale to run.
            $tag	w1:p3	MOSH CONNECT 60003 not-a-valid-key
            $tag	w1:p3	[mosh-server detached, pid = 11003]
            $tag	w1:p4	bind: Address already in use
        """.trimIndent()

        val parsed = MoshBootstrap.parseBatchStartOutput(panes, output, MoshBootstrap.DEFAULT_LOCALE)
        assertEquals(setOf("term-1"), parsed.stoppedStaleTerminalIds)

        val p1 = assertIs<MoshPaneStartResult.Launched>(parsed.panes["w1:p1"])
        assertEquals(60001, p1.udpPort)
        assertEquals(11001L, p1.pid)
        assertEquals("term-1", p1.terminalId)

        val p2 = assertIs<MoshPaneStartResult.Failed>(parsed.panes["w1:p2"])
        assertTrue(p2.isLocaleError)

        val p3 = assertIs<MoshPaneStartResult.Failed>(parsed.panes["w1:p3"])
        assertFalse(p3.isLocaleError)
        assertTrue("key" in p3.reason.lowercase())

        val p4 = assertIs<MoshPaneStartResult.Failed>(parsed.panes["w1:p4"])
        assertFalse(p4.isLocaleError)
        assertEquals("bind: Address already in use", p4.reason)
    }

    @Test
    fun preflightChecksBastionUnixOsMoshPathAndHerdrVersion() = runTest {
        val directMachine = HostMachine(
            id = "box",
            name = "box",
            hostname = "192.168.1.42",
            username = "ian",
        )
        val directRoute = ProxyJumpTunnel().resolveRoute(directMachine)

        val bastionMachine = directMachine.copy(
            proxyJump = ProxyJumpConfig(bastionHost = "bastion.example", bastionPort = 22, bastionUser = "jump"),
        )
        val bastionRoute = ProxyJumpTunnel().resolveRoute(bastionMachine)
        var executed = false
        val bastionBootstrap = MoshBootstrap(
            executeScript = { _, _, _ ->
                executed = true
                RealHerdrSshClient.OneShotExecResult("", "", 0)
            },
        )
        val bastionResult = bastionBootstrap.checkHostSupport(bastionMachine, bastionRoute)
        assertFalse(executed)
        assertEquals(
            MoshPreflightResult.Unsupported(MoshBootstrap.BASTION_UNSUPPORTED_REASON),
            bastionResult,
        )

        assertEquals(
            MoshPreflightResult.Unsupported("Mosh terminal attach requires a Unix host"),
            MoshBootstrap.parsePreflightOutput(
                directMachine,
                "BISON_OS\tMINGW64_NT-10.0\nBISON_MOSH\t/usr/bin/mosh-server\nBISON_HERDR\therdr 0.9.5\n",
            ),
        )
        assertEquals(
            MoshPreflightResult.Unsupported("mosh-server was not found on the host"),
            MoshBootstrap.parsePreflightOutput(
                directMachine,
                "BISON_OS\tLinux\nBISON_MOSH\t\nBISON_HERDR\therdr 0.9.5\n",
            ),
        )
        assertEquals(
            MoshPreflightResult.Unsupported("Herdr 0.8.2 is too old for Mosh (needs 0.9.0)"),
            MoshBootstrap.parsePreflightOutput(
                directMachine,
                "BISON_OS\tLinux\nBISON_MOSH\t/usr/bin/mosh-server\nBISON_HERDR\therdr 0.8.2\n",
            ),
        )
        assertEquals(
            MoshPreflightResult.Unsupported("Herdr was not found on the host (needs 0.9.0 or later)"),
            MoshBootstrap.parsePreflightOutput(
                directMachine,
                "BISON_OS\tLinux\nBISON_MOSH\t/usr/bin/mosh-server\nBISON_HERDR\tsh: 1: herdr: not found\n",
            ),
        )
        assertEquals(
            MoshPreflightResult.Ready(HerdrVersion(0, 9, 0), "/usr/bin/mosh-server"),
            MoshBootstrap.parsePreflightOutput(
                directMachine,
                "BISON_OS\tDarwin\nBISON_MOSH\t/usr/bin/mosh-server\nBISON_HERDR\therdr 0.9.0\n",
            ),
        )

        val readyBootstrap = MoshBootstrap(
            executeScript = { _, _, script ->
                assertTrue(script.contains(RealHerdrSshClient.REMOTE_PATH_EXPORT))
                RealHerdrSshClient.OneShotExecResult(
                    stdout = "BISON_OS\tLinux\nBISON_MOSH\t/usr/bin/mosh-server\nBISON_HERDR\therdr 0.9.5\n",
                    stderr = "",
                    exitStatus = 0,
                )
            },
        )
        assertEquals(
            MoshPreflightResult.Ready(HerdrVersion(0, 9, 5), "/usr/bin/mosh-server"),
            readyBootstrap.checkHostSupport(directMachine, directRoute),
        )
    }

    @Test
    fun startServersRetriesWithEnUsUtf8OnLocaleError() = runTest {
        val machine = HostMachine(id = "box", name = "box", hostname = "10.0.0.1", username = "ian")
        val route = ProxyJumpTunnel().resolveRoute(machine)
        val pane = MoshPaneTarget(paneId = "w1:p1", terminalId = "term-1", columns = 80, rows = 24)
        val scripts = mutableListOf<String>()
        val tag = MoshBootstrapConfig.PANE_TAG_PREFIX

        val bootstrap = MoshBootstrap(
            executeScript = { _, _, script ->
                scripts += script
                if (scripts.size == 1) {
                    RealHerdrSshClient.OneShotExecResult(
                        stdout = "BISON_STOPPED\tterm-1\t555\n" +
                            "$tag\tw1:p1\tmosh-server needs a UTF-8 native locale to run.\n",
                        stderr = "",
                        exitStatus = 0,
                    )
                } else {
                    RealHerdrSshClient.OneShotExecResult(
                        stdout = "$tag\tw1:p1\tMOSH CONNECT 60005 AAAAAAAAAAAAAAAAAAAAAA\n" +
                            "$tag\tw1:p1\t[mosh-server detached, pid = 777]\n",
                        stderr = "",
                        exitStatus = 0,
                    )
                }
            },
        )

        val result = bootstrap.startServers(
            machine = machine,
            route = route,
            panes = listOf(pane),
            installId = "inst-1",
            stopAllExisting = true,
        )

        assertEquals(2, scripts.size)
        assertTrue(scripts[0].contains("-l 'LANG=C.UTF-8'"))
        assertTrue(scripts[1].contains("-l 'LANG=en_US.UTF-8'"))
        assertEquals(MoshBootstrap.FALLBACK_LOCALE, result.locale)
        assertEquals(setOf("term-1"), result.stoppedStaleTerminalIds)
        val launched = assertIs<MoshPaneStartResult.Launched>(result.panes["w1:p1"])
        assertEquals(60005, launched.udpPort)
        assertEquals(777L, launched.pid)
    }

    @Test
    fun attachClassifierJoinsSoftWrappedRowsAndMatchesInPriorityOrder() {
        val terminal = MoshTerminal()
        val narrow = MoshScreen.blank(columns = 40, rows = 6)

        // At 40 columns, the text wraps across rows; soft-wrap join puts the full phrase back together.
        val wrappedInUse = terminal.apply(
            narrow,
            "error: terminal attach failed: terminal already has an attached client; retry with --takeover\r\n"
                .encodeToByteArray(),
        )
        assertTrue(wrappedInUse.row(0).wrapped)
        assertEquals(
            MoshBootstrap.AttachCheckOutcome.InUseElsewhere,
            MoshBootstrap.classifyAttachScreen(wrappedInUse, ended = true),
        )
        assertEquals(EndedSessionCause.InUseElsewhere, MoshBootstrap.classifyEndedScreen(wrappedInUse))

        val wrappedReadInProgress = terminal.apply(
            narrow,
            "error: terminal attach failed: pane has a read in progress; retry\r\n".encodeToByteArray(),
        )
        assertEquals(
            MoshBootstrap.AttachCheckOutcome.ReadInProgress,
            MoshBootstrap.classifyAttachScreen(wrappedReadInProgress, ended = true),
        )
        assertEquals(EndedSessionCause.ReadInProgress, MoshBootstrap.classifyEndedScreen(wrappedReadInProgress))

        val wrappedConnectFailed = terminal.apply(
            narrow,
            "error: herdr attach command failed to connect to server\r\n".encodeToByteArray(),
        )
        assertIs<MoshBootstrap.AttachCheckOutcome.Failed>(
            MoshBootstrap.classifyAttachScreen(wrappedConnectFailed, ended = true),
        )
        assertEquals(EndedSessionCause.Failed, MoshBootstrap.classifyEndedScreen(wrappedConnectFailed))

        val cleanScreen = terminal.apply(narrow, "READY:term-1\r\n".encodeToByteArray())
        assertEquals(
            MoshBootstrap.AttachCheckOutcome.Attached,
            MoshBootstrap.classifyAttachScreen(cleanScreen, ended = false),
        )
        assertIs<MoshBootstrap.AttachCheckOutcome.Failed>(
            MoshBootstrap.classifyAttachScreen(cleanScreen, ended = true),
        )
        assertEquals(EndedSessionCause.SessionEnded, MoshBootstrap.classifyEndedScreen(cleanScreen))
    }

    @Test
    fun bootstrapMarksPanesBeyondMaxSessionsAsOverLimit() = runTest {
        val machine = HostMachine(id = "box", name = "box", hostname = "127.0.0.1", username = "ian")
        val route = ProxyJumpTunnel().resolveRoute(machine)
        val panes = (1..10).map { index ->
            MoshPaneTarget(paneId = "w1:p$index", terminalId = "term-$index", columns = 80, rows = 24)
        }
        val startedPanes = mutableListOf<String>()
        val bootstrap = MoshBootstrap(
            executeScript = { _, _, script ->
                // Verify panes 9 and 10 never appear in the start script.
                for (index in 1..10) {
                    if (script.contains("terminal attach term-$index")) startedPanes += "w1:p$index"
                }
                RealHerdrSshClient.OneShotExecResult(stdout = "", stderr = "", exitStatus = 0)
            },
        )

        val result = bootstrap.bootstrapPanes(
            machine = machine,
            route = route,
            peerIp = "127.0.0.1",
            panes = panes,
            installId = "inst-limit",
            stopAllExisting = true,
            scope = backgroundScope,
        )

        assertEquals((1..8).map { "w1:p$it" }, startedPanes)
        assertNull(result.udpBlockedReason)
        assertIs<MoshPaneAttachResult.OverLimit>(result.paneResults["w1:p9"])
        assertIs<MoshPaneAttachResult.OverLimit>(result.paneResults["w1:p10"])
    }
}
