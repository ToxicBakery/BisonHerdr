package com.toxicbakery.app.bison.mosh.ssp

import kotlinx.coroutines.channels.ReceiveChannel

/**
 * One UDP endpoint to a `mosh-server`.
 *
 * [incoming] delivers each received datagram in arrival order. [reopen] opens a new local socket with a new local
 * port and closes the old socket. [incoming] stays open across [reopen] and closes on [close].
 */
interface DatagramPort : AutoCloseable {

    /** The remote address of the server as `host:port`, for log and error messages. */
    val remoteAddress: String

    /** The channel of received datagrams from the server, in arrival order. */
    val incoming: ReceiveChannel<ByteArray>

    /** Sends one sealed [datagram] to the server. */
    suspend fun send(datagram: ByteArray)

    /** Opens a new local socket with a new local port and closes the old socket. Throws [DatagramPortException] on failure. */
    suspend fun reopen()

    /** Closes the active socket and stops [incoming]. */
    override fun close()
}

/** Indicates that a [DatagramPort] operation failed because of a socket error. */
class DatagramPortException(message: String, cause: Throwable? = null) : Exception(message, cause)
