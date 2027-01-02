package com.toxicbakery.app.bison.mosh.ssp

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Unit tests for [JvmDatagramPort]. */
class JvmDatagramPortTest {

    @Test
    fun formatsIpv4AndIpv6RemoteAddresses() {
        JvmDatagramPort("127.0.0.1", 60001).use { ipv4 ->
            assertEquals("127.0.0.1:60001", ipv4.remoteAddress)
            assertTrue(ipv4.actualReceiveBufferSize > 0)
            assertNotNull(ipv4.localPort)
        }
        JvmDatagramPort("::1", 60002).use { ipv6 ->
            assertTrue(ipv6.remoteAddress.startsWith("["))
            assertTrue(ipv6.remoteAddress.endsWith("]:60002"))
        }
    }

    @Test
    fun binderFailureOnConstructionPropagatesOriginalException() {
        val error = assertFailsWith<IOException> {
            JvmDatagramPort(
                host = "127.0.0.1",
                port = 60001,
                socketBinder = { throw IOException("Bind refused.") },
            )
        }
        assertEquals("Bind refused.", error.message)
    }

    @Test
    fun reopenChangesLocalPortAndContinuesDeliveryOnSameChannel() = runBlocking {
        DatagramSocket(0, LOOPBACK).use { peer ->
            val peerAddress = InetSocketAddress(LOOPBACK, peer.localPort)
            JvmDatagramPort(peerAddress).use { port ->
                val firstPort = assertNotNull(port.localPort)
                val firstPayload = "first".encodeToByteArray()
                peer.send(DatagramPacket(firstPayload, firstPayload.size, LOOPBACK, firstPort))
                val receivedFirst = withTimeout(TIMEOUT) { port.incoming.receive() }
                assertContentEquals(firstPayload, receivedFirst)

                port.reopen()
                val secondPort = assertNotNull(port.localPort)
                assertNotEquals(firstPort, secondPort)

                val secondPayload = "second".encodeToByteArray()
                peer.send(DatagramPacket(secondPayload, secondPayload.size, LOOPBACK, secondPort))
                val receivedSecond = withTimeout(TIMEOUT) { port.incoming.receive() }
                assertContentEquals(secondPayload, receivedSecond)
            }
        }
    }

    @Test
    fun binderFailureOnReopenThrowsDatagramPortExceptionAndKeepsOldSocketOpen() = runBlocking {
        val failNext = AtomicBoolean(false)
        val bindCalls = AtomicInteger(0)
        DatagramSocket(0, LOOPBACK).use { peer ->
            val peerAddress = InetSocketAddress(LOOPBACK, peer.localPort)
            JvmDatagramPort(
                remote = peerAddress,
                socketBinder = {
                    bindCalls.incrementAndGet()
                    if (failNext.get()) throw IOException("Network lost.")
                },
            ).use { port ->
                val originalPort = assertNotNull(port.localPort)
                failNext.set(true)
                val thrown = assertFailsWith<DatagramPortException> { port.reopen() }
                assertIs<IOException>(thrown.cause)
                assertEquals(2, bindCalls.get())
                assertEquals(originalPort, port.localPort)

                // Old socket still receives datagrams.
                val payload = "still-alive".encodeToByteArray()
                peer.send(DatagramPacket(payload, payload.size, LOOPBACK, originalPort))
                val received = withTimeout(TIMEOUT) { port.incoming.receive() }
                assertContentEquals(payload, received)
            }
        }
    }

    @Test
    fun closeIsIdempotentAndClosesIncomingChannel() = runBlocking {
        val port = JvmDatagramPort("127.0.0.1", 60003)
        assertNotNull(port.localPort)
        port.close()
        port.close()
        assertNull(port.localPort)
        assertTrue(port.incoming.receiveCatching().isClosed)
        // A send after close returns without error.
        port.send("ignored".encodeToByteArray())
    }

    private companion object {
        val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")
        val TIMEOUT = 5.seconds
    }
}
