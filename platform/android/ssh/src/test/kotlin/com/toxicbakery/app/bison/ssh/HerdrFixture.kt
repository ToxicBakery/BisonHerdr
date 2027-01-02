package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.mosh.ssp.DatagramPort
import com.toxicbakery.app.bison.mosh.ssp.JvmDatagramPort
import com.toxicbakery.app.bison.protocol.ClientShellEndpointRequest
import com.toxicbakery.app.bison.protocol.HerdrRpcBuilder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume

/**
 * Isolated test fixture that runs a real Herdr binary (`BISON_HERDR_BIN` or `BISON_HERDR_090_BIN`) under `env -i`
 * with a temporary `HOME` and a short Unix socket path.
 *
 * Removes all `HERDR_*` environment variables so tests never reach a live Herdr instance of the user (decision 7).
 */
internal class HerdrFixture private constructor(
    val herdrPath: String,
    val sessionName: String,
    val rootDir: Path,
    val homeDir: Path,
    private val envPath: String,
    private val setsidPath: String,
) : AutoCloseable {

    /** One raw byte chunk recorded by [TerminalProbeMain]. */
    internal class ProbeChunk(
        val nanos: Long,
        val bytes: ByteArray,
    )

    internal data class CommandResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
    )

    internal data class PaneIdentity(
        val paneId: String,
        val terminalId: String,
    )

    private val serverLogFile: File = rootDir.resolve("server.log").toFile()
    val socketPath: Path = homeDir.resolve(".config/herdr/sessions/$sessionName/herdr.sock")
    private var serverProcess: Process? = null
    private var probeCounter: Int = 0

    lateinit var initialPane: PaneIdentity
        private set

    fun start() {
        val serverCommand = listOf(setsidPath) + herdrCommand("server")
        val process = ProcessBuilder(serverCommand)
            .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
            .redirectErrorStream(true)
            .redirectOutput(serverLogFile)
            .start()
        serverProcess = process
        waitForSocket(process)

        val wsRes = runHerdr(
            "workspace",
            "create",
            "--cwd",
            homeDir.toAbsolutePath().toString(),
            "--label",
            "test",
            "--focus",
        )
        check(wsRes.exitCode == 0) {
            "workspace create failed (exit ${wsRes.exitCode}).\n" +
                "stdout: ${wsRes.stdout}\nstderr: ${wsRes.stderr}\nserver.log:\n${readServerLog()}"
        }
        initialPane = readFirstPaneIdentity()
    }

    /** Reads the first pane's `pane_id` and `terminal_id` from `herdr api snapshot`. */
    fun readFirstPaneIdentity(): PaneIdentity {
        val snap = snapshotObject()
        val panes = snap["panes"]?.jsonArray.orEmpty()
        for (el in panes) {
            val obj = el.jsonObject
            val paneId = (obj["pane_id"] ?: obj["id"])?.jsonPrimitive?.contentOrNull
            val terminalId = obj["terminal_id"]?.jsonPrimitive?.contentOrNull
            if (!paneId.isNullOrBlank() && !terminalId.isNullOrBlank()) {
                return PaneIdentity(paneId = paneId, terminalId = terminalId)
            }
        }
        error("No pane with terminal_id in snapshot.\nserver.log:\n${readServerLog()}")
    }

    /** Returns the parsed `result.snapshot` JSON object from `herdr api snapshot`. */
    fun snapshotObject(): JsonObject {
        val res = runHerdr("api", "snapshot")
        check(res.exitCode == 0) {
            "api snapshot failed (exit ${res.exitCode}).\nstdout: ${res.stdout}\nstderr: ${res.stderr}"
        }
        val root = json.parseToJsonElement(res.stdout.trim()).jsonObject
        val result = root["result"]?.jsonObject ?: root
        return result["snapshot"]?.jsonObject ?: result
    }

    /** Returns the current `scroll.offset_from_bottom` of [paneId] from `herdr api snapshot`. */
    fun paneScrollOffset(paneId: String): Int {
        val panes = snapshotObject()["panes"] as? JsonArray ?: return 0
        val pane = panes.firstOrNull { el ->
            val obj = el as? JsonObject ?: return@firstOrNull false
            ((obj["pane_id"] ?: obj["id"]) as? JsonPrimitive)?.contentOrNull == paneId
        } as? JsonObject ?: return 0
        val scroll = pane["scroll"] as? JsonObject ?: return 0
        return (scroll["offset_from_bottom"] as? JsonPrimitive)?.intOrNull ?: 0
    }

    /** Sends one NDJSON [request] to `herdr remote-api-bridge` and returns the parsed JSON object. */
    fun bridgeRequest(request: ClientShellEndpointRequest): JsonObject {
        val line = HerdrRpcBuilder.toNdjsonLine(request)
        val res = runHerdr("remote-api-bridge", stdinText = line)
        val firstLine = res.stdout.lineSequence().firstOrNull { it.isNotBlank() }
            ?: error(
                "remote-api-bridge returned no output (exit ${res.exitCode}).\n" +
                    "stdin: $line\nstderr: ${res.stderr}\nserver.log:\n${readServerLog()}",
            )
        return json.parseToJsonElement(firstLine).jsonObject
    }

    /** Reads the visible text of [paneId] via `herdr pane read` (works on both Herdr 0.9.0 and 0.9.5). */
    fun readVisiblePaneText(paneId: String): String {
        val res = runHerdr("pane", "read", paneId, "--source", "visible")
        val trimmed = res.stdout.trim()
        if (trimmed.startsWith("{")) {
            val resp = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull()
            val result = resp?.get("result") as? JsonObject
            val read = result?.get("read") as? JsonObject
            val jsonText = (read?.get("text") as? JsonPrimitive)?.contentOrNull
                ?: (result?.get("text") as? JsonPrimitive)?.contentOrNull
            if (jsonText != null) return jsonText
        }
        return res.stdout
    }

    /**
     * Starts [TerminalProbeMain] in [paneId] with [mode] (`keypad`, `raw`, or `kitty`) and waits until `PROBE_READY`
     * appears on the pane and the probe log file exists. Returns the probe log [File].
     */
    fun startProbeInPane(paneId: String, mode: String): File {
        probeCounter++
        val logFile = rootDir.resolve("probe-$mode-$probeCounter.log").toFile()
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val classpath = System.getProperty("java.class.path").orEmpty()
        val launcher = rootDir.resolve("run-probe-$probeCounter.sh").toFile()
        launcher.writeText(
            """
            #!/bin/sh
            stty raw -echo
            exec ${shellQuote(javaBin)} -cp ${shellQuote(classpath)} com.toxicbakery.app.bison.ssh.TerminalProbeMain ${shellQuote(mode)} ${shellQuote(logFile.absolutePath)}
            """.trimIndent() + "\n",
            Charsets.UTF_8,
        )
        check(launcher.setExecutable(true, false)) { "Cannot make $launcher executable." }

        val runRes = runHerdr("pane", "run", paneId, launcher.absolutePath)
        check(runRes.exitCode == 0) {
            "pane run probe failed (exit ${runRes.exitCode}).\nstdout: ${runRes.stdout}\nstderr: ${runRes.stderr}"
        }

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PROBE_READY_TIMEOUT_SECONDS)
        while (System.nanoTime() < deadline) {
            if (logFile.isFile && readVisiblePaneText(paneId).contains("PROBE_READY")) {
                return logFile
            }
            Thread.sleep(50L)
        }
        error(
            "Probe ($mode) did not print PROBE_READY in $paneId within ${PROBE_READY_TIMEOUT_SECONDS}s.\n" +
                "pane text:\n${readVisiblePaneText(paneId)}\nserver.log:\n${readServerLog()}",
        )
    }

    /**
     * Starts an interactive `bash --norc --noprofile` shell in [paneId] with bracketed paste turned on and waits until
     * the shell prints `BASH_READY`.
     */
    fun startBashWithBracketedPaste(paneId: String): File {
        val markerFile = rootDir.resolve("bash-executed.log").toFile()
        val launcher = rootDir.resolve("run-bash.sh").toFile()
        launcher.writeText(
            """
            #!/bin/sh
            export PS1='PROMPT> '
            export MARKER_FILE=${shellQuote(markerFile.absolutePath)}
            exec bash --norc --noprofile -i
            """.trimIndent() + "\n",
            Charsets.UTF_8,
        )
        check(launcher.setExecutable(true, false))
        val runRes = runHerdr("pane", "run", paneId, launcher.absolutePath)
        check(runRes.exitCode == 0) {
            "pane run bash failed (exit ${runRes.exitCode}).\nstdout: ${runRes.stdout}\nstderr: ${runRes.stderr}"
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PROBE_READY_TIMEOUT_SECONDS)
        while (System.nanoTime() < deadline) {
            if (readVisiblePaneText(paneId).contains("PROMPT>")) {
                break
            }
            Thread.sleep(50L)
        }
        // Turn on readline bracketed paste mode so bash wraps pasted lines without executing each newline.
        bridgeRequest(
            HerdrRpcBuilder.paneSendInput(
                paneId = paneId,
                text = "bind 'set enable-bracketed-paste on'; printf '\\033[?2004h'; echo BASH_READY",
                keys = listOf("Enter"),
                requestId = "init_bash",
            ),
        )
        val readyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PROBE_READY_TIMEOUT_SECONDS)
        while (System.nanoTime() < readyDeadline) {
            if (readVisiblePaneText(paneId).contains("BASH_READY")) {
                return markerFile
            }
            Thread.sleep(50L)
        }
        error("Bash did not print BASH_READY.\npane text:\n${readVisiblePaneText(paneId)}")
    }

    /**
     * Generates a `herdr` wrapper script suitable for [TestSshServer.installHerdr].
     *
     * Strips every `HERDR_*` variable and sets `HOME` to [homeDir] so every SSH and `mosh-server` attach command
     * talks strictly to this isolated Herdr server, never to a live Herdr on the developer machine.
     */
    fun sshHerdrWrapperScript(): String =
        """
        #!/bin/sh
        unset HERDR_SOCKET_PATH HERDR_SESSION HERDR_CONFIG_PATH HERDR_DIR
        export HOME=${shellQuote(homeDir.toAbsolutePath().toString())}
        export XDG_CONFIG_HOME=${shellQuote(homeDir.resolve(".config").toAbsolutePath().toString())}
        if [ "${'$'}1" = "--version" ]; then
          exec ${shellQuote(herdrPath)} --version
        fi
        if [ "${'$'}1" = "--session" ]; then
          exec ${shellQuote(herdrPath)} "${'$'}@"
        fi
        exec ${shellQuote(herdrPath)} --session ${shellQuote(sessionName)} "${'$'}@"
        """.trimIndent() + "\n"

    fun runHerdr(
        vararg args: String,
        stdinText: String? = null,
        timeoutSeconds: Long = COMMAND_TIMEOUT_SECONDS,
    ): CommandResult {
        val command = herdrCommand(*args)
        val builder = ProcessBuilder(command).redirectErrorStream(false)
        if (stdinText == null) {
            builder.redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
        }
        val process = builder.start()
        val stdoutBuf = ByteArrayOutputStream()
        val stderrBuf = ByteArrayOutputStream()
        val outThread = Thread { process.inputStream.copyTo(stdoutBuf) }.apply {
            isDaemon = true
            start()
        }
        val errThread = Thread { process.errorStream.copyTo(stderrBuf) }.apply {
            isDaemon = true
            start()
        }
        if (stdinText != null) {
            process.outputStream.use { out ->
                out.write(stdinText.toByteArray(Charsets.UTF_8))
                out.flush()
            }
        }
        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(2, TimeUnit.SECONDS)
            outThread.join(1_000)
            errThread.join(1_000)
            error(
                "Herdr command timed out after ${timeoutSeconds}s: ${command.joinToString(" ")}\n" +
                    "stdout: ${stdoutBuf.toByteArray().decodeToString()}\n" +
                    "stderr: ${stderrBuf.toByteArray().decodeToString()}\n" +
                    "server.log:\n${readServerLog()}",
            )
        }
        outThread.join(2_000)
        errThread.join(2_000)
        return CommandResult(
            exitCode = process.exitValue(),
            stdout = stdoutBuf.toByteArray().decodeToString(),
            stderr = stderrBuf.toByteArray().decodeToString(),
        )
    }

    override fun close() {
        val process = serverProcess
        serverProcess = null
        try {
            if (process != null && process.isAlive) {
                val _ = runCatching { runHerdr("server", "stop", timeoutSeconds = 5L) }
                val stopped = runCatching {
                    process.waitFor(5, TimeUnit.SECONDS)
                }.getOrDefault(false)
                if (!stopped && process.isAlive) {
                    process.destroyForcibly()
                    val _ = runCatching { process.waitFor(2, TimeUnit.SECONDS) }
                }
            }
        } finally {
            rootDir.toFile().deleteRecursively()
        }
    }

    private fun herdrCommand(vararg args: String): List<String> = buildList {
        add(envPath)
        add("-i")
        add("HOME=${homeDir.toAbsolutePath()}")
        add("XDG_CONFIG_HOME=${homeDir.resolve(".config").toAbsolutePath()}")
        add("PATH=/usr/local/bin:/usr/bin:/bin")
        add("TERM=xterm-256color")
        add(herdrPath)
        add("--session")
        add(sessionName)
        addAll(args)
    }

    private fun waitForSocket(process: Process) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(START_TIMEOUT_SECONDS)
        while (System.nanoTime() < deadline) {
            if (Files.exists(socketPath)) return
            if (!process.isAlive) {
                error("Herdr exited early (exit ${process.exitValue()}).\nserver.log:\n${readServerLog()}")
            }
            Thread.sleep(50L)
        }
        error("Herdr socket did not appear in ${START_TIMEOUT_SECONDS}s: $socketPath\nserver.log:\n${readServerLog()}")
    }

    private fun readServerLog(): String =
        if (serverLogFile.isFile) serverLogFile.readText(Charsets.UTF_8) else "(no server.log)"

    companion object {
        const val HERDR_BIN_ENV = "BISON_HERDR_BIN"
        const val HERDR_090_BIN_ENV = "BISON_HERDR_090_BIN"
        const val REQUIRE_MOSH_ENV = "BISON_REQUIRE_MOSH"

        private const val SESSION_NAME = "t"
        private const val MAX_SOCKET_PATH_BYTES = 100
        private const val START_TIMEOUT_SECONDS = 10L
        private const val COMMAND_TIMEOUT_SECONDS = 15L
        private const val PROBE_READY_TIMEOUT_SECONDS = 10L

        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Starts a [HerdrFixture] using the binary named by [envVar] (`BISON_HERDR_BIN` or `BISON_HERDR_090_BIN`), or
         * skips the test with JUnit [Assume] when the environment variable is unset.
         */
        fun startOrSkip(envVar: String = HERDR_BIN_ENV): HerdrFixture {
            val osName = System.getProperty("os.name").orEmpty()
            Assume.assumeTrue("HerdrFixture needs Linux (found $osName).", osName.contains("Linux", ignoreCase = true))

            val binPath = System.getenv(envVar)?.trim()?.takeIf { it.isNotEmpty() }
            Assume.assumeTrue("$envVar is not set; skipping real Herdr test.", binPath != null)
            val binFile = File(binPath!!)
            check(binFile.isFile && binFile.canExecute()) {
                "$envVar points to a missing or non-executable file: $binPath"
            }

            val moshPath = findOnPath("mosh-server")
            if (moshPath == null) {
                if (System.getenv(REQUIRE_MOSH_ENV) == "1") {
                    error("mosh-server is not on PATH and $REQUIRE_MOSH_ENV=1.")
                }
                Assume.assumeTrue("mosh-server is not on PATH.", false)
            }

            val envPath = findOnPath("env", listOf("/usr/bin/env", "/bin/env"))
                ?: error("env binary not found.")
            val setsidPath = findOnPath("setsid", listOf("/usr/bin/setsid", "/bin/setsid"))
                ?: error("setsid binary not found.")

            val rootDir = Files.createTempDirectory("bh")
            val homeDir = Files.createDirectories(rootDir.resolve("h"))
            val socketPath = homeDir.resolve(".config/herdr/sessions/$SESSION_NAME/herdr.sock")
            val socketBytes = socketPath.toAbsolutePath().toString().toByteArray(Charsets.UTF_8).size
            if (socketBytes > MAX_SOCKET_PATH_BYTES) {
                rootDir.toFile().deleteRecursively()
                Assume.assumeTrue("Socket path exceeds $MAX_SOCKET_PATH_BYTES bytes: $socketPath", false)
            }

            val fixture = HerdrFixture(
                herdrPath = binFile.absolutePath,
                sessionName = SESSION_NAME,
                rootDir = rootDir,
                homeDir = homeDir,
                envPath = envPath,
                setsidPath = setsidPath,
            )
            try {
                fixture.start()
            } catch (error: Throwable) {
                fixture.close()
                throw error
            }
            return fixture
        }

        /** Reads all chunks recorded in [logFile] so far. */
        fun readProbeChunks(logFile: File): List<ProbeChunk> {
            if (!logFile.isFile) return emptyList()
            return logFile.readLines(Charsets.UTF_8).mapNotNull { line ->
                val trimmed = line.trim()
                val sep = trimmed.indexOf(' ')
                if (sep <= 0 || sep >= trimmed.lastIndex) return@mapNotNull null
                val nanos = trimmed.substring(0, sep).toLongOrNull() ?: return@mapNotNull null
                val hex = trimmed.substring(sep + 1)
                if (hex.length % 2 != 0) return@mapNotNull null
                ProbeChunk(nanos = nanos, bytes = decodeHex(hex))
            }
        }

        /** Joins all bytes of [chunks] into one contiguous [ByteArray]. */
        fun concatBytes(chunks: List<ProbeChunk>): ByteArray {
            val total = chunks.sumOf { it.bytes.size }
            val out = ByteArray(total)
            var offset = 0
            for (chunk in chunks) {
                chunk.bytes.copyInto(out, offset)
                offset += chunk.bytes.size
            }
            return out
        }

        /** Polls [logFile] after [mark] until [condition] holds or [timeoutMs] expires. */
        fun awaitProbeChunks(
            logFile: File,
            mark: Int,
            timeoutMs: Long = 10_000L,
            condition: (List<ProbeChunk>) -> Boolean,
        ): List<ProbeChunk> {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (true) {
                val all = readProbeChunks(logFile)
                val slice = if (mark >= all.size) emptyList() else all.subList(mark, all.size)
                if (condition(slice) || System.nanoTime() >= deadline) return slice
                Thread.sleep(15L)
            }
        }

        private fun decodeHex(hex: String): ByteArray =
            ByteArray(hex.length / 2) { i ->
                val hi = hex[i * 2].digitToInt(16)
                val lo = hex[i * 2 + 1].digitToInt(16)
                ((hi shl 4) or lo).toByte()
            }

        private fun findOnPath(name: String, fallbacks: List<String> = emptyList()): String? {
            val pathEnv = System.getenv("PATH").orEmpty()
            for (dir in pathEnv.split(File.pathSeparatorChar)) {
                if (dir.isBlank()) continue
                val file = File(dir, name)
                if (file.isFile && file.canExecute()) return file.absolutePath
            }
            for (fallback in fallbacks) {
                val file = File(fallback)
                if (file.isFile && file.canExecute()) return file.absolutePath
            }
            return null
        }

        private fun shellQuote(value: String): String =
            "'" + value.replace("'", "'\"'\"'") + "'"
    }
}

/**
 * UDP relay wrapper around [JvmDatagramPort] that delays every outgoing and incoming datagram by [delayMs] ms while
 * preserving FIFO order per direction (decision 7: 100 ms UDP relay delay for real Herdr order tests).
 */
internal class DelayedDatagramPort(
    private val delegate: JvmDatagramPort,
    private val delayMs: Long,
) : DatagramPort {

    private val delayedIncoming = Channel<ByteArray>(Channel.UNLIMITED)
    private val sendScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "bison-delayed-udp-send").apply { isDaemon = true }
    }
    private val recvScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "bison-delayed-udp-recv").apply { isDaemon = true }
    }
    private val pumpThread: Thread

    override val remoteAddress: String get() = delegate.remoteAddress
    override val incoming: ReceiveChannel<ByteArray> get() = delayedIncoming

    init {
        pumpThread = Thread(
            {
                runBlocking {
                    for (packet in delegate.incoming) {
                        val copy = packet.copyOf()
                        if (delayMs <= 0L) {
                            delayedIncoming.trySend(copy)
                        } else {
                            recvScheduler.schedule(
                                { delayedIncoming.trySend(copy) },
                                delayMs,
                                TimeUnit.MILLISECONDS,
                            )
                        }
                    }
                    delayedIncoming.close()
                }
            },
            "bison-delayed-udp-pump",
        ).apply {
            isDaemon = true
            start()
        }
    }

    override suspend fun send(datagram: ByteArray) {
        val copy = datagram.copyOf()
        if (delayMs <= 0L) {
            delegate.send(copy)
        } else {
            sendScheduler.schedule(
                {
                    val _ = runCatching { runBlocking { delegate.send(copy) } }
                },
                delayMs,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    override suspend fun reopen() {
        delegate.reopen()
    }

    override fun close() {
        sendScheduler.shutdownNow()
        recvScheduler.shutdownNow()
        delegate.close()
        delayedIncoming.close()
    }
}
