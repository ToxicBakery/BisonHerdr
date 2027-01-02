package com.toxicbakery.app.bison.mosh.surface

import com.toxicbakery.app.bison.mosh.ssp.HostStateStore
import com.toxicbakery.app.bison.mosh.ssp.JvmDatagramPort
import com.toxicbakery.app.bison.mosh.ssp.MoshConnectResult
import com.toxicbakery.app.bison.mosh.ssp.MoshConnection
import com.toxicbakery.app.bison.mosh.term.CellColor
import com.toxicbakery.app.bison.mosh.term.CellWidth
import com.toxicbakery.app.bison.mosh.term.MoshScreen
import com.toxicbakery.app.bison.mosh.term.MoshTerminal
import com.toxicbakery.app.bison.mosh.wire.Datagram
import com.toxicbakery.app.bison.mosh.wire.Direction
import com.toxicbakery.app.bison.mosh.wire.Fragment
import com.toxicbakery.app.bison.mosh.wire.FragmentAssembler
import com.toxicbakery.app.bison.mosh.wire.HostDiff
import com.toxicbakery.app.bison.mosh.wire.Instruction
import com.toxicbakery.app.bison.mosh.wire.MoshCipher
import com.toxicbakery.app.bison.mosh.wire.MoshKey
import com.toxicbakery.app.bison.mosh.wire.MoshServerFixture
import com.toxicbakery.app.bison.mosh.wire.UserDiff
import com.toxicbakery.app.bison.mosh.wire.UserEvent
import com.toxicbakery.app.bison.mosh.wire.Zlib
import com.toxicbakery.logging.Arbor
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Real `mosh-server` tests 8, 9, and 10 of decision 7 (PR 8):
 * - Test 8: Emulator oracle with three seeds (acknowledging client A vs never-acknowledging client B).
 * - Test 9: Width probe in `mosh-server` with `CSI 6n` compared with [CellWidth] and the glibc fixture.
 * - Test 10: 300x150 truecolor large paint after 2 s of silence and a new socket.
 */
class MoshRealServerSurfaceTest {

    /** Real-server test 8: emulator oracle passes with three seeds. */
    @Test
    fun emulatorOracleMatchesBetweenAcknowledgingAndNeverAcknowledgingClientsAcrossThreeSeeds() = runRealTest { scope ->
        val cases = listOf(
            Triple(101, 80, 24),
            Triple(202, 72, 20),
            Triple(303, 64, 18),
        )
        for ((seed, cols, rows) in cases) {
            verifyOracleSeed(scope, seed = seed, cols = cols, rows = rows)
        }
    }

    /** Real-server test 9: width probe in `mosh-server` matches [CellWidth] and the recorded glibc fixture. */
    @Test
    fun widthProbeInMoshServerMatchesCellWidthAndFixture() = runRealTest { scope ->
        val fixtureEntries = loadWidthFixture()
        assertEquals(20, fixtureEntries.size)

        // Every entry in the fixture must match CellWidth directly (UCD 18.0.0 + glibc 2.43 exceptions).
        for (entry in fixtureEntries) {
            assertEquals(
                entry.expectedWidth,
                CellWidth.of(entry.codePoint),
                "Fixture mismatch for U+${entry.hex} (${entry.name})",
            )
        }

        val hostGlibc = detectHostGlibcVersion()
        val tempDir = Files.createTempDirectory("bison-width-probe").toFile()
        try {
            val listFile = File(tempDir, "list")
            val outFile = File(tempDir, "out.txt")
            listFile.writeText(fixtureEntries.joinToString("\n") { it.hex } + "\n")
            for (entry in fixtureEntries) {
                val utf8 = codePointToString(entry.codePoint).encodeToByteArray()
                File(tempDir, entry.hex).writeBytes(utf8)
            }

            val script = """
                stty raw -echo
                printf 'WIDTH-READY\r\n'
                IFS= read -r _
                out="$1"
                dir="$2"
                : > "${'$'}out"
                exec 4< "${'$'}dir/list"
                while IFS= read -r hex <&4; do
                    [ -z "${'$'}hex" ] && continue
                    printf '\r\033[KA'
                    cat "${'$'}dir/${'$'}hex"
                    printf '\033[6n'
                    resp=""
                    while :; do
                        ch=${'$'}(dd bs=1 count=1 2>/dev/null)
                        [ -z "${'$'}ch" ] && break
                        resp="${'$'}{resp}${'$'}{ch}"
                        [ "${'$'}ch" = "R" ] && break
                    done
                    printf '%s %s\n' "${'$'}hex" "${'$'}resp" >> "${'$'}out"
                done
                exec 4<&-
                printf '\r\nWIDTH-PROBE-DONE\r\n'
                exec cat
            """.trimIndent()

            MoshServerFixture.start("sh", "-c", script, "sh", outFile.absolutePath, tempDir.absolutePath)
                .use { server ->
                    val port = JvmDatagramPort(server.address)
                    MoshConnection.open(port, server.key, initialColumns = 80, initialRows = 24, scope = scope)
                        .use { connection ->
                            assertIs<MoshConnectResult.Connected>(connection.awaitConnected())
                            withTimeout(TIMEOUT) {
                                connection.hostState.first { screen -> screen.text().contains("WIDTH-READY") }
                            }
                            assertNotNull(connection.sendKeys("\n".encodeToByteArray()))
                            withTimeout(TIMEOUT) {
                                connection.hostState.first { screen -> screen.text().contains("WIDTH-PROBE-DONE") }
                            }
                        }
                }

            val dsrPattern = Regex("""\u001b\[(\d+);(\d+)R""")
            val probedByHex = outFile.readLines()
                .filter { line -> line.isNotBlank() }
                .associate { line ->
                    val hex = line.substringBefore(' ')
                    val match = assertNotNull(dsrPattern.find(line), "No DSR reply in line: $line")
                    val col = match.groupValues[2].toInt()
                    // Base character 'A' occupies column 1, so cursor moves to column 2 + width.
                    hex to (col - 2)
                }

            assertEquals(fixtureEntries.size, probedByHex.size)
            for (entry in fixtureEntries) {
                val probed = assertNotNull(probedByHex[entry.hex], "Missing probe result for U+${entry.hex}")
                if (hostGlibc == null || hostGlibc >= entry.minGlibc) {
                    assertEquals(
                        CellWidth.of(entry.codePoint),
                        probed,
                        "Probed width mismatch on glibc $hostGlibc for U+${entry.hex} (${entry.name})",
                    )
                }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    /** Real-server test 10: 300x150 truecolor full paint arrives complete after 2 s of silence and a new socket. */
    @Test
    fun large300x150TruecolorPaintArrivesCompleteAfterSilenceAndNewSocket() = runRealTest { scope ->
        val cols = 300
        val rows = 150
        val sentinel = "LARGE-PAINT-COMPLETE"
        val tempFile = Files.createTempFile("bison-large-paint", ".ansi").toFile()
        try {
            tempFile.writeBytes(buildLargeTruecolorPaint(cols, rows, sentinel))
            val script = """
                printf 'READY-LARGE\n'
                IFS= read -r _
                sleep 0.4
                cat "$1"
                exec cat
            """.trimIndent()

            val grantedBuffer = AtomicInteger(0)
            MoshServerFixture.start("sh", "-c", script, "sh", tempFile.absolutePath).use { server ->
                val port = JvmDatagramPort(
                    remote = server.address,
                    onReceiveBufferSize = { requested, actual ->
                        grantedBuffer.set(actual)
                        log.i { "Large paint SO_RCVBUF: requested=$requested bytes, granted=$actual bytes." }
                    },
                )
                MoshConnection.open(port, server.key, initialColumns = cols, initialRows = rows, scope = scope)
                    .use { connection ->
                        assertIs<MoshConnectResult.Connected>(connection.awaitConnected())
                        assertTrue(grantedBuffer.get() > 0)
                        withTimeout(TIMEOUT) {
                            connection.hostState.first { screen -> screen.text().contains("READY-LARGE") }
                        }

                        // Trigger the server paint, then go silent for 2 s before opening a new socket.
                        val triggerIndex = assertNotNull(connection.sendKeys("\n".encodeToByteArray()))
                        withTimeout(TIMEOUT) {
                            connection.acknowledgedEventCount.first { count -> count >= triggerIndex }
                        }
                        val portBeforePark = assertNotNull(port.localPort)
                        connection.park(true)
                        delay(2.seconds)

                        // Unpark opens a new local socket and sends one datagram so the server blasts the 300x150 paint.
                        connection.park(false)
                        assertNotEquals(portBeforePark, port.localPort)

                        val painted = withTimeout(LARGE_PAINT_TIMEOUT) {
                            connection.hostState.first { screen ->
                                screen.columns == cols &&
                                    screen.rows == rows &&
                                    screen.row(rows - 1).text().startsWith(sentinel)
                            }
                        }

                        assertEquals(cols, painted.columns)
                        assertEquals(rows, painted.rows)
                        // Verify exact glyphs and truecolor RGB styles across rows 0, 50, 100, and 148.
                        for (rowIndex in listOf(0, 50, 100, 148)) {
                            val row = painted.row(rowIndex)
                            for (colIndex in listOf(0, 75, 150, 299)) {
                                val cell = row[colIndex]
                                val expectedChar = ('!' + ((rowIndex * 13 + colIndex * 7) % 90)).toString()
                                val expectedFg = CellColor.Rgb(
                                    (rowIndex * 3) and 0xFF,
                                    (colIndex * 5) and 0xFF,
                                    ((rowIndex + colIndex) * 7) and 0xFF,
                                )
                                val expectedBg = CellColor.Rgb(
                                    (255 - rowIndex) and 0xFF,
                                    (colIndex * 2) and 0xFF,
                                    (rowIndex * 2) and 0xFF,
                                )
                                assertEquals(expectedChar, cell.text, "glyph at ($rowIndex,$colIndex)")
                                assertEquals(expectedFg, cell.style.foreground, "fg at ($rowIndex,$colIndex)")
                                assertEquals(expectedBg, cell.style.background, "bg at ($rowIndex,$colIndex)")
                            }
                        }
                        assertTrue(painted.row(rows - 1).text().startsWith(sentinel))
                    }
            }
        } finally {
            tempFile.delete()
        }
    }

    private suspend fun verifyOracleSeed(scope: CoroutineScope, seed: Int, cols: Int, rows: Int) {
        val sentinel = "ORACLE-DONE-SEED-$seed"
        val tempDir = Files.createTempDirectory("bison-oracle-$seed").toFile()
        try {
            val chunks = generateOracleChunks(seed, cols, rows, sentinel)
            for ((index, bytes) in chunks.withIndex()) {
                val name = "chunk_${index.toString().padStart(2, '0')}.bin"
                File(tempDir, name).writeBytes(bytes)
            }
            val script = """
                printf 'ORACLE-READY\n'
                IFS= read -r _
                for f in "$1"/chunk_*.bin; do
                    cat "${'$'}f"
                    sleep 0.04
                done
                exec cat
            """.trimIndent()

            val screenA = MoshServerFixture.start("sh", "-c", script, "sh", tempDir.absolutePath).use { serverA ->
                val portA = JvmDatagramPort(serverA.address)
                MoshConnection.open(portA, serverA.key, initialColumns = cols, initialRows = rows, scope = scope)
                    .use { connA ->
                        assertIs<MoshConnectResult.Connected>(connA.awaitConnected())
                        withTimeout(TIMEOUT) {
                            connA.hostState.first { screen -> screen.text().contains("ORACLE-READY") }
                        }
                        assertNotNull(connA.sendKeys("\n".encodeToByteArray()))
                        val finalA = withTimeout(ORACLE_TIMEOUT) {
                            connA.hostState.first { screen -> screen.text().contains(sentinel) }
                        }
                        assertTrue(connA.hostStateNumber.value >= 5uL, "Client A expected multiple diffs")
                        finalA
                    }
            }

            val screenB = MoshServerFixture.start("sh", "-c", script, "sh", tempDir.absolutePath).use { serverB ->
                runNeverAcknowledgingClient(
                    serverAddress = serverB.address,
                    key = serverB.key,
                    cols = cols,
                    rows = rows,
                    readyMarker = "ORACLE-READY",
                    doneMarker = sentinel,
                )
            }

            assertScreensEqual(screenA, screenB, seed)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    /**
     * Client B for real-server test 8: never acknowledges any host state (`ackState = 0uL`) and keeps all received
     * host states so diffs from unacknowledged states (wire fact 17) and full repaints from state 0 (wire fact 26)
     * both apply cleanly.
     */
    private suspend fun runNeverAcknowledgingClient(
        serverAddress: java.net.InetSocketAddress,
        key: MoshKey,
        cols: Int,
        rows: Int,
        readyMarker: String,
        doneMarker: String,
    ): MoshScreen {
        val cipher = MoshCipher(key)
        val zlib = Zlib()
        val assembler = FragmentAssembler()
        val terminal = MoshTerminal()
        val hostStates = HostStateStore(
            initial = MoshScreen.INITIAL,
            maxStates = 10_000,
            applyEvents = terminal::apply,
        )
        val startMark = TimeSource.Monotonic.markNow()
        var nextSequence = 0L
        var nextInstructionId = 1uL
        var userState = 1uL
        var ackedUserState = 0uL
        var gateSent = false
        val userEvents = mutableListOf<Pair<ULong, UserEvent>>(1uL to UserEvent.Resize(cols, rows))

        fun nowMs(): Long = startMark.elapsedNow().inWholeMilliseconds

        JvmDatagramPort(serverAddress).use { port ->
            suspend fun sendCurrent() {
                val pendingEvents = userEvents.filter { (state, _) -> state > ackedUserState }.map { it.second }
                val instruction = Instruction(
                    fromState = ackedUserState,
                    toState = if (pendingEvents.isEmpty()) ackedUserState else userState,
                    // Client B never acknowledges any host state.
                    ackState = 0uL,
                    keepState = ackedUserState,
                    diff = if (pendingEvents.isEmpty()) ByteArray(0) else UserDiff(pendingEvents).encode(),
                )
                val fragments = Fragment.split(nextInstructionId++, zlib.compress(instruction.encode()))
                val ts = (nowMs() and 0xFFFFL).toInt()
                for (fragment in fragments) {
                    val datagram = Datagram(
                        direction = Direction.ToServer,
                        sequence = nextSequence++,
                        timestamp = ts,
                        timestampReply = Datagram.NO_TIMESTAMP,
                        fragment = fragment,
                    ).seal(cipher)
                    port.send(datagram)
                }
            }

            sendCurrent()
            var lastSendMs = nowMs()
            return withTimeout(ORACLE_TIMEOUT) {
                while (true) {
                    val packet = kotlinx.coroutines.withTimeoutOrNull(100.milliseconds) {
                        port.incoming.receive()
                    }
                    if (packet != null) {
                        val datagram = Datagram.open(packet, cipher, Direction.ToClient)
                        if (datagram != null) {
                            val instruction = assembler.add(datagram.fragment)
                                ?.let { compressed -> zlib.decompress(compressed, Instruction.MAX_SIZE) }
                                ?.let(Instruction::decode)
                                ?.takeIf { decoded -> decoded.version == Instruction.VERSION }
                            if (instruction != null) {
                                if (instruction.ackState > ackedUserState && instruction.ackState <= userState) {
                                    ackedUserState = instruction.ackState
                                }
                                val diff = HostDiff.decode(instruction.diff)
                                if (diff != null) {
                                    hostStates.apply(instruction.fromState, instruction.toState, diff)
                                }
                                val currentText = hostStates.newest.state.text()
                                if (!gateSent && currentText.contains(readyMarker)) {
                                    gateSent = true
                                    userState++
                                    userEvents += userState to UserEvent.Keys("\n".encodeToByteArray())
                                    sendCurrent()
                                    lastSendMs = nowMs()
                                }
                                if (currentText.contains(doneMarker)) {
                                    return@withTimeout hostStates.newest.state
                                }
                            }
                        }
                    }
                    val now = nowMs()
                    if (now - lastSendMs >= 200L) {
                        sendCurrent()
                        lastSendMs = now
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                hostStates.newest.state
            }
        }
    }

    private fun assertScreensEqual(screenA: MoshScreen, screenB: MoshScreen, seed: Int) {
        assertEquals(screenA.columns, screenB.columns, "seed=$seed columns")
        assertEquals(screenA.rows, screenB.rows, "seed=$seed rows")
        assertEquals(screenA.cursorRow, screenB.cursorRow, "seed=$seed cursorRow")
        assertEquals(screenA.cursorColumn, screenB.cursorColumn, "seed=$seed cursorColumn")
        assertEquals(screenA.modes, screenB.modes, "seed=$seed modes")
        assertEquals(screenA.title, screenB.title, "seed=$seed title")
        for (rowIdx in 0 until screenA.rows) {
            val rowA = screenA.row(rowIdx)
            val rowB = screenB.row(rowIdx)
            for (colIdx in 0 until screenA.columns) {
                val coveredA = rowA.isCovered(colIdx)
                val coveredB = rowB.isCovered(colIdx)
                assertEquals(coveredA, coveredB, "seed=$seed covered at ($rowIdx,$colIdx)")
                if (coveredA) continue
                val cellA = rowA[colIdx]
                val cellB = rowB[colIdx]
                // mosh-server can emit either an erase (empty cell) or a space for a blank cell with the same style.
                assertEquals(
                    cellA.text.ifEmpty { " " },
                    cellB.text.ifEmpty { " " },
                    "seed=$seed text at ($rowIdx,$colIdx): A=$cellA B=$cellB",
                )
                assertEquals(cellA.wide, cellB.wide, "seed=$seed wide at ($rowIdx,$colIdx)")
                assertEquals(cellA.style, cellB.style, "seed=$seed style at ($rowIdx,$colIdx)")
                assertEquals(
                    MoshSurfaceComposer.toCellData(cellA, screenA.modes.reverseVideo),
                    MoshSurfaceComposer.toCellData(cellB, screenB.modes.reverseVideo),
                    "seed=$seed composed cell at ($rowIdx,$colIdx)",
                )
            }
        }
    }

    private fun generateOracleChunks(seed: Int, cols: Int, rows: Int, sentinel: String): List<ByteArray> {
        val random = Random(seed)
        val chunks = ArrayList<ByteArray>(20)
        chunks += "\u001b[2J\u001b[H\u001b]2;oracle-$seed\u0007".encodeToByteArray()

        repeat(18) { step ->
            val sb = StringBuilder()
            repeat(12) {
                when (random.nextInt(10)) {
                    0 -> {
                        val r = random.nextInt(1, rows + 1)
                        val c = random.nextInt(1, cols + 1)
                        sb.append("\u001b[$r;${c}H")
                    }
                    1 -> {
                        val fg = random.nextInt(30, 38)
                        val bg = random.nextInt(40, 48)
                        val bold = if (random.nextBoolean()) "1;" else ""
                        val italic = if (random.nextBoolean()) "3;" else ""
                        val underline = if (random.nextBoolean()) "4;" else ""
                        sb.append("\u001b[0;$bold$italic$underline$fg;${bg}m")
                    }
                    2 -> {
                        val r = random.nextInt(256)
                        val g = random.nextInt(256)
                        val b = random.nextInt(256)
                        val idx = random.nextInt(256)
                        sb.append("\u001b[0;38;2;$r;$g;$b;48;5;${idx}m")
                    }
                    3 -> {
                        val len = random.nextInt(3, 18)
                        repeat(len) { sb.append('a' + random.nextInt(26)) }
                    }
                    4 -> {
                        // Wide CJK / Hangul characters and combining marks.
                        val samples = listOf("中", "가", "e\u0301", "漢", "A\u0301")
                        sb.append(samples[random.nextInt(samples.size)])
                    }
                    5 -> sb.append("\u001b[K")
                    6 -> sb.append("\u001b[${random.nextInt(1, 6)}X")
                    7 -> {
                        val top = random.nextInt(1, (rows / 2).coerceAtLeast(2))
                        val bottom = random.nextInt(top + 1, rows + 1)
                        sb.append("\u001b[$top;${bottom}r\u001b[$bottom;1Hscroll-$step\n\u001b[r")
                    }
                    8 -> sb.append("\b").append('0' + random.nextInt(10))
                    else -> {
                        // Write past right margin to exercise autowrap.
                        sb.append("\u001b[${random.nextInt(1, rows)};${(cols - 2).coerceAtLeast(1)}HWRAP123")
                    }
                }
            }
            chunks += sb.toString().encodeToByteArray()
        }

        // Final chunk sets deterministic title, modes, resets style, and writes the sentinel on the last row.
        val finalChunk = "\u001b[0m\u001b[?25h\u001b[?1002h\u001b[?1006h\u001b]2;oracle-final-$seed\u0007" +
            "\u001b[$rows;1H\u001b[2K$sentinel"
        chunks += finalChunk.encodeToByteArray()
        return chunks
    }

    private fun buildLargeTruecolorPaint(cols: Int, rows: Int, sentinel: String): ByteArray {
        val sb = StringBuilder(cols * rows * 36)
        sb.append("\u001b[0m\u001b[2J\u001b[H")
        for (rowIndex in 0 until rows - 1) {
            sb.append("\u001b[${rowIndex + 1};1H")
            for (colIndex in 0 until cols) {
                val fgR = (rowIndex * 3) and 0xFF
                val fgG = (colIndex * 5) and 0xFF
                val fgB = ((rowIndex + colIndex) * 7) and 0xFF
                val bgR = (255 - rowIndex) and 0xFF
                val bgG = (colIndex * 2) and 0xFF
                val bgB = (rowIndex * 2) and 0xFF
                val ch = '!' + ((rowIndex * 13 + colIndex * 7) % 90)
                sb.append("\u001b[38;2;$fgR;$fgG;$fgB;48;2;$bgR;$bgG;${bgB}m$ch")
            }
        }
        sb.append("\u001b[0m\u001b[$rows;1H$sentinel")
        return sb.toString().encodeToByteArray()
    }

    private data class WidthFixtureEntry(
        val hex: String,
        val codePoint: Int,
        val expectedWidth: Int,
        val minGlibc: GlibcVersion,
        val name: String,
    )

    private data class GlibcVersion(val major: Int, val minor: Int) : Comparable<GlibcVersion> {
        override fun compareTo(other: GlibcVersion): Int =
            if (major != other.major) major.compareTo(other.major) else minor.compareTo(other.minor)

        override fun toString(): String = "$major.$minor"

        companion object {
            fun parse(text: String): GlibcVersion {
                val parts = text.split('.')
                return GlibcVersion(parts[0].toInt(), parts[1].toInt())
            }
        }
    }

    private fun loadWidthFixture(): List<WidthFixtureEntry> {
        val stream = assertNotNull(
            MoshRealServerSurfaceTest::class.java.getResourceAsStream("/mosh/width-probe-fixture.txt"),
            "Missing /mosh/width-probe-fixture.txt resource.",
        )
        return stream.bufferedReader().readLines()
            .map { line -> line.trim() }
            .filter { line -> line.isNotEmpty() && !line.startsWith("#") }
            .map { line ->
                val parts = line.split(Regex("\\s+"), limit = 4)
                WidthFixtureEntry(
                    hex = parts[0],
                    codePoint = parts[0].toInt(16),
                    expectedWidth = parts[1].toInt(),
                    minGlibc = GlibcVersion.parse(parts[2]),
                    name = parts[3],
                )
            }
    }

    private fun detectHostGlibcVersion(): GlibcVersion? = try {
        val process = ProcessBuilder("ldd", "--version").redirectErrorStream(true).start()
        val firstLine = process.inputStream.bufferedReader().readLine().orEmpty()
        process.waitFor()
        Regex("""(\d+\.\d+)\s*$""").find(firstLine)?.groupValues?.get(1)?.let(GlibcVersion::parse)
    } catch (_: Exception) {
        null
    }

    private fun codePointToString(codePoint: Int): String = String(Character.toChars(codePoint))

    private fun runRealTest(block: suspend (CoroutineScope) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            block(scope)
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        val TIMEOUT = 15.seconds
        val ORACLE_TIMEOUT = 25.seconds
        val LARGE_PAINT_TIMEOUT = 20.seconds
        val log = Arbor.tag("MoshRealServerSurfaceTest")
    }
}
