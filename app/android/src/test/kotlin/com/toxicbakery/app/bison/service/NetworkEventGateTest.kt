package com.toxicbakery.app.bison.service

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Tests that [NetworkEventGate] skips network events until the SSH transport runs. */
class NetworkEventGateTest {

    @Test
    fun ignoresNetworkEventsBeforeTransportStarts() {
        val gate = NetworkEventGate()
        var handled = 0

        assertFalse(gate.isTransportActive)
        assertFalse(gate.ifTransportActive { handled++ })
        assertFalse(gate.ifTransportActive { handled++ })
        assertEquals(0, handled)
    }

    @Test
    fun deliversNetworkEventsAfterTransportStarts() {
        val gate = NetworkEventGate()
        var handled = 0

        gate.markTransportActive()

        assertTrue(gate.isTransportActive)
        assertTrue(gate.ifTransportActive { handled++ })
        assertTrue(gate.ifTransportActive { handled++ })
        assertEquals(2, handled)
    }
}
