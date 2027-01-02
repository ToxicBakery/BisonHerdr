package com.toxicbakery.app.bison.ssh

import android.net.Network
import java.net.DatagramSocket

/**
 * Network identity and UDP socket bind action for Mosh sessions (decision 6).
 *
 * Only [fromAndroidNetwork] reads the Android [Network] object. JVM tests create a [NetworkBinding] with a key
 * string and a custom [bindSocket] function.
 */
data class NetworkBinding(
    val networkKey: String,
    val bindSocket: (DatagramSocket) -> Unit = {},
) {
    companion object {
        /** Default network identity when no Android [Network] is present. */
        val DEFAULT: NetworkBinding = NetworkBinding(
            networkKey = RealSshBackend.DEFAULT_NETWORK_KEY,
        )

        /** Creates a [NetworkBinding] from an Android [Network] callback handle. */
        fun fromAndroidNetwork(network: Network): NetworkBinding = NetworkBinding(
            networkKey = network.networkHandle.toString(),
            bindSocket = { socket -> network.bindSocket(socket) },
        )
    }
}
