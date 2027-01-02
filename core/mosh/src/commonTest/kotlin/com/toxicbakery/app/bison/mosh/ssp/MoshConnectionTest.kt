package com.toxicbakery.app.bison.mosh.ssp

import com.toxicbakery.app.bison.mosh.term.MoshTerminal
import com.toxicbakery.app.bison.mosh.wire.HostEvent
import com.toxicbakery.app.bison.mosh.wire.MoshCipher
import com.toxicbakery.app.bison.mosh.wire.UserDiff
import com.toxicbakery.app.bison.mosh.wire.UserEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** Unit tests for [MoshConnection] with virtual time and a scripted [TestPeer]. */
@OptIn(ExperimentalCoroutinesApi::class)
class MoshConnectionTest {

    @Test
    fun awaitConnectedReturnsMeasuredRttAndPublishesHostStateOnFirstAuthenticReply() = runTest {
        val port = FakeDatagramPort("198.51.100.1:60001")
        val peer = TestPeer()
        val rttSamples = mutableListOf<Long>()
        newTextConnection(port).use { connection ->
            val collector = launch { connection.rttSamples.collect { sample -> rttSamples += sample } }
            val connectJob = async { connection.awaitConnected() }
            runCurrent()
            assertEquals(1, port.sent.size)
            val first = peer.open(port.sent.single())
            assertEquals(UserDiff(listOf(UserEvent.Resize(80, 24))), UserDiff.decode(first.instruction!!.diff))

            advanceTimeBy(45.milliseconds)
            val reply = peer.seal(
                fromState = 0uL,
                toState = 1uL,
                ackState = 1uL,
                events = hostText("ready"),
                timestamp = 1000,
                timestampReply = first.datagram.timestamp,
            )
            port.deliver(reply)
            runCurrent()

            val result = assertIs<MoshConnectResult.Connected>(connectJob.await())
            assertEquals(45L, result.firstRttMs)
            assertEquals(45L, connection.smoothedRttMs.value)
            assertEquals(listOf(45L), rttSamples)
            assertEquals(45L, connection.lastContactAtMs.value)
            assertNotNull(connection.lastContactMark.value)
            assertEquals("ready", connection.hostState.value)
            assertEquals(1uL, connection.hostStateNumber.value)
            assertEquals(1uL, connection.acknowledgedState.value)
            collector.cancel()
        }
    }

    @Test
    fun blockedUdpFailsAfterThreeSecondsWithReasonAndStopsSends() = runTest {
        val port = FakeDatagramPort("198.51.100.10:60001")
        newTextConnection(port).use { connection ->
            val connectJob = async { connection.awaitConnected() }
            advanceTimeBy(3.seconds)
            runCurrent()

            val result = assertIs<MoshConnectResult.TimedOut>(connectJob.await())
            assertEquals(
                "No UDP reply from 198.51.100.10:60001 in 3 s. The network can block UDP.",
                result.reason,
            )
            assertTrue(connection.isClosed)
            assertNull(connection.lastContactAtMs.value)
            // Initial send at 0 ms plus resends each 250 ms until 3000 ms.
            assertTrue(port.sent.size in 11..13, "sent ${port.sent.size} datagrams")
            val countAtTimeout = port.sent.size
            advanceTimeBy(5.seconds)
            runCurrent()
            assertEquals(countAtTimeout, port.sent.size)
        }
    }

    @Test
    fun roamOpensANewSocketKeepsSequenceNumbersAndSendsAtOnce() = runTest {
        val port = FakeDatagramPort("198.51.100.2:60002")
        val peer = TestPeer()
        newTextConnection(port).use { connection ->
            connectPeer(port, peer, rttMs = 20)
            val sentBefore = port.sent.size
            val reopenBefore = port.reopenCount

            connection.roam()
            runCurrent()

            assertEquals(reopenBefore + 1, port.reopenCount)
            assertEquals(sentBefore + 1, port.sent.size)
            val sequences = port.sent.map { packet -> peer.open(packet).datagram.sequence }
            assertEquals((0L until port.sent.size.toLong()).toList(), sequences)
        }
    }

    @Test
    fun tenSecondsOfSilenceReopensTheSocketAndSendsAtOnce() = runTest {
        val port = FakeDatagramPort("198.51.100.3:60003")
        val peer = TestPeer()
        newTextConnection(port).use { _ ->
            connectPeer(port, peer, rttMs = 20)
            assertEquals(0, port.reopenCount)

            advanceTimeBy(9_999.milliseconds)
            runCurrent()
            assertEquals(0, port.reopenCount)

            advanceTimeBy(1.milliseconds)
            runCurrent()
            assertEquals(1, port.reopenCount)
            // Next silence roam happens 10 s later.
            advanceTimeBy(10.seconds)
            runCurrent()
            assertEquals(2, port.reopenCount)
        }
    }

    @Test
    fun parkStopsAllSendsDefersRoamAndUnparkOpensANewSocketAndSendsAtOnce() = runTest {
        val port = FakeDatagramPort("198.51.100.4:60004")
        val peer = TestPeer()
        newTextConnection(port).use { connection ->
            connectPeer(port, peer, rttMs = 20)
            connection.park(true)
            runCurrent()
            assertTrue(connection.isParked.value)

            val sentAtPark = port.sent.size
            val reopenAtPark = port.reopenCount

            // A roam while parked does not open a socket or send a datagram.
            connection.roam()
            // Server traffic while parked updates host state but triggers no ack send.
            port.deliver(peer.seal(fromState = 1uL, toState = 2uL, ackState = 1uL, events = hostText("bg")))
            advanceTimeBy(30.seconds)
            runCurrent()

            assertEquals(sentAtPark, port.sent.size)
            assertEquals(reopenAtPark, port.reopenCount)
            assertEquals("\$bg", connection.hostState.value)

            connection.park(false)
            runCurrent()

            assertFalse(connection.isParked.value)
            assertEquals(reopenAtPark + 1, port.reopenCount)
            assertEquals(sentAtPark + 1, port.sent.size)
            val ack = peer.open(port.sent.last()).instruction!!
            assertEquals(2uL, ack.ackState)
        }
    }

    @Test
    fun sendKeysWhileParkedWakesOnANewSocketAndParksAgainAfterAck() = runTest {
        val port = FakeDatagramPort("198.51.100.5:60005")
        val peer = TestPeer()
        newTextConnection(port).use { connection ->
            connectPeer(port, peer, rttMs = 20)
            connection.park(true)
            runCurrent()
            val reopenBefore = port.reopenCount
            val sentBefore = port.sent.size

            val eventIndex = assertNotNull(connection.sendKeys("ok\n".encodeToByteArray()))
            runCurrent()

            assertTrue(connection.isParked.value)
            assertEquals(reopenBefore + 1, port.reopenCount)
            assertTrue(port.sent.size > sentBefore)
            val sentInstruction = peer.open(port.sent.last()).instruction!!
            assertEquals(2uL, sentInstruction.toState)

            // Server acknowledges state 2. Connection returns to parked and sends nothing more.
            port.deliver(peer.seal(fromState = 1uL, toState = 2uL, ackState = 2uL, events = hostText("done")))
            runCurrent()
            assertEquals(eventIndex, connection.acknowledgedEventCount.value)
            val sentAfterAck = port.sent.size

            advanceTimeBy(20.seconds)
            runCurrent()
            assertEquals(sentAfterAck, port.sent.size)
        }
    }

    @Test
    fun sendKeysWhileParkedWithWaitForEchoAckStaysAwakeUntilEchoAck() = runTest {
        val port = FakeDatagramPort("198.51.100.6:60006")
        val peer = TestPeer()
        newTextConnection(port).use { connection ->
            connectPeer(port, peer, rttMs = 20)
            connection.park(true)
            runCurrent()

            val eventIndex = assertNotNull(connection.sendKeys("a".encodeToByteArray(), waitForEchoAck = true))
            runCurrent()
            // Server acknowledges transport state 2, but echo ack is still 1.
            port.deliver(peer.seal(fromState = 1uL, toState = 2uL, ackState = 2uL, events = listOf(HostEvent.EchoAck(1uL))))
            runCurrent()
            assertEquals(eventIndex, connection.acknowledgedEventCount.value)
            assertEquals(1uL, connection.echoAck.value)

            // Delayed ack still goes out because wake waits for echo ack.
            val sentBeforeDelay = port.sent.size
            advanceTimeBy(150.milliseconds)
            runCurrent()
            assertTrue(port.sent.size > sentBeforeDelay)

            // Now server sends echo ack for state 2. Session parks again.
            port.deliver(peer.seal(fromState = 2uL, toState = 3uL, ackState = 2uL, events = listOf(HostEvent.EchoAck(2uL))))
            runCurrent()
            assertEquals(2uL, connection.echoAck.value)
            assertEquals(eventIndex, connection.echoedEventCount.value)
            val sentAfterEcho = port.sent.size

            advanceTimeBy(15.seconds)
            runCurrent()
            assertEquals(sentAfterEcho, port.sent.size)
        }
    }

    @Test
    fun wakeStopsSendingAfterWakeTimeoutAndAcceptsRoamDuringWake() = runTest {
        val port = FakeDatagramPort("198.51.100.7:60007")
        val peer = TestPeer()
        newTextConnection(port, wakeTimeout = 10.seconds).use { connection ->
            connectPeer(port, peer, rttMs = 20)
            connection.park(true)
            runCurrent()

            assertNotNull(connection.sendKeys("x".encodeToByteArray()))
            runCurrent()
            val reopenAfterWake = port.reopenCount

            // Network becomes available during wake -> roam reopens at once.
            advanceTimeBy(2.seconds)
            connection.roam()
            runCurrent()
            assertEquals(reopenAfterWake + 1, port.reopenCount)
            assertFalse(connection.wakeTimedOut.value)

            // No server reply arrives before the 10 s limit -> stops sending and marks wakeTimedOut.
            advanceTimeBy(8.seconds)
            runCurrent()
            assertTrue(connection.wakeTimedOut.value)
            val sentAtLimit = port.sent.size

            advanceTimeBy(20.seconds)
            runCurrent()
            assertEquals(sentAtLimit, port.sent.size)
        }
    }

    @Test
    fun refreshSendsOneRowLessAndRestoresTargetSizeInANewUserState() = runTest {
        val port = FakeDatagramPort("198.51.100.8:60008")
        val peer = TestPeer()
        MoshConnection.open(
            port = port,
            key = TEST_KEY,
            initialColumns = 80,
            initialRows = 24,
            scope = this,
            terminal = MoshTerminal(),
            timeSource = testScheduler.timeSource,
        ).use { connection ->
            connectPeer(port, peer, rttMs = 20)
            advanceTimeBy(100.milliseconds)
            runCurrent()
            val sentBefore = port.sent.size

            connection.refresh()
            runCurrent()

            val probeInstruction = peer.open(port.sent.last()).instruction!!
            assertEquals(2uL, probeInstruction.toState)
            assertEquals(
                listOf(UserEvent.Resize(80, 23)),
                UserDiff.decode(probeInstruction.diff)!!.events,
            )
            assertTrue(port.sent.size > sentBefore)

            // Server acknowledges state 2 and sends HostEvent.Resize(80, 23).
            port.deliver(
                peer.seal(
                    fromState = 1uL,
                    toState = 2uL,
                    ackState = 2uL,
                    events = listOf(HostEvent.Resize(80, 23)),
                ),
            )
            advanceTimeBy(50.milliseconds)
            runCurrent()

            // Connection pushes (80, 24) in a strictly newer user state (state 3).
            val restoreInstruction = peer.open(port.sent.last()).instruction!!
            assertEquals(2uL, restoreInstruction.fromState)
            assertEquals(3uL, restoreInstruction.toState)
            assertEquals(
                listOf(UserEvent.Resize(80, 24)),
                UserDiff.decode(restoreInstruction.diff)!!.events,
            )
        }
    }

    @Test
    fun refreshOnSingleRowUsesTwoRowsAsProbeAndExplicitResizeCancelsRefresh() = runTest {
        val port = FakeDatagramPort("198.51.100.9:60009")
        val peer = TestPeer()
        newTextConnection(port, columns = 40, rows = 1).use { connection ->
            connectPeer(port, peer, rttMs = 20)
            advanceTimeBy(100.milliseconds)
            runCurrent()

            connection.refresh()
            runCurrent()
            val probe = peer.open(port.sent.last()).instruction!!
            assertEquals(listOf(UserEvent.Resize(40, 2)), UserDiff.decode(probe.diff)!!.events)

            // User resizes to 50x10 before the probe reply arrives; the old refresh must not overwrite 50x10.
            connection.resize(50, 10)
            advanceTimeBy(50.milliseconds)
            runCurrent()
            port.deliver(
                peer.seal(
                    fromState = 1uL,
                    toState = 2uL,
                    ackState = 3uL,
                    events = listOf(HostEvent.Resize(40, 2)),
                ),
            )
            advanceTimeBy(100.milliseconds)
            runCurrent()
            // Only the initial resize, the probe resize, and the explicit resize were pushed (no restore to 40x1).
            assertEquals(3L, connection.pushedEventCount.value)
            assertEquals(3uL, connection.acknowledgedState.value)
        }
    }

    @Test
    fun endStateSetsIsEndedAcknowledgesAtOnceAndRejectsLaterInput() = runTest {
        val port = FakeDatagramPort("198.51.100.11:60011")
        val peer = TestPeer()
        newTextConnection(port).use { connection ->
            connectPeer(port, peer, rttMs = 20)
            val sentBeforeEnd = port.sent.size

            port.deliver(
                peer.seal(
                    fromState = 1uL,
                    toState = SspTransport.END_STATE,
                    ackState = 1uL,
                    events = hostText("bye"),
                ),
            )
            runCurrent()

            assertTrue(connection.isEnded.value)
            assertEquals(SspTransport.END_STATE, connection.hostStateNumber.value)
            assertEquals("\$bye", connection.hostState.value)
            assertEquals(sentBeforeEnd + 1, port.sent.size)
            assertEquals(SspTransport.END_STATE, peer.open(port.sent.last()).instruction!!.ackState)
            assertNull(connection.sendKeys("late".encodeToByteArray()))
            assertNull(connection.resize(80, 24))

            // Duplicate end state gets an ack again.
            port.deliver(
                peer.seal(
                    fromState = 1uL,
                    toState = SspTransport.END_STATE,
                    ackState = 1uL,
                    events = hostText("bye"),
                ),
            )
            runCurrent()
            assertEquals(sentBeforeEnd + 2, port.sent.size)
            assertEquals(SspTransport.END_STATE, peer.open(port.sent.last()).instruction!!.ackState)
        }
    }

    @Test
    fun transientReopenFailureDoesNotStopTheConnection() = runTest {
        val port = FakeDatagramPort("198.51.100.12:60012")
        val peer = TestPeer()
        newTextConnection(port).use { connection ->
            connectPeer(port, peer, rttMs = 20)
            port.failNextReopen = true
            connection.roam()
            runCurrent()
            assertFalse(connection.isClosed)

            // Connection still works after the failed reopen.
            val index = assertNotNull(connection.sendKeys("z".encodeToByteArray()))
            advanceTimeBy(100.milliseconds)
            runCurrent()
            val last = peer.open(port.sent.last())
            assertEquals("z", last.keysText)
            assertEquals(2L, index)
        }
    }

    private fun TestScope.newTextConnection(
        port: FakeDatagramPort,
        columns: Int = 80,
        rows: Int = 24,
        wakeTimeout: kotlin.time.Duration = MoshConnection.DEFAULT_WAKE_TIMEOUT,
    ): MoshConnection<String> = MoshConnection(
        port = port,
        cipher = MoshCipher(TEST_KEY),
        initialState = "",
        initialColumns = columns,
        initialRows = rows,
        scope = this,
        timeSource = testScheduler.timeSource,
        wakeTimeout = wakeTimeout,
    ) { text, events ->
        text + events.filterIsInstance<HostEvent.HostBytes>()
            .joinToString("") { event -> event.bytes.decodeToString() }
    }

    private fun TestScope.connectPeer(port: FakeDatagramPort, peer: TestPeer, rttMs: Long) {
        runCurrent()
        val first = peer.open(port.sent.first())
        advanceTimeBy(rttMs.milliseconds)
        port.deliver(
            peer.seal(
                fromState = 0uL,
                toState = 1uL,
                ackState = 1uL,
                events = hostText("$"),
                timestamp = 500,
                timestampReply = first.datagram.timestamp,
            ),
        )
        runCurrent()
    }

    private class FakeDatagramPort(override val remoteAddress: String) : DatagramPort {
        private val channel = Channel<ByteArray>(Channel.UNLIMITED)
        override val incoming: ReceiveChannel<ByteArray> = channel
        val sent = mutableListOf<ByteArray>()
        var reopenCount = 0
            private set
        var failNextReopen = false
        var closed = false
            private set

        fun deliver(packets: List<ByteArray>) {
            for (packet in packets) {
                channel.trySend(packet)
            }
        }

        override suspend fun send(datagram: ByteArray) {
            if (!closed) sent += datagram
        }

        override suspend fun reopen() {
            if (closed) return
            if (failNextReopen) {
                failNextReopen = false
                throw DatagramPortException("Simulated socket bind failure.")
            }
            reopenCount++
        }

        override fun close() {
            closed = true
            channel.close()
        }
    }
}
