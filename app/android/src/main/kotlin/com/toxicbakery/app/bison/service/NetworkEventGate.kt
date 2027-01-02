package com.toxicbakery.app.bison.service

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Delays network event delivery to the SSH transport until the app uses the transport for the first time.
 *
 * `ConnectivityManager` sends an initial `onAvailable` event right after `registerDefaultNetworkCallback`. Before
 * the first SSH request, the transport has no active machine, so it does not need that event. This gate avoids
 * eager creation of the SSH, Keystore, and known-hosts graph at cold start.
 */
internal class NetworkEventGate {

    private val transportActive = AtomicBoolean(false)

    /** Returns true after [markTransportActive] ran at least once. */
    val isTransportActive: Boolean
        get() = transportActive.get()

    /** Marks the SSH transport as active so all later network events reach it. */
    fun markTransportActive() {
        transportActive.set(true)
    }

    /** Runs [action] only after [markTransportActive] ran. Returns true when [action] ran. */
    inline fun ifTransportActive(action: () -> Unit): Boolean {
        if (!transportActive.get()) return false
        action()
        return true
    }
}
