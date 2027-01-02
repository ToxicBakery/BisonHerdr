package com.toxicbakery.app.bison.service

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Tests that [NetworkEventQueue] handles the network events one at a time and in order, with each event carrying its
 * optional `Network` handle.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkEventQueueTest {

    private val queue = NetworkEventQueue()

    @Test
    fun eachEventStartsAfterTheEventBeforeItEnds() = runTest {
        val log = mutableListOf<String>()
        backgroundScope.launch {
            queue.run(
                handle = { event ->
                    log += "start ${event::class.simpleName}"
                    // A liveness check after onAvailable takes time.
                    if (event is NetworkEventQueue.Event.Available) delay(CHECK_MS)
                    log += "end ${event::class.simpleName}"
                },
                onError = { _, error -> throw AssertionError(error) },
            )
        }

        queue.send(NetworkEventQueue.Event.Available())
        queue.send(NetworkEventQueue.Event.Lost())
        queue.send(NetworkEventQueue.Event.LinkPropertiesChanged())
        runCurrent()
        assertEquals(listOf("start Available"), log)

        advanceTimeBy(CHECK_MS)
        runCurrent()

        assertEquals(
            listOf(
                "start Available",
                "end Available",
                "start Lost",
                "end Lost",
                "start LinkPropertiesChanged",
                "end LinkPropertiesChanged",
            ),
            log,
        )
    }

    @Test
    fun anEventThatFailsDoesNotStopTheQueue() = runTest {
        val handled = mutableListOf<NetworkEventQueue.Event>()
        val errors = mutableListOf<NetworkEventQueue.Event>()
        backgroundScope.launch {
            queue.run(
                handle = { event ->
                    if (event is NetworkEventQueue.Event.Lost) throw IOException("The socket did not close")
                    handled += event
                },
                onError = { event, _ -> errors += event },
            )
        }

        val lost = NetworkEventQueue.Event.Lost()
        val available = NetworkEventQueue.Event.Available()
        queue.send(lost)
        queue.send(available)
        runCurrent()

        assertEquals(listOf<NetworkEventQueue.Event>(lost), errors)
        assertEquals(listOf<NetworkEventQueue.Event>(available), handled)
        assertNull(available.network)
    }

    private companion object {
        const val CHECK_MS = 3_000L
    }
}
