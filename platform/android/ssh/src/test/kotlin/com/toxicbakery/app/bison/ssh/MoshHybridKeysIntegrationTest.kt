package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.FeatureFlags
import com.toxicbakery.app.bison.model.TransportMode
import com.toxicbakery.app.bison.mosh.input.OrderedInputQueue
import com.toxicbakery.app.bison.mosh.input.SshLaneState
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.AssumptionViolatedException

/**
 * Integration tests 15, 16, and 17 of decision 7, plus single-shot blocked-worker and scroll-wheel integration tests,
 * against [TestSshServer], a fake `herdr`, and a real local `mosh-server`.
 */
class MoshHybridKeysIntegrationTest {

    /**
     * Test 15:
     * - With the lease off, a notification Enter reaches the pane within 3 s through a wake of the parked session.
     * - An inline reply arrives as a paste and then Enter.
     * - With no network, the wake waits for `onAvailable` within the limit and delivers once the network returns.
     * - With no acknowledgment within the wake limit, the input is `NotConfirmed`, the notification returns
     *   [NotificationInputResult.OpenAppToAnswer] ("Open the app to answer"), and the session is never unparked.
     * - At the next SSH contact, the engine stops the poisoned session by PID and starts a fresh one, and the old
     *   input never arrives.
     * - When a pane has no Mosh session and the SSH control lane needs login in the background, a notification action
     *   returns [NotificationInputResult.OpenAppToAnswer] and sends nothing.
     */
    @Test
    fun test15_parkedNotificationEnterInlineReplyOfflineWaitAndR10Limit(): Unit = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            File(server.commandHome, "snapshot.json").writeText(ONE_PANE_SNAPSHOT_JSON)
            server.installHerdr(fakeRawHerdrScript())
            val installId = "install-test15"
            val dropUdp = AtomicBoolean(false)
            val foreground = MutableForegroundState(true)
            val h = createHarness(
                server = server,
                installId = installId,
                foregroundState = foreground,
                wakeTimeout = 2.seconds,
                portFactory = { host, port, binder ->
                    ControllableDatagramPort(
                        delegate = JvmDatagramPort(host = host, port = port, socketBinder = binder),
                        dropFlag = dropUdp,
                    )
                },
            )
            val machine = server.machine(
                id = "mosh-test-15",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod,
                transportMode = TransportMode.AutoPreferMosh,
            )
            try {
                h.transport.setShownMachine(machine.id)
                assertTrue(h.transport.connect(machine), h.debugDump())
                awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")

                val paneInputLog = File(server.commandHome, "mosh-input-term-1.log")

                // Park the session (lease off).
                foreground.inForeground = false
                h.transport.setSurfaceLease(machine.id, active = false)
                delay(150.milliseconds)

                // 1. Notification Enter arrives within 3 s via parked wake.
                val startMs = System.nanoTime() / 1_000_000L
                val enterRes = h.transport.performNotificationKey(machine.id, "w1:p1", ClientKeyCode.Enter)
                val enterElapsedMs = (System.nanoTime() / 1_000_000L) - startMs
                assertEquals(NotificationInputResult.Sent, enterRes)
                assertTrue(enterElapsedMs < 3_000L, "Notification Enter must complete within 3 s (took $enterElapsedMs ms)")
                awaitFileContains(paneInputLog, "0d")

                // 2. Notification inline reply arrives as bracketed paste and then Enter (\r).
                val markBeforeReply = if (paneInputLog.isFile) paneInputLog.readText().length else 0
                val replyRes = h.transport.performNotificationReply(machine.id, "w1:p1", "ship it")
                assertEquals(NotificationInputResult.Sent, replyRes)
                val afterReply = awaitFileSuffixContains(paneInputLog, markBeforeReply, "1b5b3230317e")
                assertTrue(afterReply.contains("1b5b3230307e"), "Inline reply must arrive as bracketed paste start")
                assertTrue(afterReply.contains("1b5b3230317e"), "Inline reply must contain bracketed paste end")
                val endIdx = afterReply.indexOf("1b5b3230317e")
                assertTrue(
                    afterReply.indexOf("0d", startIndex = endIdx + 12) >= 0,
                    "Inline reply Enter must arrive after bracketed paste end: $afterReply",
                )

                // 3. With no network, wake waits for onAvailable within the limit and succeeds when network returns.
                h.moshEngine.onNetworkLost()
                val markBeforeOffline = paneInputLog.readText().length
                val deferredApprove = async {
                    h.transport.performNotificationKey(machine.id, "w1:p1", ClientKeyCode.Escape)
                }
                delay(350.milliseconds)
                assertFalse(deferredApprove.isCompleted, "Wake must wait while no network is available")
                h.moshEngine.updateNetworkBinding(NetworkBinding("net-returned"))
                assertEquals(NotificationInputResult.Sent, deferredApprove.await())
                awaitFileSuffixContains(paneInputLog, markBeforeOffline, "1b")

                // 4. With no acknowledgment within wakeTimeout -> NotConfirmed, OpenAppToAnswer, R10 poison.
                val poisonedPid = h.moshEngine.activeServerProcesses(machine.id).single().pid
                val markBeforeDropped = paneInputLog.readText().length
                dropUdp.set(true)
                val failedReply = h.transport.performNotificationReply(machine.id, "w1:p1", "NEVER_DELIVER_R10")
                assertEquals(NotificationInputResult.OpenAppToAnswer, failedReply)
                assertTrue(h.moshEngine.isPanePoisonedByR10(machine.id, "w1:p1"))
                val paneMark = assertNotNull(
                    h.stateManager.moshMachineStates.value[machine.id]?.paneStates?.get("w1:p1"),
                )
                assertEquals(MoshPaneStatusMark.NotConfirmed, paneMark.mark)
                assertTrue(paneMark.unconfirmedCount >= 1)

                // 5. Return to foreground with UDP restored -> poisoned session is NEVER unparked; at SSH Live contact,
                // engine stops poisoned PID and starts a fresh session, and "NEVER_DELIVER_R10" never arrives.
                dropUdp.set(false)
                foreground.inForeground = true
                h.transport.setSurfaceLease(machine.id, active = true)

                val freshPid = withTimeout(10.seconds) {
                    while (true) {
                        val pid = h.moshEngine.activeServerProcesses(machine.id).firstOrNull()?.pid
                        if (pid != null && pid != poisonedPid) return@withTimeout pid
                        delay(50.milliseconds)
                    }
                    0L
                }
                assertFalse(isProcessAlive(poisonedPid), "Poisoned PID $poisonedPid must be stopped by PID")
                assertTrue(isProcessAlive(freshPid))
                delay(400.milliseconds)
                val postRecoveryHex = paneInputLog.readText().substring(markBeforeDropped)
                assertFalse(
                    postRecoveryHex.contains(toHex("NEVER_DELIVER_R10")),
                    "Timed-out wake input must never arrive after recovery: $postRecoveryHex",
                )

                // 6. Background notification to a pane without a Mosh session when SSH lane is NeedsLogin -> OpenAppToAnswer.
                foreground.inForeground = false
                h.transport.setSurfaceLease(machine.id, active = false)
                h.moshEngine.onControlLaneOffline(machine.id, MoshControlLaneState.NeedsLogin)
                val sshLogBefore = File(server.commandHome, "ssh-bridge.log").takeIf { it.isFile }?.readText().orEmpty()
                val sshNeedsLoginResult = h.transport.performNotificationKey(machine.id, "w1:p99", ClientKeyCode.Enter)
                assertEquals(NotificationInputResult.OpenAppToAnswer, sshNeedsLoginResult)
                val sshLogAfter = File(server.commandHome, "ssh-bridge.log").takeIf { it.isFile }?.readText().orEmpty()
                assertEquals(sshLogBefore, sshLogAfter, "No SSH command may go out when background lane needs login")
            } finally {
                dropUdp.set(false)
                h.transport.disconnect(machine.id)
                stopAllFromPidFile(server.commandHome, installId, machine.id)
            }
        }
    }

    /**
     * Test 16:
     * - Input while a session starts again, and before the attach check passes, arrives in order after the attach.
     * - When the pane falls back to `pane.read`, held input arrives over SSH in order on the single-shot path.
     * - At a D4 switch, queued keys that never went to Mosh arrive over SSH in order on the single-shot path.
     */
    @Test
    fun test16_inputDuringRestartBeforeAttachFallbackAndD4ArrivesInOrder(): Unit = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            File(server.commandHome, "snapshot.json").writeText(ONE_PANE_SNAPSHOT_JSON)
            server.installHerdr(fakeRawHerdrScript())
            val installId = "install-test16"
            val dropUdp = AtomicBoolean(false)
            val h = createHarness(
                server = server,
                installId = installId,
                d4Window = 1_500.milliseconds,
                restartBackoffDelays = listOf(400.milliseconds, 400.milliseconds, 800.milliseconds),
                portFactory = { host, port, binder ->
                    ControllableDatagramPort(
                        delegate = JvmDatagramPort(host = host, port = port, socketBinder = binder),
                        dropFlag = dropUdp,
                    )
                },
            )
            val machine = server.machine(
                id = "mosh-test-16",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod,
                transportMode = TransportMode.AutoPreferMosh,
            )
            try {
                h.transport.setShownMachine(machine.id)
                assertTrue(h.transport.connect(machine), h.debugDump())
                awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")

                val moshLog = File(server.commandHome, "mosh-input-term-1.log")
                val sshLog = File(server.commandHome, "ssh-bridge.log")

                // Part A: End session -> while session restarts (before attach check passes), queue "one", "two", Enter.
                val firstPid = h.moshEngine.activeServerProcesses(machine.id).single().pid
                assertTrue(h.transport.sendPaneInput(machine.id, "w1:p1", ClientPaneInputEvent.TextCommit("exit")))
                assertTrue(
                    h.transport.sendPaneInput(
                        machine.id,
                        "w1:p1",
                        ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Enter)),
                    ),
                )
                withTimeout(5.seconds) {
                    while (h.moshEngine.isPaneSessionActive(machine.id, "w1:p1")) delay(25.milliseconds)
                }
                val markBeforeRestartInput = if (moshLog.isFile) moshLog.readText().length else 0
                assertTrue(h.transport.sendPaneInput(machine.id, "w1:p1", ClientPaneInputEvent.TextCommit("first_")))
                assertTrue(h.transport.sendPaneInput(machine.id, "w1:p1", ClientPaneInputEvent.TextCommit("second")))
                assertTrue(
                    h.transport.sendPaneInput(
                        machine.id,
                        "w1:p1",
                        ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Enter)),
                    ),
                )

                val secondPid = withTimeout(10.seconds) {
                    while (true) {
                        val pid = h.moshEngine.activeServerProcesses(machine.id).firstOrNull()?.pid
                        if (pid != null && pid != firstPid) return@withTimeout pid
                        delay(50.milliseconds)
                    }
                    0L
                }
                assertTrue(isProcessAlive(secondPid))
                val afterRestart = awaitFileSuffixContains(moshLog, markBeforeRestartInput, toHex("first_second"))
                assertTrue(afterRestart.contains(toHex("first_second")), "Held input must arrive in order after attach")

                // Part B: At a D4 switch, queued keys that never went to Mosh (held behind a composer Enter) arrive
                // over SSH in order on the single-shot path.
                val sshMarkBeforeD4 = if (sshLog.isFile) sshLog.readText().length else 0
                dropUdp.set(true)
                // Enqueue a composer submit (paste goes to Mosh unacked, Enter waits) followed by keys "d4_a", "d4_b".
                assertTrue(h.transport.submitAgentPrompt(machine.id, "w1:p1", null, "blocked prompt"))
                delay(100.milliseconds)
                assertTrue(h.transport.sendPaneInput(machine.id, "w1:p1", ClientPaneInputEvent.TextCommit("d4_a")))
                assertTrue(h.transport.sendPaneInput(machine.id, "w1:p1", ClientPaneInputEvent.TextCommit("d4_b")))

                h.transport.onNetworkAvailable(machine.id, NetworkBinding("net-d4-test16"))
                withTimeout(12.seconds) {
                    while (h.stateManager.activeTransportBackbone.value[machine.id] !is ActiveBackbone.SshEndpoint) {
                        delay(50.milliseconds)
                    }
                }
                val sshAfterD4 = awaitFileSuffixContains(sshLog, sshMarkBeforeD4, "d4_b")
                val idxA = sshAfterD4.indexOf("d4_a")
                val idxB = sshAfterD4.indexOf("d4_b")
                assertTrue(idxA >= 0 && idxB > idxA, "Queued keys must drain over SSH in order after D4: $sshAfterD4")

                // Part C: Pane starting before attach check fails -> falls back to pane.read -> held input arrives over SSH.
                dropUdp.set(false)
                File(server.commandHome, "attach-behavior-term-1").writeText("connect_failed\n")
                val sshMarkBeforeFallback = sshLog.readText().length
                h.moshEngine.markPaneStartingForInput(machine.id, "w1:p1")
                assertTrue(h.transport.sendPaneInput(machine.id, "w1:p1", ClientPaneInputEvent.TextCommit("fb_1")))
                assertTrue(h.transport.sendPaneInput(machine.id, "w1:p1", ClientPaneInputEvent.TextCommit("fb_2")))
                h.transport.onNetworkAvailable(machine.id, NetworkBinding("net-fallback-test16"))
                val sshAfterFallback = awaitFileSuffixContains(sshLog, sshMarkBeforeFallback, "fb_2")
                val idx1 = sshAfterFallback.indexOf("fb_1")
                val idx2 = sshAfterFallback.indexOf("fb_2")
                assertTrue(idx1 >= 0 && idx2 > idx1, "Held input must drain over SSH in order on fallback: $sshAfterFallback")
            } finally {
                dropUdp.set(false)
                h.transport.disconnect(machine.id)
                stopAllFromPidFile(server.commandHome, installId, machine.id)
            }
        }
    }

    /**
     * Test 17:
     * - A key typed during the wait for the composer Enter arrives AFTER the Enter.
     * - At a D4 switch, a fallback, and a session end (specifically ack of paste, no echo ack, then end state),
     *   the queue drops the Enter, counts it in `NotConfirmed`, and emits [TransportFeedback.PromptNotSent]
     *   ("The prompt was not sent").
     * - The Enter also drops at its time limit (10 s default; shortened in the test harness).
     * - Input after a detach waits for the end state, and then goes out over SSH.
     */
    @Test
    fun test17_composerHeldEnterOrderR9DropsLimitAndDetachQueueItem(): Unit = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            File(server.commandHome, "snapshot.json").writeText(ONE_PANE_SNAPSHOT_JSON)
            server.installHerdr(fakeRawHerdrScript())
            val installId = "install-test17"
            val dropUdp = AtomicBoolean(false)
            val feedbackEvents = CopyOnWriteArrayList<TransportFeedback>()
            val h = createHarness(
                server = server,
                installId = installId,
                d4Window = 1_500.milliseconds,
                composerEnterLimitMs = 1_800L,
                portFactory = { host, port, binder ->
                    ControllableDatagramPort(
                        delegate = JvmDatagramPort(host = host, port = port, socketBinder = binder),
                        dropFlag = dropUdp,
                    )
                },
            )
            val feedbackJob = launch {
                h.stateManager.transportFeedback.collect { fb -> feedbackEvents.add(fb) }
            }
            val machine = server.machine(
                id = "mosh-test-17",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod,
                transportMode = TransportMode.AutoPreferMosh,
            )
            try {
                h.transport.setShownMachine(machine.id)
                assertTrue(h.transport.connect(machine), h.debugDump())
                awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")

                val moshLog = File(server.commandHome, "mosh-input-term-1.log")
                val sshLog = File(server.commandHome, "ssh-bridge.log")

                // 1. Key typed during the 300 ms wait for composer Enter arrives AFTER the Enter.
                val mark1 = if (moshLog.isFile) moshLog.readText().length else 0
                assertTrue(h.transport.submitAgentPrompt(machine.id, "w1:p1", null, "hello"))
                delay(50.milliseconds)
                assertTrue(h.transport.sendPaneInput(machine.id, "w1:p1", ClientPaneInputEvent.TextCommit("AFTER_KEY")))
                val hex1 = awaitFileSuffixContains(moshLog, mark1, toHex("AFTER_KEY"))
                val pasteEndHex = "1b5b3230317e"
                val endIdx = hex1.indexOf(pasteEndHex)
                val enterIdx = hex1.indexOf("0d", startIndex = endIdx + pasteEndHex.length)
                val afterKeyIdx = hex1.indexOf(toHex("AFTER_KEY"))
                assertTrue(
                    endIdx >= 0 && enterIdx > endIdx && afterKeyIdx > enterIdx,
                    "Typed key must arrive AFTER composer Enter: $hex1",
                )

                // 2. Ack of paste, no echo ack, then end state (R9): fake attach exits right after receiving paste
                // ("EXIT_ON_PASTE"), causing end state before echo ack -> queue drops Enter and emits PromptNotSent.
                feedbackEvents.clear()
                val mark2 = moshLog.readText().length
                assertTrue(h.transport.submitAgentPrompt(machine.id, "w1:p1", null, "EXIT_ON_PASTE"))
                withTimeout(6.seconds) {
                    while (feedbackEvents.none { it is TransportFeedback.PromptNotSent }) delay(25.milliseconds)
                }
                assertTrue(feedbackEvents.any { it is TransportFeedback.PromptNotSent })
                val hex2 = moshLog.readText().substring(mark2)
                val endIdx2 = hex2.indexOf(pasteEndHex)
                if (endIdx2 >= 0) {
                    assertTrue(
                        hex2.indexOf("0d", startIndex = endIdx2 + pasteEndHex.length) < 0,
                        "Held Enter must be dropped on session end after paste: $hex2",
                    )
                }

                // Wait for the pane to restart cleanly after EXIT_ON_PASTE.
                withTimeout(10.seconds) {
                    while (!h.moshEngine.isPaneSessionActive(machine.id, "w1:p1")) delay(50.milliseconds)
                }
                awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")

                // 3. Held Enter drops at its time limit when UDP drops after send.
                feedbackEvents.clear()
                dropUdp.set(true)
                assertTrue(h.transport.submitAgentPrompt(machine.id, "w1:p1", null, "timeout_prompt"))
                withTimeout(6.seconds) {
                    while (feedbackEvents.none { it is TransportFeedback.PromptNotSent }) delay(25.milliseconds)
                }
                assertTrue(feedbackEvents.any { it is TransportFeedback.PromptNotSent })
                dropUdp.set(false)
                // Let queue settle on restored UDP.
                delay(300.milliseconds)

                // 4. Input after a detach waits for the end state, and then goes out over SSH.
                val sshMarkBeforeDetach = if (sshLog.isFile) sshLog.readText().length else 0
                val detachJob = launch {
                    h.moshEngine.detachPaneSession(machine.id, "w1:p1")
                }
                delay(30.milliseconds)
                assertTrue(h.transport.sendPaneInput(machine.id, "w1:p1", ClientPaneInputEvent.TextCommit("POST_DETACH")))
                detachJob.join()
                val sshAfterDetach = awaitFileSuffixContains(sshLog, sshMarkBeforeDetach, "POST_DETACH")
                assertTrue(sshAfterDetach.contains("POST_DETACH"), "Input after detach must drain over SSH: $sshAfterDetach")
                val detachedLog = File(server.commandHome, "detached.log")
                assertTrue(detachedLog.isFile && detachedLog.readText().contains("term-1"))
            } finally {
                feedbackJob.cancel()
                dropUdp.set(false)
                h.transport.disconnect(machine.id)
                stopAllFromPidFile(server.commandHome, installId, machine.id)
            }
        }
    }

    /**
     * Blocked input worker tests (decision 7):
     * - Blocked input worker on SSH key: passes deadline, closes input worker, fake host gets EXACTLY ONE
     *   `pane.send_keys` line.
     * - Blocked input worker on large paste: passes deadline, fake host gets EXACTLY ONE `pane.send_input` line,
     *   and UI receives [TransportFeedback.PasteDidNotArrive] ("The paste did not arrive").
     */
    @Test
    fun blockedInputWorkerSendsExactlyOneKeyLineAndOneLargePasteLineWithUiFeedback(): Unit = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            File(server.commandHome, "snapshot.json").writeText(ONE_PANE_SNAPSHOT_JSON)
            server.installHerdr(fakeRawHerdrScript())
            val installId = "install-blocked-worker"
            val feedbackEvents = CopyOnWriteArrayList<TransportFeedback>()
            val h = createHarness(server = server, installId = installId)
            val feedbackJob = launch {
                h.stateManager.transportFeedback.collect { fb -> feedbackEvents.add(fb) }
            }
            val machine = server.machine(
                id = "mosh-blocked-worker",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod,
                transportMode = TransportMode.AutoPreferMosh,
            )
            try {
                h.transport.setShownMachine(machine.id)
                assertTrue(h.transport.connect(machine), h.debugDump())
                awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")

                val sshLog = File(server.commandHome, "ssh-bridge.log")
                val blockFlag = File(server.commandHome, "block-bridge")

                // 1. Block remote-api-bridge -> send Up (SSH key) -> passes reply deadline -> exactly ONE pane.send_keys.
                blockFlag.writeText("1\n")
                val mark1 = if (sshLog.isFile) sshLog.readText().length else 0
                assertTrue(
                    h.transport.sendPaneInput(
                        machine.id,
                        "w1:p1",
                        ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Up)),
                    ),
                )
                withTimeout(8.seconds) {
                    h.moshEngine.awaitPaneQueueIdle(machine.id, "w1:p1")
                }
                delay(200.milliseconds)
                val keyLines = sshLog.readText().substring(mark1).lineSequence()
                    .filter { it.contains("pane.send_keys") }
                    .toList()
                assertEquals(1, keyLines.size, "Blocked input worker must send exactly one pane.send_keys line: $keyLines")

                // Clear stall by verifying control lane, then test blocked large paste (> 128 KiB).
                h.moshEngine.setSshLaneState(machine.id, SshLaneState.Live)
                feedbackEvents.clear()
                val mark2 = sshLog.readText().length
                val largePaste = "P".repeat(130 * 1024)
                assertTrue(h.transport.sendPaneInput(machine.id, "w1:p1", ClientPaneInputEvent.Paste(largePaste)))
                withTimeout(15.seconds) {
                    while (feedbackEvents.none { it is TransportFeedback.PasteDidNotArrive }) delay(50.milliseconds)
                }
                assertTrue(feedbackEvents.any { it is TransportFeedback.PasteDidNotArrive })
                val pasteLines = sshLog.readText().substring(mark2).lineSequence()
                    .filter { it.contains("pane.send_input") }
                    .toList()
                assertEquals(1, pasteLines.size, "Blocked input worker must send exactly one pane.send_input line")
            } finally {
                feedbackJob.cancel()
                File(server.commandHome, "block-bridge").delete()
                h.transport.disconnect(machine.id)
                stopAllFromPidFile(server.commandHome, installId, machine.id)
            }
        }
    }

    /**
     * Scroll request conversion (decision 5):
     * - When the Mosh screen has a mouse mode and `?1006`, `scrollPane` sends SGR mouse wheel events over Mosh
     *   (3 lines per wheel event).
     * - When the Mosh screen has no mouse mode, `scrollPane` stays an SSH `pane.scroll` RPC.
     */
    @Test
    fun scrollPaneUsesMoshSgrWheelWhenMouse1006ActiveAndSshOtherwise(): Unit = runBlocking {
        requireMoshServer()
        TestSshServer().start().use { server ->
            File(server.commandHome, "snapshot.json").writeText(ONE_PANE_SNAPSHOT_JSON)
            server.installHerdr(fakeRawHerdrScript())
            val installId = "install-scroll"
            val h = createHarness(server = server, installId = installId)
            val machine = server.machine(
                id = "mosh-scroll",
                username = TestSshServer.KEY_USER,
                authMethod = server.keyAuthMethod,
                transportMode = TransportMode.AutoPreferMosh,
            )
            try {
                h.transport.setShownMachine(machine.id)
                assertTrue(h.transport.connect(machine), h.debugDump())
                awaitFrameContains(h.surfaceBus, machine.id, "READY:term-1")

                val moshLog = File(server.commandHome, "mosh-input-term-1.log")
                val sshLog = File(server.commandHome, "ssh-bridge.log")

                // Without mouse mode: scrollPane sends SSH pane.scroll RPC.
                val sshMark = if (sshLog.isFile) sshLog.readText().length else 0
                assertTrue(h.transport.scrollPane(machine.id, "w1:p1", offsetFromBottom = 6))
                val sshScrollOut = awaitFileSuffixContains(sshLog, sshMark, "pane.scroll")
                assertTrue(sshScrollOut.contains("pane.scroll"), "Without ?1006, scroll must stay an SSH pane.scroll RPC")

                // Turn on ?1000h and ?1006h in the fake attach so Mosh screen has mouse mode + SGR encoding.
                assertTrue(h.transport.sendPaneInput(machine.id, "w1:p1", ClientPaneInputEvent.TextCommit("MOUSE_ON")))
                assertTrue(
                    h.transport.sendPaneInput(
                        machine.id,
                        "w1:p1",
                        ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Enter)),
                    ),
                )
                withTimeout(5.seconds) {
                    while (h.moshEngine.paneModes(machine.id, "w1:p1").mouseEncoding.name != "Sgr") {
                        delay(50.milliseconds)
                    }
                }

                // Now scrollPane from offset 6 to offset 12 (delta +6 -> 2 ScrollUp wheel events: ESC[<64;...M).
                val moshMark = if (moshLog.isFile) moshLog.readText().length else 0
                assertTrue(h.transport.scrollPane(machine.id, "w1:p1", offsetFromBottom = 12))
                val wheelUpHex = toHex("\u001b[<64;")
                val moshScrollHex = withTimeout(6.seconds) {
                    while (true) {
                        val suffix = if (moshLog.isFile) {
                            val all = moshLog.readText()
                            if (moshMark <= all.length) all.substring(moshMark) else ""
                        } else {
                            ""
                        }
                        if (Regex(Regex.escape(wheelUpHex)).findAll(suffix).count() >= 2) {
                            return@withTimeout suffix
                        }
                        delay(25.milliseconds)
                    }
                    ""
                }
                val occurrences = Regex(Regex.escape(wheelUpHex)).findAll(moshScrollHex).count()
                assertEquals(2, occurrences, "Delta of 6 lines should send 2 SGR wheel-up events (3 lines each)")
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
        wakeTimeout: Duration = 2.seconds,
        d4Window: Duration = MoshUdpEngine.D4_WINDOW,
        restartBackoffDelays: List<Duration> = listOf(150.milliseconds, 300.milliseconds, 600.milliseconds),
        composerEnterLimitMs: Long = OrderedInputQueue.COMPOSER_ENTER_LIMIT_MS,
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
            d4Window = d4Window,
            restartBackoffDelays = restartBackoffDelays,
            wakeTimeout = wakeTimeout,
            composerEnterLimitMs = composerEnterLimitMs,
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
            moshWakeTimeout = wakeTimeout,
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

    private suspend fun awaitFrameContains(
        bus: PaneSurfaceBus,
        machineId: String,
        expected: String,
    ): PaneSurfaceFrame = withTimeout(8.seconds) {
        bus.surfaces
            .mapNotNull { it[machineId] }
            .first { frame -> frameText(frame).contains(expected) }
    }

    private suspend fun awaitFileContains(file: File, expected: String): String = withTimeout(6.seconds) {
        while (true) {
            if (file.isFile) {
                val text = file.readText()
                if (text.contains(expected)) return@withTimeout text
            }
            delay(25.milliseconds)
        }
        ""
    }

    private suspend fun awaitFileSuffixContains(file: File, startIndex: Int, expected: String): String =
        withTimeout(8.seconds) {
            while (true) {
                if (file.isFile) {
                    val all = file.readText()
                    val suffix = if (startIndex <= all.length) all.substring(startIndex) else ""
                    if (suffix.contains(expected)) return@withTimeout suffix
                }
                delay(25.milliseconds)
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

    private fun toHex(text: String): String =
        text.toByteArray(Charsets.UTF_8).joinToString("") { b -> "%02x".format(b.toInt() and 0xFF) }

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

        fun fakeRawHerdrScript(): String =
            """
            #!/bin/sh
            if [ "${'$'}1" = "--session" ]; then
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
                  printf '%s\n' "${'$'}request" >> "${'$'}HOME/ssh-bridge.log"
                  if [ -f "${'$'}HOME/block-bridge" ]; then
                    case "${'$'}request" in
                      *pane.send_keys*|*pane.send_input*)
                        sleep 20
                        exit 0
                        ;;
                    esac
                  fi
                  req_id=$(printf '%s' "${'$'}request" | sed -n 's/.*"id":"\([^"]*\)".*/\1/p')
                  [ -z "${'$'}req_id" ] && req_id="r"
                  case "${'$'}request" in
                    *pane.read*)
                      pane=$(printf '%s' "${'$'}request" | sed -n 's/.*"pane_id":"\([^"]*\)".*/\1/p')
                      [ -z "${'$'}pane" ] && pane="w1:p1"
                      printf '{"id":"%s","result":{"type":"pane_read","read":{"pane_id":"%s","text":"FALLBACK:%s"}}}\n' "${'$'}req_id" "${'$'}pane" "${'$'}pane"
                      ;;
                    *)
                      printf '{"id":"%s","result":{"type":"ok"}}\n' "${'$'}req_id"
                      ;;
                  esac
                done
                exit 0
                ;;
              terminal)
                if [ "${'$'}2" = "attach" ]; then
                  tid="${'$'}3"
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
                  printf 'READY:%s\r\n' "${'$'}tid"
                  prev_ctrl_b=0
                  buf=""
                  while :; do
                    hex=$(dd bs=1 count=1 2>/dev/null | od -An -tx1 | tr -d ' \n')
                    [ -z "${'$'}hex" ] && exit 0
                    printf '%s' "${'$'}hex" >> "${'$'}HOME/mosh-input-${'$'}tid.log"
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
                      if [ "${'$'}buf" = "MOUSE_ON" ]; then
                        printf '\033[?1000h\033[?1006hMOUSE_ACTIVE\r\n'
                      else
                        printf 'ECHO:%s:%s\r\n' "${'$'}tid" "${'$'}buf"
                      fi
                      buf=""
                    else
                      oct=$(printf '%03o' "0x${'$'}hex")
                      ch=$(printf "\\${'$'}oct")
                      buf="${'$'}{buf}${'$'}ch"
                      case "${'$'}buf" in
                        *EXIT_ON_PASTE*)
                          # Exit immediately on receiving the paste end marker before echo ack triggers.
                          case "${'$'}buf" in
                            *201~)
                              exit 0
                              ;;
                          esac
                          ;;
                      esac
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
