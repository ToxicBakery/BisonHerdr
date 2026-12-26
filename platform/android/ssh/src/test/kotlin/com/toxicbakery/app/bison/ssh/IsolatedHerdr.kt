package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.protocol.ClientShellEndpointRequest
import com.toxicbakery.app.bison.protocol.HerdrRpcBuilder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume

/**
 * Starts an isolated Herdr server under `env -i` with a temporary `HOME` and a fake `claude` agent.
 *
 * Each command runs with `env -i`, so the helper never connects to the Herdr of the developer. [startOrSkip] skips
 * with JUnit [Assume] when Linux, `herdr`, `python3`, `setsid`, or `env` is absent, or when the Unix socket path is
 * longer than [MAX_SOCKET_PATH_BYTES] bytes.
 */
internal class IsolatedHerdr private constructor(
    private val herdrPath: String,
    private val python3Path: String,
    private val setsidPath: String,
    private val envPath: String,
    private val rootDir: Path,
    private val homeDir: Path,
    private val binDir: Path,
    private val sessionName: String,
) : AutoCloseable {

    /** One read that the fake agent wrote to `agent-input.log`. */
    internal class AgentInputChunk(
        val seconds: Double,
        val bytes: ByteArray,
    )

    private class CommandResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
    )

    private val serverLogFile: File = rootDir.resolve("server.log").toFile()
    private val socketPath: Path = homeDir.resolve(".config/herdr/sessions/$sessionName/herdr.sock")
    private val agentInputLog: File = homeDir.resolve("agent-input.log").toFile()
    private var serverProcess: Process? = null

    /** Public pane ID of the pane that runs the fake `claude` agent. */
    lateinit var paneId: String
        private set

    /**
     * Starts the isolated server, creates one workspace, starts the fake `claude` agent, and waits until Herdr
     * reports the agent and the pane shows its ready line.
     */
    fun start() {
        writeFakeClaudeScript()

        val serverCommand = listOf(setsidPath) + herdrCommand("server")
        val process = ProcessBuilder(serverCommand)
            .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
            .redirectErrorStream(true)
            .redirectOutput(serverLogFile)
            .start()
        serverProcess = process

        waitForSocket(process)

        val workspaceRes = runHerdr(
            "workspace",
            "create",
            "--cwd",
            homeDir.toAbsolutePath().toString(),
            "--label",
            "test",
            "--focus",
        )
        check(workspaceRes.exitCode == 0) {
            "workspace create failed (exit ${workspaceRes.exitCode}).\n" +
                "stdout: ${workspaceRes.stdout}\nstderr: ${workspaceRes.stderr}\nserver.log:\n${readServerLog()}"
        }
        val workspaceJson = Json.parseToJsonElement(workspaceRes.stdout.trim()).jsonObject
        val createdPaneId = workspaceJson["result"]?.jsonObject
            ?.get("root_pane")?.jsonObject
            ?.get("pane_id")?.jsonPrimitive?.content
        check(!createdPaneId.isNullOrBlank()) {
            "workspace create returned no root_pane.pane_id.\nstdout: ${workspaceRes.stdout}\n" +
                "server.log:\n${readServerLog()}"
        }
        paneId = createdPaneId

        val runRes = runHerdr("pane", "run", paneId, "claude")
        check(runRes.exitCode == 0) {
            "pane run failed (exit ${runRes.exitCode}).\nstdout: ${runRes.stdout}\nstderr: ${runRes.stderr}"
        }

        waitForClaudeAgent(paneId)
        waitForAgentReady(paneId)
    }

    /** Sends one NDJSON [line] to `herdr remote-api-bridge` and returns the first JSON object from stdout. */
    fun request(line: String): JsonObject {
        val input = if (line.endsWith("\n")) line else "$line\n"
        val res = runHerdr("remote-api-bridge", stdinText = input)
        val firstLine = res.stdout.lineSequence().firstOrNull { it.isNotBlank() }
            ?: error(
                "remote-api-bridge returned no output (exit ${res.exitCode}).\n" +
                    "stdin: $input\nstderr: ${res.stderr}\nserver.log:\n${readServerLog()}",
            )
        return Json.parseToJsonElement(firstLine).jsonObject
    }

    /** Sends [request] over `herdr remote-api-bridge` and returns the first JSON object from stdout. */
    fun request(request: ClientShellEndpointRequest): JsonObject =
        request(HerdrRpcBuilder.toNdjsonLine(request))

    /** Reads all chunks from `agent-input.log`. */
    fun agentInput(): List<AgentInputChunk> {
        if (!agentInputLog.isFile) return emptyList()
        return agentInputLog.readLines(Charsets.UTF_8).mapNotNull { line ->
            val trimmed = line.trim()
            val spaceIdx = trimmed.indexOf(' ')
            if (spaceIdx <= 0 || spaceIdx >= trimmed.lastIndex) return@mapNotNull null
            val seconds = trimmed.substring(0, spaceIdx).toDoubleOrNull() ?: return@mapNotNull null
            val hex = trimmed.substring(spaceIdx + 1)
            if (hex.length % 2 != 0) return@mapNotNull null
            AgentInputChunk(seconds = seconds, bytes = decodeHex(hex))
        }
    }

    /** Returns the current line count of `agent-input.log` for use with [agentInputSince] and [awaitAgentInput]. */
    fun inputMark(): Int = agentInput().size

    /** Returns the input chunks written after [mark]. */
    fun agentInputSince(mark: Int): List<AgentInputChunk> {
        val all = agentInput()
        return if (mark >= all.size) emptyList() else all.subList(mark, all.size)
    }

    /**
     * Polls [agentInputSince] each [INPUT_POLL_MS] ms up to [timeoutMs] ms until [condition] returns true, and returns
     * the observed chunks.
     */
    fun awaitAgentInput(
        mark: Int,
        timeoutMs: Long = INPUT_WAIT_TIMEOUT_MS,
        condition: (List<AgentInputChunk>) -> Boolean,
    ): List<AgentInputChunk> {
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var chunks = agentInputSince(mark)
        while (!condition(chunks) && System.nanoTime() < deadlineNanos) {
            Thread.sleep(INPUT_POLL_MS)
            chunks = agentInputSince(mark)
        }
        return chunks
    }

    override fun close() {
        val process = serverProcess
        serverProcess = null
        try {
            if (process != null && process.isAlive) {
                val _ = runCatching { runHerdr("server", "stop") }
                val stopped = runCatching {
                    process.waitFor(SERVER_STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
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

    private fun writeFakeClaudeScript() {
        val body = IsolatedHerdr::class.java.getResourceAsStream(FAKE_AGENT_RESOURCE)
            ?.bufferedReader(Charsets.UTF_8)
            ?.use { it.readText() }
            ?: error("Resource $FAKE_AGENT_RESOURCE not found on test classpath.")
        val scriptFile = binDir.resolve("claude").toFile()
        scriptFile.writeText("#!$python3Path\n$body", Charsets.UTF_8)
        check(scriptFile.setExecutable(true, false)) { "Cannot make $scriptFile executable." }
    }

    private fun waitForSocket(process: Process) {
        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(START_TIMEOUT_SECONDS)
        while (System.nanoTime() < deadlineNanos) {
            if (Files.exists(socketPath)) return
            if (!process.isAlive) {
                error("Herdr server exited early (exit ${process.exitValue()}).\nserver.log:\n${readServerLog()}")
            }
            Thread.sleep(SOCKET_POLL_MS)
        }
        error("Herdr socket did not appear within ${START_TIMEOUT_SECONDS}s: $socketPath\nserver.log:\n${readServerLog()}")
    }

    private fun waitForClaudeAgent(targetPaneId: String) {
        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(AGENT_DETECT_TIMEOUT_SECONDS)
        var lastOutput = ""
        while (System.nanoTime() < deadlineNanos) {
            val res = runHerdr("agent", "list")
            lastOutput = res.stdout
            if (res.exitCode == 0 && hasClaudeAgent(res.stdout, targetPaneId)) {
                return
            }
            Thread.sleep(AGENT_POLL_MS)
        }
        error(
            "Herdr did not report claude on $targetPaneId within ${AGENT_DETECT_TIMEOUT_SECONDS}s.\n" +
                "last agent list: $lastOutput\nserver.log:\n${readServerLog()}",
        )
    }

    private fun waitForAgentReady(targetPaneId: String) {
        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(AGENT_READY_TIMEOUT_SECONDS)
        var lastRead = ""
        while (System.nanoTime() < deadlineNanos) {
            val resp = runCatching {
                request(HerdrRpcBuilder.paneRead(paneId = targetPaneId, source = "visible"))
            }.getOrNull()
            lastRead = resp?.toString().orEmpty()
            val text = (resp?.get("result") as? JsonObject)?.let { result ->
                ((result["read"] as? JsonObject)?.get("text") as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: (result["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            }
            if (agentInputLog.isFile && text?.contains("fake claude ready") == true) {
                return
            }
            Thread.sleep(SOCKET_POLL_MS)
        }
        error(
            "Fake claude did not print its ready line within ${AGENT_READY_TIMEOUT_SECONDS}s.\n" +
                "last pane.read: $lastRead\nserver.log:\n${readServerLog()}",
        )
    }

    private fun herdrCommand(vararg args: String): List<String> = buildList {
        add(envPath)
        add("-i")
        add("HOME=${homeDir.toAbsolutePath()}")
        add("PATH=${binDir.toAbsolutePath()}:/usr/bin:/bin")
        add("TERM=xterm-256color")
        add(herdrPath)
        add("--session")
        add(sessionName)
        addAll(args)
    }

    private fun runHerdr(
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

        val stdoutBuffer = ByteArrayOutputStream()
        val stderrBuffer = ByteArrayOutputStream()
        val stdoutThread = Thread { process.inputStream.copyTo(stdoutBuffer) }.apply {
            isDaemon = true
            start()
        }
        val stderrThread = Thread { process.errorStream.copyTo(stderrBuffer) }.apply {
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
            stdoutThread.join(1_000)
            stderrThread.join(1_000)
            error(
                "Herdr command timed out after ${timeoutSeconds}s: ${command.joinToString(" ")}\n" +
                    "stdout: ${stdoutBuffer.toByteArray().toString(Charsets.UTF_8)}\n" +
                    "stderr: ${stderrBuffer.toByteArray().toString(Charsets.UTF_8)}\n" +
                    "server.log:\n${readServerLog()}",
            )
        }

        stdoutThread.join(2_000)
        stderrThread.join(2_000)
        return CommandResult(
            exitCode = process.exitValue(),
            stdout = stdoutBuffer.toByteArray().toString(Charsets.UTF_8),
            stderr = stderrBuffer.toByteArray().toString(Charsets.UTF_8),
        )
    }

    private fun readServerLog(): String =
        if (serverLogFile.isFile) serverLogFile.readText(Charsets.UTF_8) else "(no server.log)"

    companion object {
        private const val FAKE_AGENT_RESOURCE = "/fake-agent-claude.py"
        private const val SESSION_NAME = "t"
        private const val MAX_SOCKET_PATH_BYTES = 100
        private const val COMMAND_TIMEOUT_SECONDS = 10L
        private const val START_TIMEOUT_SECONDS = 10L
        private const val AGENT_DETECT_TIMEOUT_SECONDS = 10L
        private const val AGENT_READY_TIMEOUT_SECONDS = 5L
        private const val SERVER_STOP_TIMEOUT_SECONDS = 5L
        private const val SOCKET_POLL_MS = 100L
        private const val AGENT_POLL_MS = 200L
        private const val INPUT_POLL_MS = 50L
        private const val INPUT_WAIT_TIMEOUT_MS = 5_000L

        /**
         * Creates and starts an [IsolatedHerdr], or skips the caller with JUnit [Assume] when the environment does not
         * meet the requirements.
         */
        fun startOrSkip(): IsolatedHerdr {
            val osName = System.getProperty("os.name").orEmpty()
            Assume.assumeTrue("IsolatedHerdr needs Linux (found $osName).", osName.contains("Linux", ignoreCase = true))

            val herdrPath = resolveHerdrPath()
            Assume.assumeTrue("Herdr is not available (set BISON_TEST_HERDR or add herdr to PATH).", herdrPath != null)

            val python3Path = findOnPath("python3")
            Assume.assumeTrue("python3 is not on PATH.", python3Path != null)

            val setsidPath = findOnPath("setsid", fallbacks = listOf("/usr/bin/setsid", "/bin/setsid"))
            Assume.assumeTrue("setsid is not available.", setsidPath != null)

            val envPath = findOnPath("env", fallbacks = listOf("/usr/bin/env", "/bin/env"))
            Assume.assumeTrue("env is not available.", envPath != null)

            val rootDir = Files.createTempDirectory("bh")
            val homeDir = Files.createDirectories(rootDir.resolve("home"))
            val binDir = Files.createDirectories(rootDir.resolve("bin"))
            val socketPath = homeDir.resolve(".config/herdr/sessions/$SESSION_NAME/herdr.sock")
            val socketPathBytes = socketPath.toAbsolutePath().toString().toByteArray(Charsets.UTF_8).size
            if (socketPathBytes > MAX_SOCKET_PATH_BYTES) {
                rootDir.toFile().deleteRecursively()
                Assume.assumeTrue(
                    "The Herdr Unix socket path is longer than $MAX_SOCKET_PATH_BYTES bytes " +
                        "($socketPathBytes): $socketPath",
                    false,
                )
            }

            val instance = IsolatedHerdr(
                herdrPath = herdrPath!!,
                python3Path = python3Path!!,
                setsidPath = setsidPath!!,
                envPath = envPath!!,
                rootDir = rootDir,
                homeDir = homeDir,
                binDir = binDir,
                sessionName = SESSION_NAME,
            )
            try {
                instance.start()
            } catch (error: Throwable) {
                instance.close()
                throw error
            }
            return instance
        }

        private fun resolveHerdrPath(): String? {
            val configured = System.getenv("BISON_TEST_HERDR")?.trim()?.takeIf { it.isNotEmpty() }
            if (configured != null) {
                val file = File(configured)
                return if (file.isAbsolute && file.isFile && file.canExecute()) file.absolutePath else null
            }
            return findOnPath("herdr")
        }

        private fun findOnPath(name: String, fallbacks: List<String> = emptyList()): String? {
            val pathEnv = System.getenv("PATH").orEmpty()
            for (dir in pathEnv.split(File.pathSeparatorChar)) {
                if (dir.isBlank()) continue
                val candidate = File(dir, name)
                if (candidate.isFile && candidate.canExecute()) {
                    return candidate.absolutePath
                }
            }
            for (fallback in fallbacks) {
                val candidate = File(fallback)
                if (candidate.isFile && candidate.canExecute()) {
                    return candidate.absolutePath
                }
            }
            return null
        }

        private fun hasClaudeAgent(agentListJson: String, paneId: String): Boolean {
            val trimmed = agentListJson.trim()
            if (trimmed.isEmpty()) return false
            val root = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull() ?: return false
            val agents = when (root) {
                is JsonArray -> root
                is JsonObject -> root["result"]?.jsonObject?.get("agents")?.jsonArray
                    ?: root["agents"]?.jsonArray
                    ?: return false
                else -> return false
            }
            return agents.any { element ->
                val obj = element as? JsonObject ?: return@any false
                val agentKind = (obj["agent"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val agentPaneId = (obj["pane_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                agentKind == "claude" && agentPaneId == paneId
            }
        }

        private fun decodeHex(hex: String): ByteArray =
            ByteArray(hex.length / 2) { index ->
                val hi = hex[index * 2].digitToInt(16)
                val lo = hex[index * 2 + 1].digitToInt(16)
                ((hi shl 4) or lo).toByte()
            }
    }
}
