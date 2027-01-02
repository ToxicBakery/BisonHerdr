package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.FeatureFlags
import com.toxicbakery.app.bison.model.TransportMode
import com.toxicbakery.app.bison.mosh.input.KeyClassifier
import com.toxicbakery.app.bison.mosh.input.SshLaneState
import com.toxicbakery.app.bison.mosh.ssp.DatagramPort
import com.toxicbakery.app.bison.mosh.ssp.JvmDatagramPort
import com.toxicbakery.app.bison.protocol.ClientKeyCode
import com.toxicbakery.app.bison.protocol.ClientKeyEvent
import com.toxicbakery.app.bison.protocol.ClientPaneInputEvent
import com.toxicbakery.app.bison.protocol.HerdrRpcBuilder
import com.toxicbakery.app.bison.store.InMemoryStoreIOProvider
import com.toxicbakery.app.bison.store.KnownHostsStore
import java.io.File
import java.net.DatagramSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Key, order, paste, scroll, stale-attach, and 0.9.0 smoke tests against real `herdr` v0.9.5 (`BISON_HERDR_BIN`)
 * and v0.9.0 (`BISON_HERDR_090_BIN`) binaries and a real local `mosh-server` (decision 7, pull request 12).
 *
 * Each test isolates Herdr under `env -i` with no `HERDR_*` variables. When `BISON_HERDR_BIN` (or
 * `BISON_HERDR_090_BIN`) is unset, the corresponding test skips via JUnit `Assume`.
 */
class RealHerdrKeyTests {

    /**
     * Order test (50 runs, 100 ms UDP relay delay):
     * A keypad-mode (`smkx` / DECCKM) probe gets "ab", Up (`KEY_UP` = `ESC O A`), "c" in exact order on all 50 runs.
     */
    @Test
    fun orderTest_keypadMode_ab_Up_c_50Runs(): Unit = runBlocking {
        HerdrFixture.startOrSkip().use { herdr ->
            TestSshServer().start().use { server ->
                server.installHerdr(herdr.sshHerdrWrapperScript())
                val installId = "real-order-ab-up-c"
                val h = createHarness(
                    server = server,
                    installId = installId,
                    portFactory = { host, port, binder ->
                        DelayedDatagramPort(
                            delegate = JvmDatagramPort(host = host, port = port, socketBinder = binder),
                            delayMs = ORDER_TEST_UDP_DELAY_MS,
                        )
                    },
                )
                val machine = server.machine(
                    id = "real-herdr-order-1",
                    username = TestSshServer.KEY_USER,
                    authMethod = server.keyAuthMethod,
                    transportMode = TransportMode.AutoPreferMosh,
                )
                try {
                    val paneId = herdr.initialPane.paneId
                    val probeLog = herdr.startProbeInPane(paneId, "keypad")

                    h.transport.setShownMachine(machine.id)
                    assertTrue(h.transport.connect(machine), h.debugDump())
                    assertIs<ActiveBackbone.MoshUdp>(h.stateManager.activeTransportBackbone.value[machine.id])

                    val expected = byteArrayOf('a'.code.toByte(), 'b'.code.toByte(), 0x1B, 'O'.code.toByte(), 'A'.code.toByte(), 'c'.code.toByte())
                    for (run in 1..ORDER_TEST_RUNS) {
                        val mark = HerdrFixture.readProbeChunks(probeLog).size
                        assertTrue(h.transport.sendPaneInput(machine.id, paneId, ClientPaneInputEvent.TextCommit("ab")))
                        assertTrue(
                            h.transport.sendPaneInput(
                                machine.id,
                                paneId,
                                ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Up)),
                            ),
                        )
                        assertTrue(h.transport.sendPaneInput(machine.id, paneId, ClientPaneInputEvent.TextCommit("c")))

                        val chunks = HerdrFixture.awaitProbeChunks(probeLog, mark, timeoutMs = 8_000L) { list ->
                            HerdrFixture.concatBytes(list).size >= expected.size
                        }
                        val received = HerdrFixture.concatBytes(chunks)
                        assertEquals(
                            toHex(expected),
                            toHex(received),
                            "Order mismatch on run $run/$ORDER_TEST_RUNS (expected ab + KEY_UP(ESC O A) + c)",
                        )
                    }
                } finally {
                    h.transport.disconnect(machine.id)
                    stopAllFromPidFile(server.commandHome, installId, machine.id)
                }
            }
        }
    }

    /**
     * Order test (50 runs each, 100 ms UDP relay delay):
     * A keypad-mode (`smkx` / DECCKM) probe gets "Esc, Up" (`1b` + `1b 4f 41`) and "Esc, F5" (`1b` + `1b 5b 31 35 7e`)
     * in exact order on all 50 runs each.
     */
    @Test
    fun orderTest_keypadMode_EscUp_and_EscF5_50Runs(): Unit = runBlocking {
        HerdrFixture.startOrSkip().use { herdr ->
            TestSshServer().start().use { server ->
                server.installHerdr(herdr.sshHerdrWrapperScript())
                val installId = "real-order-esc-up-f5"
                val h = createHarness(
                    server = server,
                    installId = installId,
                    portFactory = { host, port, binder ->
                        DelayedDatagramPort(
                            delegate = JvmDatagramPort(host = host, port = port, socketBinder = binder),
                            delayMs = ORDER_TEST_UDP_DELAY_MS,
                        )
                    },
                )
                val machine = server.machine(
                    id = "real-herdr-order-2",
                    username = TestSshServer.KEY_USER,
                    authMethod = server.keyAuthMethod,
                    transportMode = TransportMode.AutoPreferMosh,
                )
                try {
                    val paneId = herdr.initialPane.paneId
                    val probeLog = herdr.startProbeInPane(paneId, "keypad")

                    h.transport.setShownMachine(machine.id)
                    assertTrue(h.transport.connect(machine), h.debugDump())
                    assertIs<ActiveBackbone.MoshUdp>(h.stateManager.activeTransportBackbone.value[machine.id])

                    val expectedEscUp = byteArrayOf(0x1B, 0x1B, 'O'.code.toByte(), 'A'.code.toByte())
                    for (run in 1..ORDER_TEST_RUNS) {
                        val mark = HerdrFixture.readProbeChunks(probeLog).size
                        assertTrue(
                            h.transport.sendPaneInput(
                                machine.id,
                                paneId,
                                ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Escape)),
                            ),
                        )
                        assertTrue(
                            h.transport.sendPaneInput(
                                machine.id,
                                paneId,
                                ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Up)),
                            ),
                        )
                        val chunks = HerdrFixture.awaitProbeChunks(probeLog, mark, timeoutMs = 8_000L) { list ->
                            HerdrFixture.concatBytes(list).size >= expectedEscUp.size
                        }
                        val received = HerdrFixture.concatBytes(chunks)
                        assertEquals(
                            toHex(expectedEscUp),
                            toHex(received),
                            "Esc+Up order mismatch on run $run/$ORDER_TEST_RUNS",
                        )
                    }

                    val expectedEscF5 = byteArrayOf(0x1B, 0x1B, '['.code.toByte(), '1'.code.toByte(), '5'.code.toByte(), '~'.code.toByte())
                    for (run in 1..ORDER_TEST_RUNS) {
                        val mark = HerdrFixture.readProbeChunks(probeLog).size
                        assertTrue(
                            h.transport.sendPaneInput(
                                machine.id,
                                paneId,
                                ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Escape)),
                            ),
                        )
                        assertTrue(
                            h.transport.sendPaneInput(
                                machine.id,
                                paneId,
                                ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.F5)),
                            ),
                        )
                        val chunks = HerdrFixture.awaitProbeChunks(probeLog, mark, timeoutMs = 8_000L) { list ->
                            HerdrFixture.concatBytes(list).size >= expectedEscF5.size
                        }
                        val received = HerdrFixture.concatBytes(chunks)
                        assertEquals(
                            toHex(expectedEscF5),
                            toHex(received),
                            "Esc+F5 order mismatch on run $run/$ORDER_TEST_RUNS",
                        )
                    }
                } finally {
                    h.transport.disconnect(machine.id)
                    stopAllFromPidFile(server.commandHome, installId, machine.id)
                }
            }
        }
    }

    /**
     * Order test (50 runs, 100 ms UDP relay delay):
     * A raw-mode (`?2004h`) probe gets a 64 KiB bracketed paste and then Up (`ESC [ A`) in exact order on all 50 runs.
     */
    @Test
    fun orderTest_rawMode_64KiBPaste_then_Up_50Runs(): Unit = runBlocking {
        HerdrFixture.startOrSkip().use { herdr ->
            TestSshServer().start().use { server ->
                server.installHerdr(herdr.sshHerdrWrapperScript())
                val installId = "real-order-64k-paste"
                val h = createHarness(
                    server = server,
                    installId = installId,
                    portFactory = { host, port, binder ->
                        DelayedDatagramPort(
                            delegate = JvmDatagramPort(host = host, port = port, socketBinder = binder),
                            delayMs = ORDER_TEST_UDP_DELAY_MS,
                        )
                    },
                )
                val machine = server.machine(
                    id = "real-herdr-order-3",
                    username = TestSshServer.KEY_USER,
                    authMethod = server.keyAuthMethod,
                    transportMode = TransportMode.AutoPreferMosh,
                )
                try {
                    val paneId = herdr.initialPane.paneId
                    val probeLog = herdr.startProbeInPane(paneId, "raw")

                    h.transport.setShownMachine(machine.id)
                    assertTrue(h.transport.connect(machine), h.debugDump())
                    assertIs<ActiveBackbone.MoshUdp>(h.stateManager.activeTransportBackbone.value[machine.id])

                    val pastePayload = "X".repeat(64 * 1024)
                    val expectedTail = "\u001b[201~\u001b[A".toByteArray(Charsets.UTF_8)
                    val expectedTotal = 6 + pastePayload.length + 6 + 3 // CSI 200~ + 64 KiB + CSI 201~ + CSI A

                    for (run in 1..ORDER_TEST_RUNS) {
                        val mark = HerdrFixture.readProbeChunks(probeLog).size
                        assertTrue(h.transport.sendPaneInput(machine.id, paneId, ClientPaneInputEvent.Paste(pastePayload)))
                        assertTrue(
                            h.transport.sendPaneInput(
                                machine.id,
                                paneId,
                                ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Up)),
                            ),
                        )
                        val chunks = HerdrFixture.awaitProbeChunks(probeLog, mark, timeoutMs = 15_000L) { list ->
                            HerdrFixture.concatBytes(list).size >= expectedTotal
                        }
                        val received = HerdrFixture.concatBytes(chunks)
                        assertEquals(expectedTotal, received.size, "Size mismatch on 64 KiB paste run $run/$ORDER_TEST_RUNS")
                        val prefix = received.copyOfRange(0, 6).decodeToString()
                        assertEquals("\u001b[200~", prefix, "Paste start missing on run $run")
                        val suffix = received.copyOfRange(received.size - expectedTail.size, received.size)
                        assertEquals(
                            toHex(expectedTail),
                            toHex(suffix),
                            "Up must arrive strictly after 64 KiB paste end marker on run $run/$ORDER_TEST_RUNS",
                        )
                    }
                } finally {
                    h.transport.disconnect(machine.id)
                    stopAllFromPidFile(server.commandHome, installId, machine.id)
                }
            }
        }
    }

    /**
     * Kitty flag 1 test (decision 7):
     * - Shift+Enter arrives as `CSI 13;2u` in order with text and Enter.
     * - Esc (`0x1B`) and Ctrl+A (`0x01`) arrive as legacy bytes over Mosh (known limit 1).
     */
    @Test
    fun kittyFlag1_shiftEnterInOrderAndLegacyEscCtrlA(): Unit = runBlocking {
        HerdrFixture.startOrSkip().use { herdr ->
            TestSshServer().start().use { server ->
                server.installHerdr(herdr.sshHerdrWrapperScript())
                val installId = "real-kitty"
                val h = createHarness(server = server, installId = installId)
                val machine = server.machine(
                    id = "real-herdr-kitty",
                    username = TestSshServer.KEY_USER,
                    authMethod = server.keyAuthMethod,
                    transportMode = TransportMode.AutoPreferMosh,
                )
                try {
                    val paneId = herdr.initialPane.paneId
                    val probeLog = herdr.startProbeInPane(paneId, "kitty")

                    h.transport.setShownMachine(machine.id)
                    assertTrue(h.transport.connect(machine), h.debugDump())
                    assertIs<ActiveBackbone.MoshUdp>(h.stateManager.activeTransportBackbone.value[machine.id])

                    // Text "hi", Shift+Enter (CSI 13;2u over SSH), Enter (\r over Mosh).
                    val mark1 = HerdrFixture.readProbeChunks(probeLog).size
                    assertTrue(h.transport.sendPaneInput(machine.id, paneId, ClientPaneInputEvent.TextCommit("hi")))
                    assertTrue(
                        h.transport.sendPaneInput(
                            machine.id,
                            paneId,
                            ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Enter, shift = true)),
                        ),
                    )
                    assertTrue(
                        h.transport.sendPaneInput(
                            machine.id,
                            paneId,
                            ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Enter)),
                        ),
                    )
                    val expectedKitty = "hi\u001b[13;2u\r".toByteArray(Charsets.UTF_8)
                    val chunks1 = HerdrFixture.awaitProbeChunks(probeLog, mark1, timeoutMs = 8_000L) { list ->
                        HerdrFixture.concatBytes(list).size >= expectedKitty.size
                    }
                    assertEquals(toHex(expectedKitty), toHex(HerdrFixture.concatBytes(chunks1)))

                    // Known limit 1: Esc and Ctrl+A arrive as legacy bytes 0x1B and 0x01 over Mosh.
                    val mark2 = HerdrFixture.readProbeChunks(probeLog).size
                    assertTrue(
                        h.transport.sendPaneInput(
                            machine.id,
                            paneId,
                            ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Escape)),
                        ),
                    )
                    assertTrue(
                        h.transport.sendPaneInput(
                            machine.id,
                            paneId,
                            ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Character, character = "a", ctrl = true)),
                        ),
                    )
                    val expectedLegacy = byteArrayOf(0x1B, 0x01)
                    val chunks2 = HerdrFixture.awaitProbeChunks(probeLog, mark2, timeoutMs = 8_000L) { list ->
                        HerdrFixture.concatBytes(list).size >= expectedLegacy.size
                    }
                    assertEquals(toHex(expectedLegacy), toHex(HerdrFixture.concatBytes(chunks2)))
                } finally {
                    h.transport.disconnect(machine.id)
                    stopAllFromPidFile(server.commandHome, installId, machine.id)
                }
            }
        }
    }

    /**
     * Every SSH-class key name goes out once in its own `pane.send_keys` call against real Herdr v0.9.5, and Herdr
     * returns ZERO `invalid_key` errors (decision 7).
     */
    @Test
    fun everySshClassKeyName_zeroInvalidKeyOnRealHerdr(): Unit = runBlocking {
        HerdrFixture.startOrSkip().use { herdr ->
            val paneId = herdr.initialPane.paneId
            val sshClassEvents = buildList {
                // Arrows with and without modifiers.
                for (code in listOf(ClientKeyCode.Up, ClientKeyCode.Down, ClientKeyCode.Left, ClientKeyCode.Right)) {
                    add(ClientKeyEvent(code = code))
                    add(ClientKeyEvent(code = code, shift = true))
                    add(ClientKeyEvent(code = code, ctrl = true))
                    add(ClientKeyEvent(code = code, alt = true))
                    add(ClientKeyEvent(code = code, superKey = true))
                    add(ClientKeyEvent(code = code, ctrl = true, shift = true))
                }
                // F1 to F12 with and without modifiers.
                val fKeys = listOf(
                    ClientKeyCode.F1, ClientKeyCode.F2, ClientKeyCode.F3, ClientKeyCode.F4,
                    ClientKeyCode.F5, ClientKeyCode.F6, ClientKeyCode.F7, ClientKeyCode.F8,
                    ClientKeyCode.F9, ClientKeyCode.F10, ClientKeyCode.F11, ClientKeyCode.F12,
                )
                for (code in fKeys) {
                    add(ClientKeyEvent(code = code))
                    add(ClientKeyEvent(code = code, shift = true))
                    add(ClientKeyEvent(code = code, ctrl = true))
                    add(ClientKeyEvent(code = code, alt = true))
                }
                // Shift+Tab, Shift+Enter, Ctrl+Enter, Alt/Super/Shift modified keys.
                add(ClientKeyEvent(code = ClientKeyCode.Tab, shift = true))
                add(ClientKeyEvent(code = ClientKeyCode.Tab, alt = true))
                add(ClientKeyEvent(code = ClientKeyCode.Enter, shift = true))
                add(ClientKeyEvent(code = ClientKeyCode.Enter, ctrl = true))
                add(ClientKeyEvent(code = ClientKeyCode.Enter, alt = true))
                add(ClientKeyEvent(code = ClientKeyCode.Backspace, ctrl = true))
                add(ClientKeyEvent(code = ClientKeyCode.Backspace, alt = true))
                add(ClientKeyEvent(code = ClientKeyCode.Escape, alt = true))
                add(ClientKeyEvent(code = ClientKeyCode.Space, shift = true))
                add(ClientKeyEvent(code = ClientKeyCode.Space, alt = true))
                add(ClientKeyEvent(code = ClientKeyCode.Character, character = "x", alt = true))
                add(ClientKeyEvent(code = ClientKeyCode.Character, character = "x", superKey = true))
                add(ClientKeyEvent(code = ClientKeyCode.Character, character = "x", ctrl = true, shift = true))
                add(ClientKeyEvent(code = ClientKeyCode.Character, character = "+", ctrl = true))
                add(ClientKeyEvent(code = ClientKeyCode.CharC, alt = true))
                add(ClientKeyEvent(code = ClientKeyCode.CharB, alt = true))
                add(ClientKeyEvent(code = ClientKeyCode.CharD, alt = true))
                add(ClientKeyEvent(code = ClientKeyCode.CharZ, alt = true))
                add(ClientKeyEvent(code = ClientKeyCode.CharY, alt = true))
                add(ClientKeyEvent(code = ClientKeyCode.CharN, alt = true))
            }

            val specs = sshClassEvents.map { ev ->
                assertNotNull(KeyClassifier.encodeHerdrKeySpec(ev), "Expected SSH key spec for $ev")
            }.distinct()
            assertTrue(specs.size >= 80, "Expected comprehensive SSH key set, got ${specs.size}")

            val rejected = mutableListOf<String>()
            for ((index, spec) in specs.withIndex()) {
                val resp = herdr.bridgeRequest(
                    HerdrRpcBuilder.paneSendKeys(
                        paneId = paneId,
                        keys = listOf(spec),
                        requestId = "k_$index",
                    ),
                )
                val err = resp["error"]?.takeUnless { it is JsonNull } as? JsonObject
                if (err != null) {
                    val code = (err["code"] as? JsonPrimitive)?.contentOrNull
                    val msg = (err["message"] as? JsonPrimitive)?.contentOrNull
                    rejected += "$spec -> $code ($msg)"
                }
            }
            assertEquals(emptyList(), rejected, "Real Herdr returned error(s) for SSH key names: $rejected")
        }
    }

    /**
     * Large paste (200 KiB multi-line at bash prompt) and refused paste (1,000,000 escape-heavy bytes) tests
     * against real Herdr v0.9.5 (decision 7).
     */
    @Test
    fun pasteTests_200KiBMultiLineAtBashRunsNoCommandAnd1MBEscapeHeavyRefusedBeforeSend(): Unit = runBlocking {
        HerdrFixture.startOrSkip().use { herdr ->
            TestSshServer().start().use { server ->
                server.installHerdr(herdr.sshHerdrWrapperScript())
                val installId = "real-paste"
                val feedbackEvents = CopyOnWriteArrayList<TransportFeedback>()
                val h = createHarness(server = server, installId = installId)
                val feedbackJob = launch {
                    h.stateManager.transportFeedback.collect { fb -> feedbackEvents.add(fb) }
                }
                val machine = server.machine(
                    id = "real-herdr-paste",
                    username = TestSshServer.KEY_USER,
                    authMethod = server.keyAuthMethod,
                    transportMode = TransportMode.AutoPreferMosh,
                )
                try {
                    val paneId = herdr.initialPane.paneId
                    val markerFile = herdr.startBashWithBracketedPaste(paneId)

                    h.transport.setShownMachine(machine.id)
                    assertTrue(h.transport.connect(machine), h.debugDump())
                    assertIs<ActiveBackbone.MoshUdp>(h.stateManager.activeTransportBackbone.value[machine.id])

                    // 1. 200 KiB multi-line paste (> 128 KiB -> SSH pane.send_input with keys: []) at bash prompt:
                    // no line executes as a command!
                    val lineCommand = "echo EXECUTED >> \"\$MARKER_FILE\"\n"
                    val repeatCount = (200 * 1024) / lineCommand.length + 1
                    val largeMultiLinePaste = lineCommand.repeat(repeatCount)
                    assertTrue(largeMultiLinePaste.toByteArray(Charsets.UTF_8).size > 200 * 1024)

                    assertTrue(h.transport.sendPaneInput(machine.id, paneId, ClientPaneInputEvent.Paste(largeMultiLinePaste)))
                    withTimeout(20.seconds) {
                        h.moshEngine.awaitPaneQueueIdle(machine.id, paneId)
                    }
                    delay(500.milliseconds)
                    assertFalse(
                        markerFile.exists(),
                        "200 KiB multi-line paste through pane.send_input must NOT execute lines as commands",
                    )

                    // Cancel the pasted buffer in bash with Ctrl+C.
                    assertTrue(
                        h.transport.sendPaneInput(
                            machine.id,
                            paneId,
                            ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.CharC, ctrl = true)),
                        ),
                    )
                    delay(300.milliseconds)

                    // 2. 1,000,000-byte paste with many tabs, quotes, and backslashes -> JSON line > 1,048,576 ->
                    // refused before send with PasteTooLarge!
                    feedbackEvents.clear()
                    val escapePattern = "\t\"\\a"
                    val escapeHeavy = escapePattern.repeat(1_000_000 / escapePattern.length)
                    assertEquals(1_000_000, escapeHeavy.length)
                    val accepted = h.transport.sendPaneInput(machine.id, paneId, ClientPaneInputEvent.Paste(escapeHeavy))
                    assertFalse(accepted, "Escape-heavy 1,000,000-byte paste must be refused before send")
                    withTimeout(3.seconds) {
                        while (feedbackEvents.none { it is TransportFeedback.PasteTooLarge }) delay(20.milliseconds)
                    }
                    assertTrue(feedbackEvents.any { it is TransportFeedback.PasteTooLarge })
                } finally {
                    feedbackJob.cancel()
                    h.transport.disconnect(machine.id)
                    stopAllFromPidFile(server.commandHome, installId, machine.id)
                }
            }
        }
    }

    /**
     * Composer prompt timing test (decision 7):
     * To a raw-mode (`?2004h`) probe, `\r` arrives strictly AFTER the paste end marker (`ESC [ 2 0 1 ~`) and at
     * least 300 ms later.
     */
    @Test
    fun composerPrompt_rawMode_enterArrivesAtLeast300msAfterPasteEnd(): Unit = runBlocking {
        HerdrFixture.startOrSkip().use { herdr ->
            TestSshServer().start().use { server ->
                server.installHerdr(herdr.sshHerdrWrapperScript())
                val installId = "real-composer"
                val h = createHarness(server = server, installId = installId)
                val machine = server.machine(
                    id = "real-herdr-composer",
                    username = TestSshServer.KEY_USER,
                    authMethod = server.keyAuthMethod,
                    transportMode = TransportMode.AutoPreferMosh,
                )
                try {
                    val paneId = herdr.initialPane.paneId
                    val probeLog = herdr.startProbeInPane(paneId, "raw")

                    h.transport.setShownMachine(machine.id)
                    assertTrue(h.transport.connect(machine), h.debugDump())
                    assertIs<ActiveBackbone.MoshUdp>(h.stateManager.activeTransportBackbone.value[machine.id])

                    val mark = HerdrFixture.readProbeChunks(probeLog).size
                    assertTrue(h.transport.submitAgentPrompt(machine.id, paneId, null, "composer payload"))

                    val pasteEnd = "\u001b[201~".toByteArray(Charsets.UTF_8)
                    val chunks = HerdrFixture.awaitProbeChunks(probeLog, mark, timeoutMs = 8_000L) { list ->
                        val all = HerdrFixture.concatBytes(list)
                        val endPos = indexOfBytes(all, pasteEnd)
                        endPos >= 0 && all.size > endPos + pasteEnd.size && all[endPos + pasteEnd.size] == '\r'.code.toByte()
                    }
                    val all = HerdrFixture.concatBytes(chunks)
                    val endPos = indexOfBytes(all, pasteEnd)
                    assertTrue(endPos >= 0, "Expected bracketed paste end marker in ${toHex(all)}")
                    assertTrue(
                        all.size > endPos + pasteEnd.size && all[endPos + pasteEnd.size] == '\r'.code.toByte(),
                        "Expected \\r right after paste end marker in ${toHex(all)}",
                    )

                    // Find the timestamp of the chunk containing the last byte of pasteEnd and the chunk containing \r.
                    var offset = 0
                    var pasteEndNanos = -1L
                    var enterNanos = -1L
                    val pasteEndLastIdx = endPos + pasteEnd.size - 1
                    val enterIdx = endPos + pasteEnd.size
                    for (chunk in chunks) {
                        val nextOffset = offset + chunk.bytes.size
                        if (pasteEndLastIdx in offset until nextOffset) pasteEndNanos = chunk.nanos
                        if (enterIdx in offset until nextOffset) enterNanos = chunk.nanos
                        offset = nextOffset
                    }
                    assertTrue(pasteEndNanos > 0L && enterNanos > 0L)
                    val gapMs = TimeUnit.NANOSECONDS.toMillis(enterNanos - pasteEndNanos)
                    assertTrue(
                        gapMs >= 300L,
                        "Composer Enter must arrive >= 300 ms after paste end marker (gap was $gapMs ms)",
                    )
                } finally {
                    h.transport.disconnect(machine.id)
                    stopAllFromPidFile(server.commandHome, installId, machine.id)
                }
            }
        }
    }

    /**
     * Plain PageUp at a shell prompt scrolls the Herdr scrollback (known limit 3, decision 7).
     */
    @Test
    fun plainPageUp_atShellPromptScrollsHerdrScrollback(): Unit = runBlocking {
        HerdrFixture.startOrSkip().use { herdr ->
            TestSshServer().start().use { server ->
                server.installHerdr(herdr.sshHerdrWrapperScript())
                val installId = "real-pageup"
                val h = createHarness(server = server, installId = installId)
                val machine = server.machine(
                    id = "real-herdr-pageup",
                    username = TestSshServer.KEY_USER,
                    authMethod = server.keyAuthMethod,
                    transportMode = TransportMode.AutoPreferMosh,
                )
                try {
                    val paneId = herdr.initialPane.paneId
                    // Produce enough lines in the shell so the pane has scrollback.
                    herdr.bridgeRequest(
                        HerdrRpcBuilder.paneSendInput(
                            paneId = paneId,
                            text = "seq 1 120",
                            keys = listOf("Enter"),
                            requestId = "fill_scrollback",
                        ),
                    )
                    withTimeout(6.seconds) {
                        while (!herdr.readVisiblePaneText(paneId).contains("120")) delay(50.milliseconds)
                    }

                    h.transport.setShownMachine(machine.id)
                    assertTrue(h.transport.connect(machine), h.debugDump())
                    assertIs<ActiveBackbone.MoshUdp>(h.stateManager.activeTransportBackbone.value[machine.id])

                    assertEquals(0, herdr.paneScrollOffset(paneId), "Initial scroll offset should be 0")
                    assertTrue(
                        h.transport.sendPaneInput(
                            machine.id,
                            paneId,
                            ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.PageUp)),
                        ),
                    )
                    withTimeout(6.seconds) {
                        while (herdr.paneScrollOffset(paneId) <= 0) delay(50.milliseconds)
                    }
                    assertTrue(
                        herdr.paneScrollOffset(paneId) > 0,
                        "Plain PageUp over Mosh must scroll the Herdr scrollback (known limit 3)",
                    )
                } finally {
                    h.transport.disconnect(machine.id)
                    stopAllFromPidFile(server.commandHome, installId, machine.id)
                }
            }
        }
    }

    /**
     * Stale server of this install on real Herdr v0.9.5 (decision 7):
     * Stop a stale Mosh server of this install while its client is silent, and at once start a new attach for the
     * same terminal. The new attach works within 6 s, and the pane gets NO `InUseElsewhere` mark.
     */
    @Test
    fun staleServerOfThisInstall_reattachesWithin6SecondsWithNoInUseMark(): Unit = runBlocking {
        HerdrFixture.startOrSkip().use { herdr ->
            TestSshServer().start().use { server ->
                server.installHerdr(herdr.sshHerdrWrapperScript())
                val installId = "real-stale-reattach"
                val h1 = createHarness(server = server, installId = installId)
                val h2 = createHarness(server = server, installId = installId)
                val machine = server.machine(
                    id = "real-herdr-stale",
                    username = TestSshServer.KEY_USER,
                    authMethod = server.keyAuthMethod,
                    transportMode = TransportMode.AutoPreferMosh,
                )
                try {
                    val paneId = herdr.initialPane.paneId

                    // 1. Connect with client 1, then close only its local UDP socket so the host mosh-server stays
                    // running with a silent client and its PID stays in the install PID file.
                    h1.transport.setShownMachine(machine.id)
                    assertTrue(h1.transport.connect(machine), h1.debugDump())
                    assertIs<ActiveBackbone.MoshUdp>(h1.stateManager.activeTransportBackbone.value[machine.id])
                    val stalePid = h1.moshEngine.activeServerProcesses(machine.id).single().pid
                    h1.moshEngine.closeLocalSessions(machine.id)
                    assertTrue(isProcessAlive(stalePid), "Stale mosh-server must still be alive on host")

                    // 2. Immediately connect with client 2 (same installId) -> must stop stale PID and attach within 6 s.
                    val startMs = System.nanoTime() / 1_000_000L
                    h2.transport.setShownMachine(machine.id)
                    assertTrue(h2.transport.connect(machine), h2.debugDump())
                    val elapsedMs = (System.nanoTime() / 1_000_000L) - startMs

                    assertTrue(elapsedMs <= 6_000L, "Reattach after stale server took $elapsedMs ms (> 6000 ms)")
                    assertIs<ActiveBackbone.MoshUdp>(h2.stateManager.activeTransportBackbone.value[machine.id])
                    val paneState = assertNotNull(h2.stateManager.moshMachineStates.value[machine.id]?.paneStates?.get(paneId))
                    assertEquals(
                        MoshPaneStatusMark.Mosh,
                        paneState.mark,
                        "Pane must attach cleanly with no InUseElsewhere mark",
                    )
                    assertFalse(isProcessAlive(stalePid), "Stale PID $stalePid must have exited")
                } finally {
                    h1.backend.disconnect(machine.id)
                    h2.transport.disconnect(machine.id)
                    stopAllFromPidFile(server.commandHome, installId, machine.id)
                }
            }
        }
    }

    /**
     * Closed SSH lane CSI fallback on real Herdr v0.9.5 (decision 7):
     * With the SSH lane closed, Up arrives as `CSI A` (`ESC [ A`) over Mosh.
     */
    @Test
    fun closedSshLane_upArrivesAsCsiAOverMosh(): Unit = runBlocking {
        HerdrFixture.startOrSkip().use { herdr ->
            TestSshServer().start().use { server ->
                server.installHerdr(herdr.sshHerdrWrapperScript())
                val installId = "real-closed-lane"
                val h = createHarness(server = server, installId = installId)
                val machine = server.machine(
                    id = "real-herdr-closed-lane",
                    username = TestSshServer.KEY_USER,
                    authMethod = server.keyAuthMethod,
                    transportMode = TransportMode.AutoPreferMosh,
                )
                try {
                    val paneId = herdr.initialPane.paneId
                    val probeLog = herdr.startProbeInPane(paneId, "keypad")

                    h.transport.setShownMachine(machine.id)
                    assertTrue(h.transport.connect(machine), h.debugDump())
                    assertIs<ActiveBackbone.MoshUdp>(h.stateManager.activeTransportBackbone.value[machine.id])

                    // Put SSH lane in LossHold (closed, no reconnect) and send Up -> must arrive as CSI A over Mosh!
                    h.moshEngine.setSshLaneState(machine.id, SshLaneState.LossHold)
                    val mark = HerdrFixture.readProbeChunks(probeLog).size
                    assertTrue(
                        h.transport.sendPaneInput(
                            machine.id,
                            paneId,
                            ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Up)),
                        ),
                    )
                    val expectedCsiA = byteArrayOf(0x1B, '['.code.toByte(), 'A'.code.toByte())
                    val chunks = HerdrFixture.awaitProbeChunks(probeLog, mark, timeoutMs = 6_000L) { list ->
                        HerdrFixture.concatBytes(list).size >= expectedCsiA.size
                    }
                    assertEquals(
                        toHex(expectedCsiA),
                        toHex(HerdrFixture.concatBytes(chunks)),
                        "With SSH lane closed, Up must arrive as CSI A over Mosh",
                    )
                } finally {
                    h.transport.disconnect(machine.id)
                    stopAllFromPidFile(server.commandHome, installId, machine.id)
                }
            }
        }
    }

    /**
     * Smoke test on real Herdr 0.9.0 (`BISON_HERDR_090_BIN`, decision 7):
     * Runs the attach, the gate, text, and "Esc, Up" in order.
     */
    @Test
    fun herdr090SmokeTest_attachGateTextAndEscUp(): Unit = runBlocking {
        HerdrFixture.startOrSkip(HerdrFixture.HERDR_090_BIN_ENV).use { herdr ->
            TestSshServer().start().use { server ->
                server.installHerdr(herdr.sshHerdrWrapperScript())
                val installId = "real-090-smoke"
                val h = createHarness(
                    server = server,
                    installId = installId,
                    portFactory = { host, port, binder ->
                        DelayedDatagramPort(
                            delegate = JvmDatagramPort(host = host, port = port, socketBinder = binder),
                            delayMs = ORDER_TEST_UDP_DELAY_MS,
                        )
                    },
                )
                val machine = server.machine(
                    id = "real-herdr-090",
                    username = TestSshServer.KEY_USER,
                    authMethod = server.keyAuthMethod,
                    transportMode = TransportMode.AutoPreferMosh,
                )
                try {
                    val paneId = herdr.initialPane.paneId
                    val probeLog = herdr.startProbeInPane(paneId, "keypad")

                    h.transport.setShownMachine(machine.id)
                    assertTrue(h.transport.connect(machine), h.debugDump())
                    assertIs<ActiveBackbone.MoshUdp>(h.stateManager.activeTransportBackbone.value[machine.id])

                    val mark = HerdrFixture.readProbeChunks(probeLog).size
                    assertTrue(h.transport.sendPaneInput(machine.id, paneId, ClientPaneInputEvent.TextCommit("ok")))
                    assertTrue(
                        h.transport.sendPaneInput(
                            machine.id,
                            paneId,
                            ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Escape)),
                        ),
                    )
                    assertTrue(
                        h.transport.sendPaneInput(
                            machine.id,
                            paneId,
                            ClientPaneInputEvent.Key(ClientKeyEvent(code = ClientKeyCode.Up)),
                        ),
                    )
                    val expected = byteArrayOf(
                        'o'.code.toByte(),
                        'k'.code.toByte(),
                        0x1B,
                        0x1B,
                        'O'.code.toByte(),
                        'A'.code.toByte(),
                    )
                    val chunks = HerdrFixture.awaitProbeChunks(probeLog, mark, timeoutMs = 8_000L) { list ->
                        HerdrFixture.concatBytes(list).size >= expected.size
                    }
                    assertEquals(
                        toHex(expected),
                        toHex(HerdrFixture.concatBytes(chunks)),
                        "Herdr 0.9.0 smoke test must deliver text and Esc, Up in order",
                    )
                } finally {
                    h.transport.disconnect(machine.id)
                    stopAllFromPidFile(server.commandHome, installId, machine.id)
                }
            }
        }
    }

    private data class Harness(
        val debugLog: SshDebugLog,
        val stateManager: SshStateManager,
        val surfaceBus: PaneSurfaceBus,
        val moshEngine: MoshUdpEngine,
        val backend: RealSshBackend,
        val transport: SshTransportManager,
    ) {
        fun debugDump(): String =
            debugLog.entries.value.joinToString("\n") { "[${it.tag}] ${it.message}" }
    }

    private fun createHarness(
        server: TestSshServer,
        installId: String,
        attachCheckWindow: Duration = 500.milliseconds,
        portFactory: (host: String, port: Int, binder: (DatagramSocket) -> Unit) -> DatagramPort = {
            host,
            port,
            binder,
            ->
            JvmDatagramPort(host = host, port = port, socketBinder = binder)
        },
    ): Harness {
        val debugLog = SshDebugLog()
        val stateManager = SshStateManager()
        val snapshotBus = EndpointSnapshotBus()
        val surfaceBus = PaneSurfaceBus()
        val notificationBus = SemanticNotificationBus()
        val knownHostsStore = KnownHostsStore(InMemoryStoreIOProvider()).apply {
            runBlocking { put(server.knownHost()) }
        }
        val flags = FeatureFlags(moshTransport = true)
        val moshEngine = MoshUdpEngine(
            sshDebugLog = debugLog,
            paneSurfaceBus = surfaceBus,
            sshStateManager = stateManager,
        )
        val backend = RealSshBackend(
            sshStateManager = stateManager,
            sshDebugLog = debugLog,
            endpointSnapshotBus = snapshotBus,
            paneSurfaceBus = surfaceBus,
            semanticNotificationBus = notificationBus,
            keystoreKeyManager = server.keyManager,
            knownHostsStore = knownHostsStore,
            secretStore = InMemorySecretStore(),
            localNetworkGuard = permittedLocalNetwork(),
            moshUdpEngine = moshEngine,
            featureFlags = flags,
            moshPortFactory = portFactory,
            moshAttachCheckWindow = attachCheckWindow,
            moshInstallIdProvider = { installId },
        )
        val transport = SshTransportManager(
            backend = backend,
            moshUdpEngine = moshEngine,
            sshStateManager = stateManager,
            sshDebugLog = debugLog,
            paneSurfaceBus = surfaceBus,
            foregroundState = ForegroundState.ALWAYS,
            featureFlags = flags,
        )
        return Harness(debugLog, stateManager, surfaceBus, moshEngine, backend, transport)
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty()) return 0
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun toHex(bytes: ByteArray): String =
        bytes.joinToString("") { b -> "%02x".format(b.toInt() and 0xFF) }

    private fun pidFileIn(home: File, installId: String, machineId: String): File =
        File(
            home,
            ".cache/bison-herdr/mosh-${MoshBootstrap.sanitizeInstallId(installId)}-${MoshBootstrap.machineKeyOf(machineId)}.pids",
        )

    private fun isProcessAlive(pid: Long): Boolean {
        val process = ProcessBuilder("kill", "-0", pid.toString())
            .redirectErrorStream(true)
            .start()
        return process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0
    }

    private fun stopAllFromPidFile(home: File, installId: String, machineId: String) {
        val pidFile = pidFileIn(home, installId, machineId)
        if (!pidFile.exists()) return
        val pids = pidFile.readLines().mapNotNull { line -> line.substringAfter('\t', "").trim().toLongOrNull() }
        for (pid in pids) {
            val check = ProcessBuilder("ps", "-p", pid.toString(), "-o", "comm=")
                .redirectErrorStream(true)
                .start()
            val comm = check.inputStream.readBytes().decodeToString().trim()
            check.waitFor(5, TimeUnit.SECONDS)
            if (comm != "mosh-server") continue
            val killer = ProcessBuilder("kill", "-9", pid.toString())
                .redirectErrorStream(true)
                .start()
            killer.waitFor(5, TimeUnit.SECONDS)
        }
    }

    private companion object {
        const val ORDER_TEST_RUNS = 50
        const val ORDER_TEST_UDP_DELAY_MS = 100L
    }
}
