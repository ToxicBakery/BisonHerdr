package com.toxicbakery.app.bison.mosh.ssp

import com.toxicbakery.logging.Arbor
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.withContext

/**
 * A [DatagramPort] backed by a plain [DatagramSocket] and a dedicated reader thread (decision 2).
 *
 * Each open socket asks for [requestedReceiveBufferBytes] (8 MiB by default) on `SO_RCVBUF` and logs the size that
 * the system gives. The dedicated reader thread drains the kernel buffer into a bounded channel so that a large
 * multi-fragment paint arrives complete (black-box fact 11).
 *
 * Android passes a [socketBinder] that calls `Network.bindSocket` on each new socket.
 */
class JvmDatagramPort(
    private val remote: InetSocketAddress,
    private val socketBinder: (DatagramSocket) -> Unit = {},
    private val requestedReceiveBufferBytes: Int = REQUESTED_RECEIVE_BUFFER_BYTES,
    private val onReceiveBufferSize: (requested: Int, actual: Int) -> Unit = { _, _ -> },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : DatagramPort {

    constructor(
        host: String,
        port: Int,
        socketBinder: (DatagramSocket) -> Unit = {},
        requestedReceiveBufferBytes: Int = REQUESTED_RECEIVE_BUFFER_BYTES,
        onReceiveBufferSize: (requested: Int, actual: Int) -> Unit = { _, _ -> },
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        remote = InetSocketAddress(InetAddress.getByName(host), port),
        socketBinder = socketBinder,
        requestedReceiveBufferBytes = requestedReceiveBufferBytes,
        onReceiveBufferSize = onReceiveBufferSize,
        ioDispatcher = ioDispatcher,
    )

    private val lock = Any()
    private val incomingChannel = Channel<ByteArray>(
        capacity = INCOMING_CHANNEL_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    @Volatile
    private var activeSocket: DatagramSocket? = null

    @Volatile
    private var closed = false

    /** The `SO_RCVBUF` size in bytes that the system gave to the newest socket. */
    @Volatile
    var actualReceiveBufferSize: Int = 0
        private set

    /** The local UDP port of the active socket, or null after [close]. */
    val localPort: Int?
        get() = activeSocket?.localPort?.takeIf { port -> port > 0 }

    override val remoteAddress: String = formatRemoteAddress(remote)

    override val incoming: ReceiveChannel<ByteArray> = incomingChannel

    init {
        require(requestedReceiveBufferBytes > 0) {
            "The receive buffer size $requestedReceiveBufferBytes is not positive."
        }
        try {
            val initialSocket = openConfiguredSocket()
            activeSocket = initialSocket
            startReaderThread(initialSocket)
        } catch (error: Throwable) {
            closed = true
            incomingChannel.close()
            throw error
        }
    }

    override suspend fun send(datagram: ByteArray) {
        if (closed) return
        val socket = activeSocket ?: return
        withContext(ioDispatcher) {
            if (closed) return@withContext
            try {
                socket.send(DatagramPacket(datagram, datagram.size, remote))
            } catch (_: SocketException) {
                // The socket closed during reopen or close. SSP sends the diff again.
            } catch (_: IOException) {
                // A transient send error on a network change. SSP sends the diff again.
            } catch (_: SecurityException) {
                // Local network permission can change while a socket is open. SSP handles the silence.
            }
        }
    }

    override suspend fun reopen() {
        if (closed) return
        try {
            withContext(ioDispatcher) {
                if (closed) return@withContext
                val nextSocket = openConfiguredSocket()
                val previous: DatagramSocket?
                synchronized(lock) {
                    if (closed) {
                        nextSocket.close()
                        return@withContext
                    }
                    previous = activeSocket
                    activeSocket = nextSocket
                    startReaderThread(nextSocket)
                }
                previous?.close()
            }
        } catch (error: IOException) {
            throw DatagramPortException("Could not open a new UDP socket for $remoteAddress.", error)
        } catch (error: SecurityException) {
            throw DatagramPortException("Could not bind a new UDP socket for $remoteAddress.", error)
        }
    }

    override fun close() {
        val previous: DatagramSocket?
        synchronized(lock) {
            if (closed) return
            closed = true
            previous = activeSocket
            activeSocket = null
        }
        previous?.close()
        incomingChannel.close()
    }

    private fun openConfiguredSocket(): DatagramSocket {
        val socket = DatagramSocket()
        try {
            socketBinder(socket)
            socket.receiveBufferSize = requestedReceiveBufferBytes
            val granted = socket.receiveBufferSize
            actualReceiveBufferSize = granted
            onReceiveBufferSize(requestedReceiveBufferBytes, granted)
            log.d {
                "Mosh UDP socket for $remoteAddress: requested SO_RCVBUF $requestedReceiveBufferBytes bytes, " +
                    "granted $granted bytes."
            }
            return socket
        } catch (error: Throwable) {
            socket.close()
            throw error
        }
    }

    private fun startReaderThread(socket: DatagramSocket) {
        val threadId = nextThreadId.getAndIncrement()
        val reader = Thread(
            { readLoop(socket) },
            "bison-mosh-udp-read-$threadId",
        )
        reader.isDaemon = true
        reader.start()
    }

    private fun readLoop(socket: DatagramSocket) {
        val buffer = ByteArray(MAX_UDP_PAYLOAD_BYTES)
        val packet = DatagramPacket(buffer, buffer.size)
        while (!closed && activeSocket === socket) {
            packet.setData(buffer, 0, buffer.size)
            try {
                socket.receive(packet)
            } catch (_: SocketException) {
                break
            } catch (_: IOException) {
                if (closed || activeSocket !== socket) break
                continue
            }
            val length = packet.length
            if (length > 0) {
                incomingChannel.trySend(buffer.copyOf(length))
            }
        }
    }

    companion object {
        /** The receive buffer size requested on each socket: 8 MiB (decision 2 and decision 4). */
        const val REQUESTED_RECEIVE_BUFFER_BYTES: Int = 8 * 1024 * 1024

        /** The channel capacity between the reader thread and the connection loop. */
        const val INCOMING_CHANNEL_CAPACITY: Int = 2048

        private const val MAX_UDP_PAYLOAD_BYTES = 65_536
        private val nextThreadId = AtomicLong(1)
        private val log = Arbor.tag("JvmDatagramPort")

        private fun formatRemoteAddress(address: InetSocketAddress): String {
            val resolved = address.address
            val host = resolved?.hostAddress ?: address.hostString
            return if (resolved is Inet6Address || host.contains(':')) {
                "[$host]:${address.port}"
            } else {
                "$host:${address.port}"
            }
        }
    }
}
