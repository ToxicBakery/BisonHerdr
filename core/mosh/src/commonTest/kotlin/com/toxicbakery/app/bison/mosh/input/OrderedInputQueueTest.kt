package com.toxicbakery.app.bison.mosh.input

import com.toxicbakery.app.bison.mosh.term.ScreenModes
import com.toxicbakery.app.bison.protocol.ClientKeyCode
import com.toxicbakery.app.bison.protocol.ClientKeyEvent
import com.toxicbakery.app.bison.protocol.ClientKeyKind
import com.toxicbakery.app.bison.protocol.ClientPaneInputEvent
import com.toxicbakery.app.bison.protocol.HerdrLimits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class OrderedInputQueueTest {

    private class FakeMoshSink(
        override var screenModes: ScreenModes = ScreenModes(),
        override var smoothedRttMs: Long? = 40L,
    ) : MoshInputSink {
        val sent = mutableListOf<Pair<Long, ByteArray>>()
        private var nextIndex = 0L
        val ackFlow = MutableStateFlow(0L)
        val echoFlow = MutableStateFlow(0L)
        val endedFlow = MutableStateFlow(false)
        var autoAck: Boolean = false
        var autoEcho: Boolean = false
        var timestampProvider: () -> Long = { 0L }

        override val acknowledgedEventCount: StateFlow<Long> = ackFlow
        override val echoedEventCount: StateFlow<Long> = echoFlow
        override val isEnded: StateFlow<Boolean> = endedFlow

        override suspend fun sendKeys(bytes: ByteArray, waitForEchoAck: Boolean): Long? {
            if (endedFlow.value) return null
            val index = ++nextIndex
            sent += timestampProvider() to bytes.copyOf()
            if (autoAck) ackFlow.value = index
            if (autoEcho) {
                ackFlow.value = index
                echoFlow.value = index
            }
            return index
        }

        fun ack(index: Long = nextIndex) {
            ackFlow.value = index
        }

        fun echo(index: Long = nextIndex) {
            ackFlow.value = maxOf(ackFlow.value, index)
            echoFlow.value = index
        }

        fun end() {
            endedFlow.value = true
        }
    }

    private data class RecordedSshKeys(
        val timeMs: Long,
        val keys: List<String>,
        val lockDeadlineMs: Long,
        val replyDeadlineMs: Long,
    )

    private data class RecordedSshPaste(
        val timeMs: Long,
        val text: String,
        val lockDeadlineMs: Long,
        val replyDeadlineMs: Long,
    )

    private class FakeSshCaller(
        var state: SshLaneState = SshLaneState.Live,
    ) : SshInputCaller {
        var timestampProvider: () -> Long = { 0L }
        var keyCallHandler: suspend (List<String>, Long, Long) -> SshCallResult = { _, _, _ -> SshCallResult.Success }
        var pasteCallHandler: suspend (String, Long, Long) -> SshCallResult = { _, _, _ -> SshCallResult.Success }

        val keyCalls = mutableListOf<RecordedSshKeys>()
        val pasteCalls = mutableListOf<RecordedSshPaste>()
        val fallbackInputs = mutableListOf<ClientPaneInputEvent>()
        val fallbackPrompts = mutableListOf<String>()
        var reconnectRequests = 0
        val writeDeadlines = mutableListOf<Boolean>()

        override fun laneState(): SshLaneState = state

        override fun requestReconnect() {
            reconnectRequests++
        }

        override fun onWriteDeadlineExceeded(inLiveState: Boolean) {
            writeDeadlines += inLiveState
        }

        override suspend fun sendKeys(
            paneId: String,
            keys: List<String>,
            lockWaitDeadlineMs: Long,
            replyDeadlineMs: Long,
        ): SshCallResult {
            keyCalls += RecordedSshKeys(timestampProvider(), keys, lockWaitDeadlineMs, replyDeadlineMs)
            return keyCallHandler(keys, lockWaitDeadlineMs, replyDeadlineMs)
        }

        override suspend fun sendLargePaste(
            paneId: String,
            text: String,
            lockWaitDeadlineMs: Long,
            replyDeadlineMs: Long,
        ): SshCallResult {
            pasteCalls += RecordedSshPaste(timestampProvider(), text, lockWaitDeadlineMs, replyDeadlineMs)
            return pasteCallHandler(text, lockWaitDeadlineMs, replyDeadlineMs)
        }

        override suspend fun sendFallbackInput(paneId: String, event: ClientPaneInputEvent): SshCallResult {
            fallbackInputs += event
            return SshCallResult.Success
        }

        override suspend fun sendFallbackComposerPrompt(paneId: String, text: String): SshCallResult {
            fallbackPrompts += text
            return SshCallResult.Success
        }
    }

    private fun TestScope.newQueue(
        sink: FakeMoshSink? = FakeMoshSink(),
        ssh: FakeSshCaller = FakeSshCaller(),
        startInSshFallback: Boolean = false,
    ): OrderedInputQueue {
        sink?.timestampProvider = { currentTime }
        ssh.timestampProvider = { currentTime }
        return OrderedInputQueue(
            paneId = "w1:p1",
            sshCaller = ssh,
            scope = backgroundScope,
            initialSink = sink,
            startInSshFallback = startInSshFallback,
            timeSource = testScheduler.timeSource,
        )
    }

    @Test
    fun keepsMixedSequenceInOrderAndMergesOnlyAdjacentSshKeys() = runTest {
        val sink = FakeMoshSink()
        val ssh = FakeSshCaller()
        val queue = newQueue(sink, ssh)

        queue.enqueue(ClientPaneInputEvent.TextCommit("ab"))
        queue.enqueue(key(ClientKeyCode.Up))
        queue.enqueue(key(ClientKeyCode.Up, kind = ClientKeyKind.Repeat))
        queue.enqueue(ClientPaneInputEvent.TextCommit("c"))
        queue.enqueue(key(ClientKeyCode.Down))
        runCurrent()

        // "ab" went to Mosh immediately; SSH Up+Up waits for echo ack of "ab", and "c" stays queued behind it.
        assertEquals(listOf("ab"), sink.sent.map { it.second.decodeToString() })
        assertTrue(ssh.keyCalls.isEmpty())

        sink.echo(1L)
        runCurrent()

        // Up + repeat Up merged into one call, then "c" went to Mosh, and Down now waits for echo ack of "c".
        assertEquals(listOf(listOf("Up", "Up")), ssh.keyCalls.map { it.keys })
        assertEquals(listOf("ab", "c"), sink.sent.map { it.second.decodeToString() })

        sink.echo(2L)
        runCurrent()

        // "Up, Up", "c", "Down" stayed separate around Mosh text.
        assertEquals(listOf(listOf("Up", "Up"), listOf("Down")), ssh.keyCalls.map { it.keys })
        queue.close()
    }

    @Test
    fun waits200MsExtraAfterEchoAckForLoneEscAndPaste() = runTest {
        val sink = FakeMoshSink()
        val ssh = FakeSshCaller()
        val queue = newQueue(sink, ssh)

        // Lone ESC then Up.
        queue.enqueue(key(ClientKeyCode.Escape))
        queue.enqueue(key(ClientKeyCode.Up))
        runCurrent()
        assertEquals(1, sink.sent.size)

        advanceTimeBy(50L)
        sink.echo(1L)
        runCurrent()
        assertTrue(ssh.keyCalls.isEmpty(), "Must wait 200 ms after echo ack of lone ESC")

        advanceTimeBy(199L)
        runCurrent()
        assertTrue(ssh.keyCalls.isEmpty())

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, ssh.keyCalls.size)
        assertEquals(250L, ssh.keyCalls.single().timeMs)

        // Paste then Down.
        queue.enqueue(ClientPaneInputEvent.Paste("pasted"))
        queue.enqueue(key(ClientKeyCode.Down))
        runCurrent()
        assertEquals(2, sink.sent.size)

        advanceTimeBy(50L)
        sink.echo(2L)
        runCurrent()
        assertEquals(1, ssh.keyCalls.size)

        advanceTimeBy(200L)
        runCurrent()
        assertEquals(2, ssh.keyCalls.size)
        assertEquals(500L, ssh.keyCalls.last().timeMs)
        queue.close()
    }

    @Test
    fun proceedsAfterOneSecondWhenServerAcksWithNoEchoAckAndUsesCsiWhenNoAckInOneSecond() = runTest {
        val sink = FakeMoshSink()
        val ssh = FakeSshCaller()
        val queue = newQueue(sink, ssh)

        // Case 1: server acks at 100 ms, never sends echo ack -> SSH key runs at 1100 ms (barrier step 4).
        queue.enqueue(ClientPaneInputEvent.TextCommit("a"))
        queue.enqueue(key(ClientKeyCode.Up))
        runCurrent()

        advanceTimeBy(100L)
        sink.ack(1L)
        runCurrent()
        assertTrue(ssh.keyCalls.isEmpty())

        advanceTimeBy(999L)
        runCurrent()
        assertTrue(ssh.keyCalls.isEmpty())

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(listOf("Up")), ssh.keyCalls.map { it.keys })
        assertEquals(1100L, ssh.keyCalls.single().timeMs)

        // Case 2: no server ack in 1 s -> SSH key goes over Mosh in CSI form (barrier step 5, R5 case 1).
        queue.enqueue(ClientPaneInputEvent.TextCommit("b"))
        queue.enqueue(key(ClientKeyCode.Down))
        runCurrent()
        assertEquals(2, sink.sent.size)

        advanceTimeBy(999L)
        runCurrent()
        assertEquals(2, sink.sent.size)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, ssh.keyCalls.size)
        assertEquals("\u001b[B", sink.sent.last().second.decodeToString())
        queue.close()
    }

    @Test
    fun routesClosedLaneSshKeysToMoshCsiAndOnlyDormantRequestsReconnect() = runTest {
        val states = listOf(
            SshLaneState.Dormant to 1,
            SshLaneState.LossHold to 0, // R8
            SshLaneState.NetworkSettle to 0, // R6
            SshLaneState.NeedsLogin to 0,
            SshLaneState.Failed to 0,
            SshLaneState.Stopped to 0,
        )
        for ((laneState, expectedReconnects) in states) {
            val sink = FakeMoshSink()
            val ssh = FakeSshCaller(state = laneState)
            val queue = newQueue(sink, ssh)

            queue.enqueue(key(ClientKeyCode.Up))
            runCurrent()

            assertTrue(ssh.keyCalls.isEmpty(), "lane=$laneState")
            assertEquals(listOf("\u001b[A"), sink.sent.map { it.second.decodeToString() }, "lane=$laneState")
            assertEquals(expectedReconnects, ssh.reconnectRequests, "lane=$laneState")
            queue.close()
        }
    }

    @Test
    fun appliesSshCallFailureAndWriteDeadlineStallRules() = runTest {
        val sink = FakeMoshSink(smoothedRttMs = 60L)
        val ssh = FakeSshCaller()
        val queue = newQueue(sink, ssh)

        // Lock wait timeout -> CSI fallback (R5 case 2), checking 1 s + SRTT deadline.
        ssh.keyCallHandler = { _, _, _ -> SshCallResult.LockWaitTimedOut }
        queue.enqueue(key(ClientKeyCode.Up))
        runCurrent()
        assertEquals(1060L, ssh.keyCalls.last().lockDeadlineMs)
        assertEquals(1060L, ssh.keyCalls.last().replyDeadlineMs)
        assertEquals("\u001b[A", sink.sent.last().second.decodeToString())

        // Failure before write -> CSI fallback (R5 case 3).
        sink.echo()
        ssh.keyCallHandler = { _, _, _ -> SshCallResult.FailedBeforeWrite("closed") }
        queue.enqueue(key(ClientKeyCode.Down))
        runCurrent()
        assertEquals("\u001b[B", sink.sent.last().second.decodeToString())

        // Error reply (invalid_key) -> CSI fallback.
        sink.echo()
        ssh.keyCallHandler = { _, _, _ -> SshCallResult.ErrorReply("invalid_key") }
        queue.enqueue(key(ClientKeyCode.Left))
        runCurrent()
        assertEquals("\u001b[D", sink.sent.last().second.decodeToString())

        // Reply timeout after write -> NEVER resend (no CSI), stalls subsequent SSH keys until verified (R5 case 4).
        sink.echo()
        val moshCountBeforeTimeout = sink.sent.size
        ssh.keyCallHandler = { _, _, _ -> SshCallResult.ReplyTimedOut }
        queue.enqueue(key(ClientKeyCode.Right))
        runCurrent()
        assertEquals(moshCountBeforeTimeout, sink.sent.size, "Written call must never be resent")
        assertEquals(listOf(true), ssh.writeDeadlines)

        // While stalled, next SSH key goes straight to CSI without calling SSH.
        val sshCountBeforeStall = ssh.keyCalls.size
        queue.enqueue(key(ClientKeyCode.F5))
        runCurrent()
        assertEquals(sshCountBeforeStall, ssh.keyCalls.size)
        assertEquals("\u001b[15~", sink.sent.last().second.decodeToString())

        // After control lane check passes, SSH calls resume.
        sink.echo()
        queue.onControlLaneVerified()
        ssh.keyCallHandler = { _, _, _ -> SshCallResult.Success }
        queue.enqueue(key(ClientKeyCode.Up))
        runCurrent()
        assertEquals(sshCountBeforeStall + 1, ssh.keyCalls.size)
        queue.close()
    }

    @Test
    fun largePasteComputesDynamicDeadlineAndFailsCleanlyWithoutResend() = runTest {
        val sink = FakeMoshSink(smoothedRttMs = 50L)
        val ssh = FakeSshCaller()
        val queue = newQueue(sink, ssh)
        val events = mutableListOf<OrderedInputEvent>()
        val collector = backgroundScope.launch { queue.events.collect { events += it } }
        runCurrent()

        val largeText = "x".repeat(KeyClassifier.MAX_MOSH_PASTE_BYTES + 100)
        val requestBytes = HerdrLimits.pasteRequestLineBytes("w1:p1", largeText)
        val expectedReplyDeadline = OrderedInputQueue.largePasteReplyDeadlineMs(50L, requestBytes)
        // ~2s + 100ms + 4s = ~6.1s
        assertTrue(expectedReplyDeadline in 6_000L..6_200L, "deadline=$expectedReplyDeadline")

        // Empty reply is a failure (R1), does not resend, and releases later input.
        ssh.pasteCallHandler = { _, _, _ -> SshCallResult.EmptyReply }
        queue.enqueue(ClientPaneInputEvent.Paste(largeText))
        queue.enqueue(ClientPaneInputEvent.TextCommit("after"))
        runCurrent()

        assertEquals(1, ssh.pasteCalls.size)
        assertEquals(expectedReplyDeadline, ssh.pasteCalls.single().replyDeadlineMs)
        assertEquals(listOf("after"), sink.sent.map { it.second.decodeToString() })
        assertTrue(events.any { it is OrderedInputEvent.PasteFailed })

        // Large paste refused when server does not ack prior Mosh state in 1 s (barrier step 5).
        queue.enqueue(ClientPaneInputEvent.Paste(largeText))
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, ssh.pasteCalls.size)
        assertEquals(2, events.count { it is OrderedInputEvent.PasteFailed })

        collector.cancel()
        queue.close()
    }

    @Test
    fun composerSubmitSendsEnter300MsAfterEchoAckAndHoldsLaterInput() = runTest {
        val sink = FakeMoshSink()
        val ssh = FakeSshCaller()
        val queue = newQueue(sink, ssh)

        queue.enqueueComposerSubmit("run tests")
        queue.enqueue(ClientPaneInputEvent.TextCommit("x"))
        runCurrent()

        // Paste sent as state 1; "x" waits behind the held Enter.
        assertEquals(listOf("\u001b[200~run tests\u001b[201~"), sink.sent.map { it.second.decodeToString() })

        advanceTimeBy(100L)
        sink.echo(1L)
        runCurrent()
        assertEquals(1, sink.sent.size)

        advanceTimeBy(299L)
        runCurrent()
        assertEquals(1, sink.sent.size)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(
            listOf("\u001b[200~run tests\u001b[201~", "\r", "x"),
            sink.sent.map { it.second.decodeToString() },
        )
        assertEquals(400L, sink.sent[1].first)
        queue.close()
    }

    @Test
    fun composerSubmitDropsHeldEnterOnSessionEndAfterAckAndAt10SecondLimit() = runTest {
        // Case 1 (R9, test 17): paste acked, no echo ack, then session ends -> drop \r, count NotConfirmed.
        val sink1 = FakeMoshSink()
        val ssh1 = FakeSshCaller()
        val queue1 = newQueue(sink1, ssh1)
        val events1 = mutableListOf<OrderedInputEvent>()
        val collect1 = backgroundScope.launch { queue1.events.collect { events1 += it } }

        queue1.enqueueComposerSubmit("hello")
        runCurrent()
        sink1.ack(1L)
        runCurrent()
        sink1.end()
        runCurrent()

        assertEquals(1, sink1.sent.size, "Enter must not be sent after session end")
        assertEquals(1, queue1.notConfirmedCount.value)
        assertTrue(events1.any { it is OrderedInputEvent.PromptNotSent && it.countedUnconfirmed })
        collect1.cancel()
        queue1.close()

        // Case 2 (R10): paste never acked within 10 s -> drop \r and release later input.
        val sink2 = FakeMoshSink()
        val ssh2 = FakeSshCaller()
        val queue2 = newQueue(sink2, ssh2)
        val events2 = mutableListOf<OrderedInputEvent>()
        val collect2 = backgroundScope.launch { queue2.events.collect { events2 += it } }

        queue2.enqueueComposerSubmit("slow")
        queue2.enqueue(ClientPaneInputEvent.TextCommit("next"))
        runCurrent()
        advanceTimeBy(10_000L)
        runCurrent()

        assertEquals(listOf("\u001b[200~slow\u001b[201~", "next"), sink2.sent.map { it.second.decodeToString() })
        assertEquals(1, queue2.notConfirmedCount.value)
        assertTrue(events2.any { it is OrderedInputEvent.PromptNotSent && it.countedUnconfirmed })
        collect2.cancel()
        queue2.close()
    }

    @Test
    fun composerSubmitOver128KiBSendsSshPasteThenMoshEnter300MsAfterSuccessOnly() = runTest {
        val sink = FakeMoshSink()
        val ssh = FakeSshCaller()
        val queue = newQueue(sink, ssh)
        val largePrompt = "p".repeat(KeyClassifier.MAX_MOSH_PASTE_BYTES + 16)

        queue.enqueueComposerSubmit(largePrompt)
        runCurrent()
        assertEquals(1, ssh.pasteCalls.size)
        assertTrue(sink.sent.isEmpty())

        advanceTimeBy(300L)
        runCurrent()
        assertEquals(listOf("\r"), sink.sent.map { it.second.decodeToString() })

        // On failure, no Enter goes out.
        sink.echo()
        ssh.pasteCallHandler = { _, _, _ -> SshCallResult.EmptyReply }
        queue.enqueueComposerSubmit(largePrompt)
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(1, sink.sent.size)
        queue.close()
    }

    @Test
    fun detachWaitsForEndStateAndRoutesLaterInputToSsh() = runTest {
        val sink = FakeMoshSink()
        val ssh = FakeSshCaller()
        val queue = newQueue(sink, ssh)

        queue.enqueue(ClientPaneInputEvent.TextCommit("before"))
        queue.enqueueDetach()
        queue.enqueue(ClientPaneInputEvent.TextCommit("after"))
        runCurrent()

        assertEquals(2, sink.sent.size)
        assertEquals("before", sink.sent[0].second.decodeToString())
        assertEquals(listOf(0x02.toByte(), 'q'.code.toByte()), sink.sent[1].second.toList())
        assertTrue(ssh.fallbackInputs.isEmpty(), "Later input must wait for the end state")

        sink.end()
        runCurrent()
        assertEquals(listOf<ClientPaneInputEvent>(ClientPaneInputEvent.TextCommit("after")), ssh.fallbackInputs)
        queue.close()
    }

    @Test
    fun holdsInputWhileStartingThenDrainsOnAttachOrFallback() = runTest {
        // Attach transition: held input drains over Mosh in order.
        val sink = FakeMoshSink()
        val ssh1 = FakeSshCaller()
        val queue1 = newQueue(sink = null, ssh = ssh1)
        queue1.enqueue(ClientPaneInputEvent.TextCommit("first"))
        queue1.enqueue(ClientPaneInputEvent.TextCommit("second"))
        runCurrent()
        assertTrue(sink.sent.isEmpty())

        queue1.onAttached(sink)
        runCurrent()
        assertEquals(listOf("first", "second"), sink.sent.map { it.second.decodeToString() })
        queue1.close()

        // Fallback / D4 transition: held input drains over SSH single-shot in order.
        val ssh2 = FakeSshCaller()
        val queue2 = newQueue(sink = null, ssh = ssh2)
        queue2.enqueue(ClientPaneInputEvent.TextCommit("one"))
        queue2.enqueue(key(ClientKeyCode.Up))
        runCurrent()
        assertTrue(ssh2.fallbackInputs.isEmpty())

        queue2.onFallbackToSsh()
        runCurrent()
        assertEquals(
            listOf(ClientPaneInputEvent.TextCommit("one"), key(ClientKeyCode.Up)),
            ssh2.fallbackInputs,
        )
        queue2.close()
    }

    @Test
    fun enqueueDetachAndWaitAndComposerSubmitAndWaitReportOutcomesAndInvokeOnEvent() = runTest {
        val sink = FakeMoshSink()
        val ssh = FakeSshCaller()
        val syncEvents = mutableListOf<OrderedInputEvent>()
        val queue = OrderedInputQueue(
            paneId = "w1:p1",
            sshCaller = ssh,
            scope = backgroundScope,
            initialSink = sink,
            timeSource = testScheduler.timeSource,
            composerEnterLimitMs = 2_000L,
            onEvent = { syncEvents += it },
        )

        val submitResult = async { queue.enqueueComposerSubmitAndWait("hello") }
        runCurrent()
        sink.echo(1L)
        advanceTimeBy(OrderedInputQueue.COMPOSER_ENTER_DELAY_MS)
        runCurrent()
        assertEquals(ComposerSubmitOutcome.Sent, submitResult.await())

        val detachResult = async { queue.enqueueDetachAndWait(2_000L) }
        runCurrent()
        queue.enqueue(ClientPaneInputEvent.TextCommit("after-detach"))
        runCurrent()
        assertTrue(ssh.fallbackInputs.isEmpty(), "Input after detach must wait for end state")

        sink.end()
        runCurrent()
        assertEquals(true, detachResult.await())
        assertEquals(listOf<ClientPaneInputEvent>(ClientPaneInputEvent.TextCommit("after-detach")), ssh.fallbackInputs)

        // Wake timeout reports WakeTimedOut and invokes synchronous onEvent.
        val sink2 = FakeMoshSink()
        queue.onAttached(sink2)
        runCurrent()
        val wakeSubmit = async { queue.enqueueComposerSubmitAndWait("timed-out") }
        runCurrent()
        queue.onWakeTimedOut()
        runCurrent()
        assertEquals(ComposerSubmitOutcome.WakeTimedOut, wakeSubmit.await())
        assertTrue(syncEvents.any { it is OrderedInputEvent.PromptNotSent && it.countedUnconfirmed })
        queue.close()
    }

    private fun key(
        code: ClientKeyCode,
        kind: ClientKeyKind = ClientKeyKind.Press,
        ctrl: Boolean = false,
        alt: Boolean = false,
        shift: Boolean = false,
    ): ClientPaneInputEvent.Key = ClientPaneInputEvent.Key(
        ClientKeyEvent(code = code, kind = kind, ctrl = ctrl, alt = alt, shift = shift),
    )
}
