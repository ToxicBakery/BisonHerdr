package com.toxicbakery.app.bison.service

import android.net.Network
import kotlinx.coroutines.channels.Channel

/**
 * Keeps the network events of `ConnectivityManager.NetworkCallback` in order, so that [run] handles them one at a
 * time.
 *
 * Each event carries the [Network] handle from Android so that the transport can key UDP failure memory by network
 * and bind Mosh UDP sockets with `Network.bindSocket` (decision 6).
 */
internal class NetworkEventQueue {

    /** A change of the default network, with the optional Android [Network] handle. */
    sealed interface Event {
        val network: Network?

        data class Available(override val network: Network? = null) : Event
        data class LinkPropertiesChanged(override val network: Network? = null) : Event
        data class Lost(override val network: Network? = null) : Event
    }

    private val events = Channel<Event>(Channel.UNLIMITED)

    /** Adds [event] to the queue. It does not wait. */
    fun send(event: Event) {
        events.trySend(event)
    }

    /**
     * Handles each event with [handle], one at a time and in order, until the coroutine is cancelled. When [handle]
     * fails, [onError] gets the error, and the next event follows.
     */
    suspend fun run(handle: suspend (Event) -> Unit, onError: (Event, Throwable) -> Unit) {
        for (event in events) {
            val error = runCatching { handle(event) }.exceptionOrNull() ?: continue
            rethrowIfCancelled(error)
            onError(event, error)
        }
    }
}
