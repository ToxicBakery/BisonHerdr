package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.KeyAlgorithm
import com.toxicbakery.app.bison.model.KnownHost
import com.toxicbakery.app.bison.model.SshAuthMethod
import com.toxicbakery.app.bison.model.TransportMode
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.net.InetSocketAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory
import org.apache.sshd.common.config.keys.AuthorizedKeyEntry
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.session.SessionListener
import org.apache.sshd.common.util.net.SshdSocketAddress
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.keyboard.InteractiveChallenge
import org.apache.sshd.server.auth.keyboard.KeyboardInteractiveAuthenticator
import org.apache.sshd.server.command.CommandFactory
import org.apache.sshd.server.forward.AcceptAllForwardingFilter
import org.apache.sshd.server.forward.ForwardingFilter
import org.apache.sshd.server.forward.RejectAllForwardingFilter
import org.apache.sshd.server.forward.TcpForwardingFilter
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.server.shell.InvertedShellWrapper
import org.apache.sshd.server.shell.ProcessShell

/**
 * An Apache MINA SSHD server on [HOST] for JVM tests of the real SSH path.
 *
 * Each instance has its own in-memory [hostKey]. The first [start] binds a random free port. A [start]
 * after [stop] binds the same [port] again.
 *
 * The server accepts three users:
 * - [PASSWORD_USER] with [PASSWORD] (`password` method).
 * - [KEY_USER] with a key in [authorizedKeys] (`publickey` method). The constructor makes the [KEY_ALIAS]
 *   key of [keyManager] and adds it. The JVM has no AndroidKeyStore, so the default [keyManager] makes
 *   software keys.
 * - [INTERACTIVE_USER] with the answers of [interactivePrompts] (`keyboard-interactive` method).
 *
 * An `exec` request runs `sh -c <command>` on the test machine, with [name] in the environment variable
 * [NAME_VARIABLE]. A test with two servers can thus tell which server ran a command. A command finds the programs
 * in [binDirectory] before the programs of the test machine. Each command has its own [commandHome], a new
 * environment, and the fixed [BASE_PATH], so it never gets to a real `herdr` of the test machine (see [TestHerdr]).
 * When [allowTcpForwarding] is true, the server opens `direct-tcpip` channels, so a test can use it as a ProxyJump
 * bastion. [directTcpipTargets] records the `host:port` of each channel that a client asked for.
 *
 * [credentialChecks] counts the login requests that get to an authenticator. A test uses it to prove that a
 * client sent no credentials, for example after a host key check stopped the connection.
 */
internal class TestSshServer(
    val keyManager: AndroidKeystoreKeyManager = AndroidKeystoreKeyManager(allowSoftwareKeys = true),
    val keyAlgorithm: KeyAlgorithm = KeyAlgorithm.Ed25519,
    private val allowTcpForwarding: Boolean = false,
    val name: String = "test-ssh-server",
) : AutoCloseable {

    /** One `keyboard-interactive` prompt and the answer that the server accepts. */
    data class InteractivePrompt(
        val prompt: String,
        val answer: String,
        val echo: Boolean = false,
    )

    /** The host key that the server sends to each new session. A test can set a new key at any time. */
    @Volatile
    var hostKey: KeyPair = newHostKey()

    /**
     * More host keys that the server offers to each new session after [hostKey]. A test sets them to add a key of
     * a new type to a server that the client knows already.
     */
    @Volatile
    var extraHostKeys: List<KeyPair> = emptyList()

    /**
     * A directory at the start of the `PATH` of each `exec` command, or null. A test puts a script in it, so that a
     * command finds a program that the test machine does not have, for example `mosh-server`.
     */
    @Volatile
    var binDirectory: File? = null

    /** Makes the install of a `herdr` and the change of [homeDirectory] one step. */
    private val herdrLock = Any()

    /**
     * The `HOME` of each `exec` command, or null for a temporary home of this server. See [commandHome]. A new home
     * gets [TestHerdr.NO_HERDR_SCRIPT] at once when it has no `herdr`.
     */
    @Volatile
    var homeDirectory: File? = null
        set(value) {
            synchronized(herdrLock) {
                field = value
                installStubWhenNoHerdr()
            }
        }

    private val temporaryHome: File = createTempDirectory("bison-test-ssh-home").toFile()

    init {
        installStubWhenNoHerdr()
    }

    /**
     * The `HOME` of each `exec` command: [homeDirectory], or a temporary directory of this server. The name is not
     * `home`, so that `TestSshServer().apply { homeDirectory = home }` in a test still finds the `home` of the test.
     *
     * The client workers put `$HOME/.local/bin` first on the `PATH`. The server puts [TestHerdr.NO_HERDR_SCRIPT] in
     * that directory when the server starts and when [homeDirectory] changes, if the directory has no `herdr`. Thus
     * no command gets to a real `herdr` of the test machine. A test that needs a Herdr installs a fake with
     * [installHerdr].
     */
    val commandHome: File
        get() = homeDirectory ?: temporaryHome

    /** Puts [script] in the `herdr` of [commandHome] ([TestHerdr.HERDR_PATH]), and returns that file. */
    fun installHerdr(script: String): File = synchronized(herdrLock) { writeHerdr(script) }

    private fun installStubWhenNoHerdr() {
        synchronized(herdrLock) {
            if (!File(commandHome, TestHerdr.HERDR_PATH).exists()) writeHerdr(TestHerdr.NO_HERDR_SCRIPT)
        }
    }

    /**
     * Writes [script] to a temporary file with the execute bit, and then moves that file to the `herdr` of
     * [commandHome] in one step. Thus a command never finds a `herdr` that is not complete or not executable.
     */
    private fun writeHerdr(script: String): File {
        val herdr = File(commandHome, TestHerdr.HERDR_PATH)
        val directory = checkNotNull(herdr.parentFile).apply { mkdirs() }
        val temporary = File.createTempFile("herdr", ".tmp", directory)
        temporary.writeText(script)
        temporary.setExecutable(true)
        Files.move(
            temporary.toPath(),
            herdr.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
        return herdr
    }

    /** The keys that [KEY_USER] can log in with. */
    val authorizedKeys: MutableList<PublicKey> = CopyOnWriteArrayList()

    /** The prompts that the server sends to [INTERACTIVE_USER]. The login passes when all answers are correct. */
    @Volatile
    var interactivePrompts: List<InteractivePrompt> = listOf(InteractivePrompt(prompt = "Password: ", answer = PASSWORD))

    /**
     * When false, the server does not offer the `password` method, so a client can log in to [INTERACTIVE_USER] only
     * with the `keyboard-interactive` method. A change has an effect at the next [start].
     */
    @Volatile
    var offerPasswordMethod: Boolean = true

    private val credentialCheckCount = AtomicInteger()
    private val openedSessionCount = AtomicInteger()
    private val authenticatedSessionCount = AtomicInteger()

    private val directTcpipRequests = CopyOnWriteArrayList<String>()

    /**
     * The `host:port` of each `direct-tcpip` channel that a client asked for, in sequence, with the host name that the
     * client sent. The server records a request only when [allowTcpForwarding] is true.
     */
    val directTcpipTargets: List<String>
        get() = directTcpipRequests.toList()

    /** The number of login requests that got to an authenticator of the server, for all users and methods. */
    val credentialChecks: Int
        get() = credentialCheckCount.get()

    /** The total number of SSH sessions opened on this server across its lifetime. */
    val openedSessions: Int
        get() = openedSessionCount.get()

    /** The total number of SSH sessions that completed authentication on this server across its lifetime. */
    val authenticatedSessions: Int
        get() = authenticatedSessionCount.get()

    /** The number of open sessions on the server. It is 0 when the server is stopped. */
    val activeSessionCount: Int
        get() = sshd?.activeSessions?.size ?: 0

    /** The port of the server. It is 0 until the first [start]. */
    var port: Int = 0
        private set

    /** The [SshAuthMethod] that logs in as [KEY_USER] with the [KEY_ALIAS] key of [keyManager]. */
    val keyAuthMethod: SshAuthMethod.KeystoreKey
        get() = SshAuthMethod.KeystoreKey(keyAlias = KEY_ALIAS, algorithm = keyAlgorithm)

    private var sshd: SshServer? = null

    init {
        authorizeKey(keyManager.getOrCreatePublicKey(keyAlias = KEY_ALIAS, algorithm = keyAlgorithm).openSshAuthorizedKeyLine)
    }

    /** Adds the OpenSSH `authorized_keys` line [authorizedKeyLine] to [authorizedKeys]. */
    fun authorizeKey(authorizedKeyLine: String) {
        authorizedKeys += AuthorizedKeyEntry.parseAuthorizedKeyEntry(authorizedKeyLine)
            .resolvePublicKey(null, PublicKeyEntryResolver.FAILING)
    }

    /**
     * Returns the [KnownHost] entry for the current [hostKey] at [HOST] and [port]. The MINA SSHD key code
     * makes the key type, the Base64 key, and the OpenSSH `SHA256:` fingerprint, so a test can compare
     * the values of the app with a second implementation.
     */
    fun knownHost(): KnownHost {
        val (keyType, publicKey) = PublicKeyEntry.toString(hostKey.public).split(' ')
        return KnownHost(
            host = HOST,
            port = port,
            keyType = keyType,
            fingerprint = KeyUtils.getFingerPrint(hostKey.public),
            publicKey = publicKey,
        )
    }

    /** Starts the server. Returns this server, so that a test can write `TestSshServer().start().use { }`. */
    fun start(): TestSshServer {
        check(sshd == null) { "The server runs already" }
        // A start after close makes the temporary home again.
        installStubWhenNoHerdr()
        val server = SshServer.setUpDefaultServer().apply {
            host = HOST
            port = this@TestSshServer.port
            keyPairProvider = KeyPairProvider { listOf(this@TestSshServer.hostKey) + extraHostKeys }
            passwordAuthenticator = if (offerPasswordMethod) {
                PasswordAuthenticator { username, password, _ ->
                    credentialCheckCount.incrementAndGet()
                    username == PASSWORD_USER && password == PASSWORD
                }
            } else {
                null
            }
            setPublickeyAuthenticator { username, key, _ ->
                credentialCheckCount.incrementAndGet()
                username == KEY_USER && authorizedKeys.any { KeyUtils.compareKeys(it, key) }
            }
            keyboardInteractiveAuthenticator = InteractiveAuthenticator()
            commandFactory = CommandFactory { _, command -> InvertedShellWrapper(ProcessShell(shellCommand(command))) }
            forwardingFilter = if (allowTcpForwarding) {
                RecordingForwardingFilter()
            } else {
                RejectAllForwardingFilter.INSTANCE
            }
            addSessionListener(
                object : SessionListener {
                    override fun sessionCreated(session: Session) {
                        openedSessionCount.incrementAndGet()
                    }

                    override fun sessionEvent(session: Session, event: SessionListener.Event) {
                        if (event == SessionListener.Event.Authenticated) {
                            authenticatedSessionCount.incrementAndGet()
                        }
                    }
                },
            )
        }
        server.start()
        port = (server.boundAddresses.single() as InetSocketAddress).port
        sshd = server
        return this
    }

    /** Stops the server and closes all sessions at once. A later [start] uses the same [port]. */
    fun stop() {
        sshd?.stop(true)
        sshd = null
    }

    /** Closes all open sessions at once. The server stays on its [port] and accepts new sessions. */
    fun closeSessions() {
        sshd?.activeSessions?.forEach { it.close(true) }
    }

    /** Stops the server and deletes its temporary home. */
    override fun close() {
        stop()
        temporaryHome.deleteRecursively()
    }

    /** Returns a [HostMachine] that connects to this server as [username] with [authMethod]. */
    fun machine(
        id: String,
        username: String,
        authMethod: SshAuthMethod,
        transportMode: TransportMode = TransportMode.SshEndpointOnly,
    ): HostMachine = HostMachine(
        id = id,
        name = id,
        hostname = HOST,
        port = port,
        username = username,
        authMethod = authMethod,
        transportMode = transportMode,
    )

    /**
     * Returns the process that runs [command]: `sh -c` in a new environment. The environment has [NAME_VARIABLE],
     * [commandHome] as `HOME`, the Herdr configuration directories in [commandHome], and a `PATH` of [binDirectory]
     * and [BASE_PATH]. It has no other variable of the test machine, for example no `HERDR_SOCKET_PATH`.
     */
    private fun shellCommand(command: String): List<String> {
        val home = commandHome
        val herdr = File(home, TestHerdr.HERDR_PATH)
        check(herdr.canExecute()) { "The test server has no herdr at $herdr, so a real herdr can run" }
        val path = listOfNotNull(binDirectory?.absolutePath) + BASE_PATH
        return listOf(
            "env",
            "-i",
            "$NAME_VARIABLE=$name",
            "HOME=${home.absolutePath}",
            "XDG_CONFIG_HOME=${File(home, ".config").absolutePath}",
            "XDG_STATE_HOME=${File(home, ".local/state").absolutePath}",
            "PATH=${path.joinToString(File.pathSeparator)}",
            "sh",
            "-c",
            command,
        )
    }

    /** Accepts each forwarding request, and records each `direct-tcpip` request in [directTcpipTargets]. */
    private inner class RecordingForwardingFilter : ForwardingFilter by AcceptAllForwardingFilter.INSTANCE {
        override fun canConnect(type: TcpForwardingFilter.Type, address: SshdSocketAddress, session: Session): Boolean {
            if (type == TcpForwardingFilter.Type.Direct) directTcpipRequests += "${address.hostName}:${address.port}"
            return true
        }
    }

    private inner class InteractiveAuthenticator : KeyboardInteractiveAuthenticator {
        override fun generateChallenge(
            session: ServerSession?,
            username: String?,
            lang: String?,
            subMethods: String?,
        ): InteractiveChallenge? {
            credentialCheckCount.incrementAndGet()
            if (username != INTERACTIVE_USER) return null
            return InteractiveChallenge().apply {
                interactionName = "TestSshServer"
                interactionInstruction = ""
                languageTag = ""
                interactivePrompts.forEach { addPrompt(it.prompt, it.echo) }
            }
        }

        override fun authenticate(
            session: ServerSession?,
            username: String?,
            responses: List<String>?,
        ): Boolean {
            credentialCheckCount.incrementAndGet()
            return username == INTERACTIVE_USER && responses == interactivePrompts.map { it.answer }
        }
    }

    companion object {
        const val HOST: String = "127.0.0.1"
        const val PASSWORD_USER: String = "bison-password"
        const val PASSWORD: String = "correct horse battery staple"
        const val KEY_USER: String = "bison-key"
        const val KEY_ALIAS: String = "test_ssh_server_key"
        const val INTERACTIVE_USER: String = "bison-interactive"

        /**
         * The `PATH` of each `exec` command, after [binDirectory]. It has no directory of the test JVM, for example no
         * `~/.local/bin`. Thus only the `export PATH` of the client workers puts `$HOME/.local/bin` first.
         */
        val BASE_PATH: List<String> = listOf("/usr/local/bin", "/usr/bin", "/bin")

        /** The environment variable that has the [name] of the server for each `exec` command. */
        const val NAME_VARIABLE: String = "BISON_TEST_SSH_SERVER"

        /** Makes a new in-memory `ecdsa-sha2-nistp256` host key. */
        fun newHostKey(): KeyPair =
            KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()

        /** Makes a new in-memory 2048-bit `ssh-rsa` host key. */
        fun newRsaHostKey(): KeyPair =
            KeyPairGenerator.getInstance("RSA").apply {
                initialize(RSA_KEY_BITS)
            }.generateKeyPair()

        private const val RSA_KEY_BITS = 2048
    }
}
