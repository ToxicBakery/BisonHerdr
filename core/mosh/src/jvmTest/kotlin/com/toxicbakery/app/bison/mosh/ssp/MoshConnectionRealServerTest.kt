package com.toxicbakery.app.bison.mosh.ssp

import com.toxicbakery.app.bison.mosh.wire.MoshServerFixture
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createTempFile
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readText
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Real `mosh-server` tests 1 to 7 of decision 7 for [MoshConnection] and [JvmDatagramPort].
 */
class MoshConnectionRealServerTest {

    /** Real-server test 1: handshake, measured RTT, socket binder, and SO_RCVBUF value. */
    @Test
    fun handshakeReturnsConnectedWithMeasuredRttAndConfiguresSocket() = runRealTest { scope ->
        MoshServerFixture.start("sh", "-c", "printf 'HELLO-MOSH\n' && exec cat").use { server ->
            val boundCount = AtomicInteger(0)
            val grantedBuffer = AtomicInteger(0)
            val port = JvmDatagramPort(
                remote = server.address,
                socketBinder = { boundCount.incrementAndGet() },
                onReceiveBufferSize = { _, actual -> grantedBuffer.set(actual) },
            )
            MoshConnection.open(port, server.key, initialColumns = 60, initialRows = 12, scope = scope)
                .use { connection ->
                    val result = assertIs<MoshConnectResult.Connected>(connection.awaitConnected())
                    assertEquals(1, boundCount.get())
                    assertTrue(grantedBuffer.get() > 0)
                    assertEquals(grantedBuffer.get(), port.actualReceiveBufferSize)
                    assertNotNull(result.firstRttMs)
                    assertNotNull(connection.lastContactAtMs.value)

                    val screen = withTimeout(TIMEOUT) {
                        connection.hostState.first { current -> current.text().contains("HELLO-MOSH") }
                    }
                    assertEquals(60, screen.columns)
                    assertEquals(12, screen.rows)
                }
        }
    }

    /** Real-server test 2a: keys typed into a shell show echo output on the screen. */
    @Test
    fun keysShowEchoOutputOnTheMoshScreen() = runRealTest { scope ->
        MoshServerFixture.start("sh").use { server ->
            val port = JvmDatagramPort(server.address)
            MoshConnection.open(port, server.key, initialColumns = 80, initialRows = 24, scope = scope)
                .use { connection ->
                    assertIs<MoshConnectResult.Connected>(connection.awaitConnected())
                    assertNotNull(connection.sendKeys("echo BISON-ECHO-OK\n".encodeToByteArray()))
                    val screen = withTimeout(TIMEOUT) {
                        connection.hostState.first { current ->
                            current.text().lines().any { line -> line.trim() == "BISON-ECHO-OK" }
                        }
                    }
                    assertContains(screen.text(), "BISON-ECHO-OK")
                }
        }
    }

    /** Real-server test 2b: under packet loss and duplication, each key event arrives once. */
    @Test
    fun keysUnderLossAndDuplicationReachTheProgramExactlyOnce() = runRealTest { scope ->
        val output = createTempFile("bison-conn-loss", ".txt")
        val typed = StringBuilder()
        try {
            MoshServerFixture.start("sh", "-c", RAW_CAT, "sh", "$output").use { server ->
                val inner = JvmDatagramPort(server.address)
                val lossy = LossyDatagramPort(inner, lossRate = 0.25, duplicateRate = 0.25, seed = 11, scope = scope)
                val random = Random(19)
                MoshConnection.open(lossy, server.key, initialColumns = 80, initialRows = 24, scope = scope)
                    .use { connection ->
                        assertIs<MoshConnectResult.Connected>(connection.awaitConnected())
                        withTimeout(TIMEOUT) {
                            connection.hostState.first { screen -> screen.text().contains(READY) }
                        }
                        var lastIndex = 0L
                        repeat(45) {
                            val chunk = buildString {
                                repeat(random.nextInt(2, 20)) { append('a' + random.nextInt(26)) }
                            }
                            typed.append(chunk)
                            lastIndex = assertNotNull(connection.sendKeys(chunk.encodeToByteArray()))
                            delay(random.nextLong(5, 35).milliseconds)
                        }
                        withTimeout(LOSS_TIMEOUT) {
                            connection.echoedEventCount.first { count -> count >= lastIndex }
                        }
                        assertTrue(
                            lossy.droppedCount.get() > 0,
                            "dropped=${lossy.droppedCount.get()}, duplicated=${lossy.duplicatedCount.get()}",
                        )
                        assertTrue(
                            lossy.duplicatedCount.get() > 0,
                            "dropped=${lossy.droppedCount.get()}, duplicated=${lossy.duplicatedCount.get()}",
                        )
                        // Give cat time to flush the final bytes to disk.
                        delay(250.milliseconds)
                    }
            }
            assertEquals(typed.toString(), output.readText())
        } finally {
            output.deleteIfExists()
        }
    }

    /** Real-server test 3: resize to a new size and refresh() both produce a full paint. */
    @Test
    fun resizeAndRefreshEachProduceAFullPaint() = runRealTest { scope ->
        MoshServerFixture.start("sh").use { server ->
            val port = JvmDatagramPort(server.address)
            MoshConnection.open(port, server.key, initialColumns = 80, initialRows = 24, scope = scope)
                .use { connection ->
                    assertIs<MoshConnectResult.Connected>(connection.awaitConnected())
                    assertNotNull(connection.sendKeys("echo BISON-KEEP-TEXT\n".encodeToByteArray()))
                    withTimeout(TIMEOUT) {
                        connection.hostState.first { screen ->
                            screen.text().lines().any { line -> line.trim() == "BISON-KEEP-TEXT" }
                        }
                    }

                    // Resize to a new size.
                    assertNotNull(connection.resize(64, 16))
                    val resized = withTimeout(TIMEOUT) {
                        connection.hostState.first { screen -> screen.columns == 64 && screen.rows == 16 }
                    }
                    assertContains(resized.text(), "BISON-KEEP-TEXT")
                    assertNotNull(connection.sendKeys("stty size\n".encodeToByteArray()))
                    withTimeout(TIMEOUT) {
                        connection.hostState.first { screen -> screen.text().contains("16 64") }
                    }

                    // Refresh pane: transitions through (64, 15) and returns to (64, 16) in a new user state.
                    val seenSizes = mutableListOf<Pair<Int, Int>>()
                    val watcher = scope.launch {
                        connection.hostState.collect { screen ->
                            val size = screen.columns to screen.rows
                            if (seenSizes.lastOrNull() != size) seenSizes += size
                        }
                    }
                    val stateBeforeRefresh = connection.hostStateNumber.value
                    connection.refresh()
                    withTimeout(TIMEOUT) {
                        connection.hostState.first { screen ->
                            screen.columns == 64 &&
                                screen.rows == 16 &&
                                connection.hostStateNumber.value > stateBeforeRefresh &&
                                (64 to 15) in seenSizes
                        }
                    }
                    watcher.cancel()
                    assertContains(seenSizes, 64 to 15)
                    assertEquals(64 to 16, seenSizes.last())
                    assertContains(connection.hostState.value.text(), "BISON-KEEP-TEXT")
                }
        }
    }

    /** Real-server test 4a: a socket change opens a new local UDP port and output continues. */
    @Test
    fun roamOpensANewLocalPortAndOutputContinues() = runRealTest { scope ->
        MoshServerFixture.start("sh").use { server ->
            val port = JvmDatagramPort(server.address)
            MoshConnection.open(port, server.key, initialColumns = 80, initialRows = 24, scope = scope)
                .use { connection ->
                    assertIs<MoshConnectResult.Connected>(connection.awaitConnected())
                    assertNotNull(connection.sendKeys("echo BEFORE-ROAM\n".encodeToByteArray()))
                    withTimeout(TIMEOUT) {
                        connection.hostState.first { screen ->
                            screen.text().lines().any { line -> line.trim() == "BEFORE-ROAM" }
                        }
                    }

                    val oldPort = assertNotNull(port.localPort)
                    val sentBefore = connection.sentDatagramCount.value
                    connection.roam()

                    val newPort = assertNotNull(port.localPort)
                    assertNotEquals(oldPort, newPort)
                    assertTrue(connection.sentDatagramCount.value > sentBefore)

                    assertNotNull(connection.sendKeys("echo AFTER-ROAM\n".encodeToByteArray()))
                    withTimeout(TIMEOUT) {
                        connection.hostState.first { screen ->
                            screen.text().lines().any { line -> line.trim() == "AFTER-ROAM" }
                        }
                    }
                }
        }
    }

    /** Real-server test 4b: output continues when a local UDP relay changes its source port. */
    @Test
    fun outputContinuesWhenALocalUdpRelayChangesItsSourcePort() = runRealTest { scope ->
        MoshServerFixture.start("sh").use { server ->
            UdpRelay(server.address).use { relay ->
                val port = JvmDatagramPort(relay.listenAddress)
                MoshConnection.open(port, server.key, initialColumns = 80, initialRows = 24, scope = scope)
                    .use { connection ->
                        assertIs<MoshConnectResult.Connected>(connection.awaitConnected())
                        assertNotNull(connection.sendKeys("echo RELAY-ONE\n".encodeToByteArray()))
                        withTimeout(TIMEOUT) {
                            connection.hostState.first { screen ->
                                screen.text().lines().any { line -> line.trim() == "RELAY-ONE" }
                            }
                        }

                        val oldRelayPort = relay.upstreamPort
                        relay.switchUpstreamPort()
                        assertNotEquals(oldRelayPort, relay.upstreamPort)

                        assertNotNull(connection.sendKeys("echo RELAY-TWO\n".encodeToByteArray()))
                        withTimeout(TIMEOUT) {
                            connection.hostState.first { screen ->
                                screen.text().lines().any { line -> line.trim() == "RELAY-TWO" }
                            }
                        }
                    }
            }
        }
    }

    /** Real-server test 5: a port that drops all datagrams fails connect after 3 s with the reason. */
    @Test
    fun blockedUdpFailsConnectAfterThreeSecondsWithReason() = runRealTest { scope ->
        MoshServerFixture.start("sh", "-c", "exec cat").use { server ->
            val blockingPort = BlockingDatagramPort("127.0.0.1:${server.port}")
            val start = TimeSource.Monotonic.markNow()
            MoshConnection.open(blockingPort, server.key, initialColumns = 80, initialRows = 24, scope = scope)
                .use { connection ->
                    val result = assertIs<MoshConnectResult.TimedOut>(connection.awaitConnected())
                    val elapsed = start.elapsedNow()
                    assertTrue(elapsed >= 2900.milliseconds, "timed out too early: $elapsed")
                    assertTrue(elapsed < 5.seconds, "timed out too late: $elapsed")
                    assertEquals(
                        "No UDP reply from 127.0.0.1:${server.port} in 3 s. The network can block UDP.",
                        result.reason,
                    )
                    assertNull(connection.lastContactAtMs.value)
                    assertTrue(blockingPort.sentCount.get() >= 10, "sent ${blockingPort.sentCount.get()}")
                }
        }
    }

    /** Real-server test 6a: silence for 2 s while parked, then unpark on a new socket resumes replies. */
    @Test
    fun silenceWhileParkedAndUnparkOnANewSocketResumesReplies() = runRealTest { scope ->
        MoshServerFixture.start(
            "sh",
            "-c",
            "i=0; while :; do i=\$((i+1)); echo \"TICK-\$i\"; sleep 0.25; done",
        ).use { server ->
            val port = JvmDatagramPort(server.address)
            MoshConnection.open(port, server.key, initialColumns = 80, initialRows = 24, scope = scope)
                .use { connection ->
                    assertIs<MoshConnectResult.Connected>(connection.awaitConnected())
                    withTimeout(TIMEOUT) {
                        connection.hostState.first { screen -> screen.text().contains("TICK-1") }
                    }

                    val portBeforePark = assertNotNull(port.localPort)
                    connection.park(true)
                    val sentAtPark = connection.sentDatagramCount.value
                    delay(2.seconds)
                    assertEquals(sentAtPark, connection.sentDatagramCount.value)

                    val stateBeforeUnpark = connection.hostStateNumber.value
                    connection.park(false)
                    assertNotEquals(portBeforePark, port.localPort)

                    withTimeout(TIMEOUT) {
                        connection.hostStateNumber.first { number -> number > stateBeforeUnpark }
                    }
                    val contactAfterUnpark = assertNotNull(connection.lastContactAtMs.value)
                    assertTrue(contactAfterUnpark >= 2000L)
                }
        }
    }

    /** Real-server test 6b: a key sent while parked wakes the session on a new socket and parks again after an ack. */
    @Test
    fun sendKeysWhileParkedDeliversInputAndParksAgain() = runRealTest { scope ->
        val output = createTempFile("bison-conn-wake", ".txt")
        try {
            MoshServerFixture.start("sh", "-c", RAW_CAT, "sh", "$output").use { server ->
                val port = JvmDatagramPort(server.address)
                MoshConnection.open(port, server.key, initialColumns = 80, initialRows = 24, scope = scope)
                    .use { connection ->
                        assertIs<MoshConnectResult.Connected>(connection.awaitConnected())
                        withTimeout(TIMEOUT) {
                            connection.hostState.first { screen -> screen.text().contains(READY) }
                        }

                        connection.park(true)
                        val portWhileParked = assertNotNull(port.localPort)
                        delay(500.milliseconds)

                        val wakeIndex = assertNotNull(
                            connection.sendKeys("WAKE-OK".encodeToByteArray(), waitForEchoAck = true),
                        )
                        assertNotEquals(portWhileParked, port.localPort)
                        withTimeout(TIMEOUT) {
                            connection.echoedEventCount.first { count -> count >= wakeIndex }
                        }
                        assertTrue(connection.isParked.value)
                        val sentAfterWake = connection.sentDatagramCount.value
                        delay(1500.milliseconds)
                        assertEquals(sentAfterWake, connection.sentDatagramCount.value)
                    }
            }
            assertEquals("WAKE-OK", output.readText())
        } finally {
            output.deleteIfExists()
        }
    }

    /** Real-server test 7: `exit` in the shell gives the end state and stops the server at once. */
    @Test
    fun exitInShellGivesTheEndStateAndStopsTheServer() = runRealTest { scope ->
        MoshServerFixture.start("sh").use { server ->
            val port = JvmDatagramPort(server.address)
            MoshConnection.open(port, server.key, initialColumns = 80, initialRows = 24, scope = scope)
                .use { connection ->
                    assertIs<MoshConnectResult.Connected>(connection.awaitConnected())
                    assertNotNull(connection.sendKeys("exit\n".encodeToByteArray()))
                    withTimeout(TIMEOUT) {
                        connection.isEnded.first { ended -> ended }
                    }
                    assertEquals(SspTransport.END_STATE, connection.hostStateNumber.value)
                    val endedAt = TimeSource.Monotonic.markNow()
                    withTimeout(1500.milliseconds) {
                        while (!server.isStopped) delay(25.milliseconds)
                    }
                    assertTrue(endedAt.elapsedNow() < 1500.milliseconds)
                }
        }
    }

    private fun runRealTest(block: suspend (CoroutineScope) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            block(scope)
        } finally {
            scope.cancel()
        }
    }

    /** A [DatagramPort] that drops all sent packets and delivers no received packets. */
    private class BlockingDatagramPort(override val remoteAddress: String) : DatagramPort {
        private val channel = Channel<ByteArray>(Channel.RENDEZVOUS)
        override val incoming: ReceiveChannel<ByteArray> = channel
        val sentCount = AtomicInteger(0)

        override suspend fun send(datagram: ByteArray) {
            sentCount.incrementAndGet()
        }

        override suspend fun reopen() = Unit

        override fun close() {
            channel.close()
        }
    }

    /** Wraps a [DatagramPort] to randomly drop and duplicate datagrams in both directions. */
    private class LossyDatagramPort(
        private val delegate: DatagramPort,
        private val lossRate: Double,
        private val duplicateRate: Double,
        seed: Int,
        scope: CoroutineScope,
    ) : DatagramPort {
        private val random = Random(seed)
        private val channel = Channel<ByteArray>(Channel.UNLIMITED)
        override val remoteAddress: String = delegate.remoteAddress
        override val incoming: ReceiveChannel<ByteArray> = channel
        val droppedCount = AtomicInteger(0)
        val duplicatedCount = AtomicInteger(0)

        private val forwardJob = scope.launch {
            for (packet in delegate.incoming) {
                if (nextDouble() < lossRate) {
                    droppedCount.incrementAndGet()
                    continue
                }
                channel.trySend(packet)
                if (nextDouble() < duplicateRate) {
                    duplicatedCount.incrementAndGet()
                    channel.trySend(packet.copyOf())
                }
            }
            channel.close()
        }

        override suspend fun send(datagram: ByteArray) {
            if (nextDouble() < lossRate) {
                droppedCount.incrementAndGet()
                return
            }
            delegate.send(datagram)
            if (nextDouble() < duplicateRate) {
                duplicatedCount.incrementAndGet()
                delegate.send(datagram.copyOf())
            }
        }

        override suspend fun reopen() = delegate.reopen()

        override fun close() {
            forwardJob.cancel()
            delegate.close()
            channel.close()
        }

        @Synchronized
        private fun nextDouble(): Double = random.nextDouble()
    }

    /** Local UDP relay on 127.0.0.1 that can switch its server-facing source port mid-session. */
    private class UdpRelay(private val serverAddress: InetSocketAddress) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        private val clientSocket = DatagramSocket(0, LOOPBACK)
        private val clientAddress = AtomicReference<InetSocketAddress?>(null)
        private val upstreamSocket = AtomicReference<DatagramSocket>()

        val listenAddress: InetSocketAddress = InetSocketAddress(LOOPBACK, clientSocket.localPort)
        val upstreamPort: Int get() = upstreamSocket.get().localPort

        init {
            openUpstreamSocket()
            startClientReader()
        }

        fun switchUpstreamPort() {
            val previous = openUpstreamSocket()
            previous?.close()
        }

        private fun openUpstreamSocket(): DatagramSocket? {
            val next = DatagramSocket(0, LOOPBACK)
            val previous = upstreamSocket.getAndSet(next)
            val thread = Thread(
                { readFromServer(next) },
                "bison-udp-relay-upstream-${next.localPort}",
            )
            thread.isDaemon = true
            thread.start()
            return previous
        }

        private fun startClientReader() {
            val thread = Thread(
                {
                    val buffer = ByteArray(MAX_UDP_BYTES)
                    val packet = DatagramPacket(buffer, buffer.size)
                    while (!closed.get()) {
                        packet.setData(buffer, 0, buffer.size)
                        try {
                            clientSocket.receive(packet)
                        } catch (_: SocketException) {
                            break
                        } catch (_: IOException) {
                            if (closed.get()) break
                            continue
                        }
                        clientAddress.set(InetSocketAddress(packet.address, packet.port))
                        val payload = buffer.copyOf(packet.length)
                        try {
                            upstreamSocket.get().send(DatagramPacket(payload, payload.size, serverAddress))
                        } catch (_: IOException) {
                            // Upstream socket switched during send.
                        }
                    }
                },
                "bison-udp-relay-client-${clientSocket.localPort}",
            )
            thread.isDaemon = true
            thread.start()
        }

        private fun readFromServer(socket: DatagramSocket) {
            val buffer = ByteArray(MAX_UDP_BYTES)
            val packet = DatagramPacket(buffer, buffer.size)
            while (!closed.get() && upstreamSocket.get() === socket) {
                packet.setData(buffer, 0, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketException) {
                    break
                } catch (_: IOException) {
                    if (closed.get() || upstreamSocket.get() !== socket) break
                    continue
                }
                val target = clientAddress.get() ?: continue
                val payload = buffer.copyOf(packet.length)
                try {
                    clientSocket.send(DatagramPacket(payload, payload.size, target))
                } catch (_: IOException) {
                    // Client socket closed.
                }
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            clientSocket.close()
            upstreamSocket.getAndSet(null)?.close()
        }
    }

    private companion object {
        const val READY = "BISON-READY"
        const val RAW_CAT = "stty raw -echo && printf $READY && exec cat > \"$1\""
        const val MAX_UDP_BYTES = 65_536
        val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")
        val TIMEOUT: Duration = 10.seconds
        val LOSS_TIMEOUT: Duration = 20.seconds
    }
}
