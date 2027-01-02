package com.toxicbakery.app.bison.ssh

import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.ConnectionProgress
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.KnownHost
import com.toxicbakery.app.bison.model.RoamingStatus
import com.toxicbakery.app.bison.protocol.FrameData
import com.toxicbakery.app.bison.protocol.HerdrRpcBuilder
import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame
import com.toxicbakery.app.bison.store.InMemoryStoreIOProvider
import com.toxicbakery.app.bison.store.KnownHostsStore
import java.io.IOException
import java.net.ConnectException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

/**
 * Tests the parts of [SshTransportManager] that do not depend on the backend type.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SshTransportManagerTest {

    private val debugLog = SshDebugLog()
    private val stateManager = SshStateManager()

    private val lanBox = HostMachine(id = "lan-box", name = "lan-box", hostname = "192.168.1.42", username = "ian")

    /** The foreground state of the app. A test changes it as `MainActivity.onStart` and `onStop` do. */
    @Volatile
    private var inForeground = true
    private val foreground = ForegroundState { inForeground }
    private val gpuRig = HostMachine(id = "gpu-rig", name = "gpu-rig", hostname = "192.168.1.44", username = "ian")

    /** Returns a manager that sends the queued prompts of a network check in the background scope of the test. */
    private fun TestScope.manager(
        backend: SshBackend,
        timeSource: TimeSource = TimeSource.Monotonic,
        surfaceBus: PaneSurfaceBus = PaneSurfaceBus(),
        foregroundState: ForegroundState = ForegroundState.ALWAYS,
    ): SshTransportManager {
        return SshTransportManager(
            backend = backend,
            moshUdpEngine = MoshUdpEngine(
                sshDebugLog = debugLog,
                paneSurfaceBus = surfaceBus,
                sshStateManager = stateManager,
            ),
            sshStateManager = stateManager,
            sshDebugLog = debugLog,
            paneSurfaceBus = surfaceBus,
            timeSource = timeSource,
            promptScope = backgroundScope,
            foregroundState = foregroundState,
        )
    }

    /** Connects each machine of [machines] with [manager], and then clears the calls of [backend]. */
    private suspend fun connectAll(
        manager: SshTransportManager,
        backend: RecordingSshBackend,
        vararg machines: HostMachine,
    ) {
        machines.forEach { assertTrue(manager.connect(it), debugLogDump()) }
        backend.calls.clear()
    }

    /** Submits a prompt to [lanBox]. Returns false when the manager put the prompt in the queue. */
    private suspend fun queuePrompt(manager: SshTransportManager): Boolean =
        manager.submitAgentPrompt(
            machineId = lanBox.id,
            paneId = "w1:p1",
            agentName = "claude",
            prompt = "Fix the test",
        )

    private fun debugLogDump(): String = debugLog.entries.value.joinToString("\n") { "[${it.tag}] ${it.message}" }

    @Test
    fun anRpcWithNoResponseFromTheBackendGivesAnErrorResponse() = runTest {
        // The recording backend gives no response and writes no log entry.
        val backend = RecordingSshBackend()
        val manager = manager(backend)
        connectAll(manager, backend, lanBox)

        val response = manager.sendEndpointCommand(lanBox.id, HerdrRpcBuilder.workspaceFocus("w2"))

        assertEquals(listOf("sendEndpointCommand lan-box"), backend.calls)
        assertTrue(response.contains("\"error\""), response)
        assertTrue(response.contains(SshTransportManager.NO_RESPONSE_CODE), response)
        assertFalse(response.contains("\"ok\""), response)
        // The manager writes no error of its own for a backend with no response.
        assertTrue(debugLog.entries.value.none { it.isError }, debugLogDump())
    }

    @Test
    fun anRpcErrorOnTheRealPathWritesExactlyOneErrorLineOnEachLane() = runTest {
        // Each command batch fails, as on a broken SSH channel. The executor records the lane of each batch.
        val lanes = CopyOnWriteArrayList<RealHerdrSshClient.WorkerLane>()
        val client = RealHerdrSshClient(
            localNetworkGuard = permittedLocalNetwork(),
            sshDebugLog = debugLog,
            endpointSnapshotBus = EndpointSnapshotBus(),
            paneSurfaceBus = PaneSurfaceBus(),
            semanticNotificationBus = SemanticNotificationBus(),
            knownHostsStore = KnownHostsStore(InMemoryStoreIOProvider()),
            secretStore = InMemorySecretStore(),
            remoteBatchExecutor = { _, _, lane, _ ->
                lanes += lane
                throw IOException("Broken pipe")
            },
        )
        val backend = RealSshBackend(client, stateManager, AndroidKeystoreKeyManager(allowSoftwareKeys = true))
        val manager = manager(backend)
        // A resize gives the profile of the machine to the manager, with no command on the host.
        manager.handleRequest(SshRequest.ResizeShell(lanBox.id, cols = 80u, rows = 24u), lanBox)

        // pane.layout uses the poll lane of the client.
        val layoutResponse = manager.sendEndpointCommand(lanBox.id, HerdrRpcBuilder.paneLayout(tabId = "w1:t1"))

        assertTrue(layoutResponse.contains(SshTransportManager.NO_RESPONSE_CODE), layoutResponse)
        assertEquals(listOf("RPC pane.layout error: Broken pipe"), errorMessages(), debugLogDump())
        // The RPC and the read of the surface after it use the poll lane.
        assertEquals(setOf(RealHerdrSshClient.WorkerLane.Poll), lanes.toSet())
        val pollBatches = lanes.size

        // pane.send_keys uses the input lane of the client, which has its own error path.
        val keysResponse = manager.sendEndpointCommand(
            lanBox.id,
            HerdrRpcBuilder.paneSendKeys(paneId = "w1:p1", keys = listOf("Enter")),
        )

        assertTrue(keysResponse.contains(SshTransportManager.NO_RESPONSE_CODE), keysResponse)
        assertEquals(
            listOf("RPC pane.layout error: Broken pipe", "RPC pane.send_keys error: Broken pipe"),
            errorMessages(),
            debugLogDump(),
        )
        assertEquals(listOf(RealHerdrSshClient.WorkerLane.Input), lanes.drop(pollBatches))
    }

    /** Returns the messages of the error entries of the debug log, in sequence. */
    private fun errorMessages(): List<String> = debugLog.entries.value.filter { it.isError }.map { it.message }

    @Test
    fun anRpcForAMachineWithNoProfileGivesAnErrorResponse() = runTest {
        val backend = RecordingSshBackend()

        val response = manager(backend).sendEndpointCommand("unknown-box", HerdrRpcBuilder.paneFocus("w1:p1"))

        assertTrue(backend.calls.isEmpty(), "The backend got ${backend.calls}")
        assertTrue(response.contains(SshTransportManager.NO_RESPONSE_CODE), response)
        assertEquals(
            listOf("No machine profile for unknown-box; did not send pane.focus"),
            debugLog.entries.value.filter { it.isError }.map { it.message },
        )
    }

    @Test
    fun connectWithoutAProfileFailsAndDoesNotCallTheBackend() = runTest {
        val backend = RecordingSshBackend()

        assertFalse(manager(backend).connect("unknown-box"))

        assertTrue(backend.calls.isEmpty(), "The backend got ${backend.calls}")
        assertEquals(ConnectionProgress.Failed, stateManager.connectionProgress.value["unknown-box"])
        assertTrue(
            debugLog.entries.value.any {
                it.isError && it.machineId == "unknown-box" && it.message.contains("No machine profile")
            },
        )
    }

    @Test
    fun failedLoginLogsTheKindOfTheFailure() = runTest {
        val backend = RecordingSshBackend(
            authResult = SshAuthResult.NetworkError(IOException("Connection refused")),
        )
        val machine = HostMachine(id = "lan-box", name = "lan-box", hostname = "192.168.1.42", username = "ian")

        assertFalse(manager(backend).connect(machine))

        assertEquals(listOf("authenticate lan-box", "disconnect lan-box"), backend.calls)
        assertEquals(ConnectionProgress.Failed, stateManager.connectionProgress.value["lan-box"])
        assertTrue(
            debugLog.entries.value.any {
                it.isError && it.tag == "SSHAuth" && it.message.contains("NetworkError (Connection refused)")
            },
            debugLog.entries.value.joinToString("\n") { "[${it.tag}] ${it.message}" },
        )
    }

    @Test
    fun unknownHostKeyStopsTheConnectAndPutsAPrompt() = runTest {
        val presented = knownHost(fingerprint = "SHA256:new")
        val backend = RecordingSshBackend(authResult = SshAuthResult.HostKeyUnknown(presented))
        val machine = HostMachine(id = "lan-box", name = "lan-box", hostname = "192.168.1.42", username = "ian")
        val manager = manager(backend)

        assertFalse(manager.connect(machine))

        assertEquals(listOf("authenticate lan-box", "disconnect lan-box"), backend.calls)
        assertEquals(ConnectionProgress.Failed, stateManager.connectionProgress.value["lan-box"])
        assertEquals(
            mapOf("lan-box" to HostKeyPrompt.Unknown(machineId = "lan-box", presented = presented)),
            stateManager.hostKeyPrompts.value,
        )

        // The user accepts the key in the UI and connects again. The new connect closes the prompt.
        backend.authResult = SshAuthResult.Success
        assertTrue(manager.connect(machine))
        assertNull(stateManager.hostKeyPrompts.value["lan-box"])
    }

    @Test
    fun changedHostKeyPutsAPromptWithBothKeys() = runTest {
        val known = knownHost(fingerprint = "SHA256:old")
        val presented = knownHost(fingerprint = "SHA256:new")
        val backend = RecordingSshBackend(authResult = SshAuthResult.HostKeyChanged(known = known, presented = presented))
        val machine = HostMachine(id = "lan-box", name = "lan-box", hostname = "192.168.1.42", username = "ian")

        assertFalse(manager(backend).connect(machine))

        assertEquals(
            HostKeyPrompt.Changed(machineId = "lan-box", known = known, presented = presented),
            stateManager.hostKeyPrompts.value["lan-box"],
        )
        assertTrue(
            debugLog.entries.value.any {
                it.isError && it.message.contains("HostKeyChanged") && it.message.contains("SHA256:new")
            },
            debugLog.entries.value.joinToString("\n") { "[${it.tag}] ${it.message}" },
        )
    }

    @Test
    fun loginWithAMissingKeyLogsWhatTheUserMustDo() = runTest {
        val backend = RecordingSshBackend(authResult = SshAuthResult.KeyMissing("work_key"))
        val machine = HostMachine(id = "key-box", name = "key-box", hostname = "192.168.1.43", username = "ian")

        assertFalse(manager(backend).connect(machine))

        assertEquals(ConnectionProgress.Failed, stateManager.connectionProgress.value["key-box"])
        assertTrue(stateManager.hostKeyPrompts.value.isEmpty())
        assertTrue(
            debugLog.entries.value.any {
                it.isError && it.tag == "SSHAuth" && it.message.contains(
                    "This device has no key work_key. Make the key, and add its public key to the host.",
                )
            },
            debugLog.entries.value.joinToString("\n") { "[${it.tag}] ${it.message}" },
        )
    }

    @Test
    fun disconnectClosesTheHostKeyPrompt() = runTest {
        val backend = RecordingSshBackend(authResult = SshAuthResult.HostKeyUnknown(knownHost(fingerprint = "SHA256:new")))
        val machine = HostMachine(id = "lan-box", name = "lan-box", hostname = "192.168.1.42", username = "ian")
        val manager = manager(backend)
        assertFalse(manager.connect(machine))

        manager.disconnect("lan-box")

        assertTrue(stateManager.hostKeyPrompts.value.isEmpty())
    }

    @Test
    fun otherLoginFailuresPutNoHostKeyPrompt() = runTest {
        val backend = RecordingSshBackend(authResult = SshAuthResult.AuthFailed("Auth fail"))
        val machine = HostMachine(id = "lan-box", name = "lan-box", hostname = "192.168.1.42", username = "ian")

        assertFalse(manager(backend).connect(machine))

        assertTrue(stateManager.hostKeyPrompts.value.isEmpty())
    }

    @Test
    fun eachFailedLoginPutsItsCauseForTheUserAndAConnectRemovesIt() = runTest {
        val presented = knownHost(fingerprint = "SHA256:new")
        val backend = RecordingSshBackend()
        val manager = manager(backend)
        val expected = listOf(
            SshAuthResult.AuthFailed("Auth fail") to NeedsUserCause.LoginRefused("Auth fail"),
            SshAuthResult.KeyMissing("work_key") to NeedsUserCause.KeyMissing("work_key"),
            SshAuthResult.Failed(MissingSecretException("lan-box")) to NeedsUserCause.PasswordMissing,
            SshAuthResult.Failed(IllegalStateException("Algorithm negotiation fail")) to
                NeedsUserCause.Other("Algorithm negotiation fail"),
            SshAuthResult.NetworkError(ConnectException("Connection refused")) to
                NeedsUserCause.Unreachable("Connection refused"),
            SshAuthResult.HostKeyUnknown(presented) to NeedsUserCause.HostKeyUnknown(presented.hostPort),
            SshAuthResult.HostKeyChanged(known = knownHost("SHA256:old"), presented = presented) to
                NeedsUserCause.HostKeyChanged(presented.hostPort),
            SshAuthResult.InputRequired("bastion.lan:22", timedOut = false) to
                NeedsUserCause.InputRequired("bastion.lan:22"),
            SshAuthResult.InputRequired("lan-box.lan:22", timedOut = true) to
                NeedsUserCause.InputTimedOut("lan-box.lan:22"),
            SshAuthResult.InputCancelled("lan-box.lan:22") to NeedsUserCause.InputCancelled("lan-box.lan:22"),
            SshAuthResult.Failed(UserInputException.of("lan-box.lan:22", KeyboardInteractiveOutcome.Cancelled)) to
                NeedsUserCause.InputCancelled("lan-box.lan:22"),
            SshAuthResult.LocalNetworkBlocked("lan-box.lan:22") to
                NeedsUserCause.LocalNetworkPermission("lan-box.lan:22"),
            SshAuthResult.LocalNetworkBlocked("lan-box.lan:22", timedOut = true) to
                NeedsUserCause.LocalNetworkPermission("lan-box.lan:22", timedOut = true),
        )

        expected.forEach { (result, cause) ->
            backend.authResult = result
            assertFalse(manager.connect(lanBox))
            assertEquals(cause, stateManager.needsUser.value[lanBox.id], "The cause of $result")
            assertEquals(ConnectionProgress.Failed, stateManager.connectionProgress.value[lanBox.id])
        }

        backend.authResult = SshAuthResult.Success
        assertTrue(manager.connect(lanBox))
        assertNull(stateManager.needsUser.value[lanBox.id])
        assertNull(stateManager.hostKeyPrompts.value[lanBox.id])
    }

    @Test
    fun aConnectStepThatThrowsEndsAsFailedWithTheCause() = runTest {
        val backend = RecordingSshBackend(onOpenSurface = { throw IllegalStateException("The surface broke") })

        assertFalse(manager(backend).connect(lanBox))

        assertEquals(ConnectionProgress.Failed, stateManager.connectionProgress.value[lanBox.id])
        assertEquals(NeedsUserCause.Other("The surface broke"), stateManager.needsUser.value[lanBox.id])
        assertFalse(stateManager.isMachineConnected(lanBox.id))
        assertEquals("disconnect lan-box", backend.calls.last())
    }

    @Test
    fun aFailedConnectKeepsTheStepThatFailed() = runTest {
        val refused = RecordingSshBackend(authResult = SshAuthResult.NetworkError(IOException("Connection refused")))
        assertFalse(manager(refused).connect(lanBox))
        assertEquals(ConnectionProgress.AuthenticatingSsh, stateManager.failedConnectSteps.value[lanBox.id])

        val broken = RecordingSshBackend(onOpenSurface = { throw IllegalStateException("The surface broke") })
        assertFalse(manager(broken).connect(gpuRig))
        assertEquals(ConnectionProgress.SyncingHerdrSnapshot, stateManager.failedConnectSteps.value[gpuRig.id])

        // This connect stops before its first step.
        assertFalse(manager(RecordingSshBackend()).connect("unknown-box"))
        assertNull(stateManager.failedConnectSteps.value["unknown-box"])
    }

    @Test
    fun aTimeoutInsideAConnectStepIsAFailedConnect() = runTest {
        val backend = RecordingSshBackend(onOpenSurface = { withTimeout(1) { awaitCancellation() } })

        assertFalse(manager(backend).connect(lanBox))

        assertEquals(ConnectionProgress.Failed, stateManager.connectionProgress.value[lanBox.id])
        assertIs<NeedsUserCause.Other>(stateManager.needsUser.value[lanBox.id])
    }

    @Test
    fun aCancelledConnectEndsAsFailedAndStaysCancelled() = runTest {
        val atStep = CompletableDeferred<Unit>()
        val backend = RecordingSshBackend(
            onOpenSurface = {
                atStep.complete(Unit)
                awaitCancellation()
            },
        )
        val manager = manager(backend)
        val job = launch { manager.connect(lanBox) }
        atStep.await()
        assertEquals(ConnectionProgress.SyncingHerdrSnapshot, stateManager.connectionProgress.value[lanBox.id])

        job.cancel()
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(ConnectionProgress.Failed, stateManager.connectionProgress.value[lanBox.id])
        assertNull(stateManager.needsUser.value[lanBox.id])
    }

    @Test
    fun aNetworkCheckRunsOneTimeEachSecondForEachMachine() = runTest {
        val timeSource = TestTimeSource()
        val backend = RecordingSshBackend()
        val manager = manager(backend, timeSource)
        connectAll(manager, backend, lanBox, gpuRig)

        // onAvailable and onLinkPropertiesChanged come together after a network change.
        manager.onNetworkAvailable()
        manager.onNetworkAvailable()
        timeSource += 999.milliseconds
        manager.onNetworkAvailable()
        assertEquals(listOf("checkLiveness lan-box", "checkLiveness gpu-rig"), backend.calls)

        timeSource += 1.milliseconds
        manager.onNetworkAvailable(gpuRig.id)
        manager.onNetworkAvailable()
        assertEquals(
            listOf("checkLiveness lan-box", "checkLiveness gpu-rig", "checkLiveness gpu-rig", "checkLiveness lan-box"),
            backend.calls,
        )
    }

    @Test
    fun theLivenessChecksOfAllMachinesRunAtTheSameTime() = runTest {
        val backend = RecordingSshBackend()
        val manager = manager(backend)
        connectAll(manager, backend, lanBox, gpuRig)
        backend.livenessDelay = SshTransportManager.LIVENESS_TIMEOUT
        val start = testScheduler.currentTime

        manager.onNetworkAvailable()

        assertEquals(listOf("checkLiveness lan-box", "checkLiveness gpu-rig"), backend.calls.take(2))
        // Two checks one after the other would take 6 s.
        assertEquals(SshTransportManager.LIVENESS_TIMEOUT.inWholeMilliseconds, testScheduler.currentTime - start)
    }

    @Test
    fun aFailedLivenessCheckReconnectsAtOnce() = runTest {
        val backend = RecordingSshBackend()
        val manager = manager(backend)
        connectAll(manager, backend, lanBox)
        backend.liveness = LivenessResult.Dead(sessionId = 7L)

        manager.onNetworkAvailable()

        // The manager gives the session of the check, so that the backend keeps a newer session.
        assertEquals(listOf("checkLiveness lan-box", "reconnectNow lan-box 7"), backend.calls)
        assertEquals(RoamingStatus.RoamingReconnect, stateManager.roamingState.value[lanBox.id])
    }

    @Test
    fun aPassedLivenessCheckRestoresTheStatusAndSendsTheQueuedPrompts() = runTest {
        val backend = RecordingSshBackend()
        val manager = manager(backend)
        connectAll(manager, backend, lanBox)
        stateManager.setRoamingStatus(lanBox.id, RoamingStatus.RoamingReconnect)
        assertFalse(queuePrompt(manager), "The prompt was not queued")

        manager.onNetworkAvailable(lanBox.id)
        runCurrent()

        assertEquals(listOf("checkLiveness lan-box", "submitPrompt lan-box w1:p1"), backend.calls)
        assertEquals(listOf("Fix the test"), backend.submittedPrompts)
        assertEquals(RoamingStatus.Healthy, stateManager.roamingState.value[lanBox.id])
        assertTrue(stateManager.queuedPromptsForMachine(lanBox.id).isEmpty())
    }

    @Test
    fun aSlowPromptAfterACheckDoesNotStopTheNextNetworkEvent() = runTest {
        val promptSent = CompletableDeferred<Unit>()
        val timeSource = TestTimeSource()
        val backend = RecordingSshBackend(onSubmitPrompt = { promptSent.await() })
        val manager = manager(backend, timeSource)
        connectAll(manager, backend, lanBox)
        stateManager.setRoamingStatus(lanBox.id, RoamingStatus.RoamingReconnect)
        assertFalse(queuePrompt(manager), "The prompt was not queued")

        // The check passes, and the prompt waits for a slow session.
        manager.onNetworkAvailable()
        runCurrent()
        assertEquals(listOf("checkLiveness lan-box", "submitPrompt lan-box w1:p1"), backend.calls)

        // The network goes away while the prompt waits. The event does not wait for the prompt.
        manager.onNetworkLost()
        assertEquals("closeSockets lan-box", backend.calls.last())

        // A second check comes. The prompt is already out of the queue, so it goes out one time.
        stateManager.setRoamingStatus(lanBox.id, RoamingStatus.Healthy)
        timeSource += SshTransportManager.NETWORK_CHECK_INTERVAL
        manager.onNetworkAvailable()
        promptSent.complete(Unit)
        runCurrent()

        assertEquals(1, backend.calls.count { it == "submitPrompt lan-box w1:p1" }, backend.calls.toString())
        assertTrue(stateManager.queuedPromptsForMachine(lanBox.id).isEmpty())
    }

    @Test
    fun aLostNetworkClosesTheSocketsAndTheNextCheckRunsAtOnce() = runTest {
        val timeSource = TestTimeSource()
        val backend = RecordingSshBackend()
        val manager = manager(backend, timeSource)
        connectAll(manager, backend, lanBox)
        manager.onNetworkAvailable()
        backend.calls.clear()

        manager.onNetworkLost()

        assertEquals(listOf("closeSockets lan-box"), backend.calls)
        assertEquals(RoamingStatus.RoamingReconnect, stateManager.roamingState.value[lanBox.id])
        assertTrue(stateManager.isMachineConnected(lanBox.id), "A lost network must not disconnect the machine")

        // The new network comes in the same second. Its check runs, and the closed session gets a reconnect now.
        backend.liveness = LivenessResult.Dead(sessionId = null)
        manager.onNetworkAvailable()
        assertEquals(
            listOf("closeSockets lan-box", "checkLiveness lan-box", "reconnectNow lan-box null"),
            backend.calls,
        )
    }

    @Test
    fun aReconnectSetsTheLeaseAgainReadsTheSurfaceAndSendsTheQueuedPrompts() = runTest {
        val backend = RecordingSshBackend()
        val manager = manager(backend)
        connectAll(manager, backend, lanBox)
        val events = assertNotNull(backend.sessionEvents)

        events.onReconnecting(lanBox.id, IOException("Connection reset"))
        assertEquals(RoamingStatus.RoamingReconnect, stateManager.roamingState.value[lanBox.id])
        assertFalse(queuePrompt(manager), "The prompt was not queued")

        events.onReconnected(lanBox.id)

        assertEquals(RoamingStatus.Healthy, stateManager.roamingState.value[lanBox.id])
        assertEquals(listOf("refreshSurface lan-box", "submitPrompt lan-box w1:p1"), backend.calls)
        assertEquals(listOf("Fix the test"), backend.submittedPrompts)
        assertTrue(stateManager.queuedPromptsForMachine(lanBox.id).isEmpty())
        assertTrue(
            debugLog.entries.value.any {
                it.message.startsWith("Surface lease on: the poll reads the snapshot and the panes.")
            },
            debugLogDump(),
        )
    }

    @Test
    fun aSurfaceLeasePublishesTheFrameInTheFrameLockOfTheBackend() = runTest {
        val backend = RecordingSshBackend()
        val surfaceBus = PaneSurfaceBus()
        val manager = manager(backend, surfaceBus = surfaceBus)
        connectAll(manager, backend, lanBox)
        surfaceBus.publish(lanBox.id, PaneSurfaceFrame(frame = FrameData(width = 80u, height = 24u)))
        val epochsAtLockEnd = mutableListOf<ULong?>()
        backend.onFrameLockEnd = { machineId -> epochsAtLockEnd += surfaceBus.surfaceFor(machineId)?.presentationEpoch }

        manager.setSurfaceLease(lanBox.id, active = true)

        val epoch = assertNotNull(assertNotNull(surfaceBus.surfaceFor(lanBox.id)).presentationEpoch)
        assertEquals(listOf<ULong?>(epoch), epochsAtLockEnd, "The manager must publish the frame in the frame lock")
    }

    @Test
    fun aReconnectWhileTheSurfaceIsParkedKeepsTheParkedStatus() = runTest {
        val backend = RecordingSshBackend()
        val manager = manager(backend)
        connectAll(manager, backend, lanBox)
        manager.setSurfaceLease(lanBox.id, active = false)
        val events = assertNotNull(backend.sessionEvents)

        assertTrue(
            debugLog.entries.value.any {
                it.message.startsWith("Surface lease off: the poll reads no snapshot and no panes.")
            },
            debugLogDump(),
        )

        events.onReconnecting(lanBox.id, null)
        events.onReconnected(lanBox.id)

        assertEquals(RoamingStatus.SurfaceParked, stateManager.roamingState.value[lanBox.id])
        assertFalse("refreshSurface lan-box" in backend.calls, "A parked surface must not read the surface")
    }

    @Test
    fun aConnectThatCompletesAfterOnStopKeepsTheLeaseOffAndThePollReadsNothing() = runTest {
        // onStop occurs during the connect. MainActivity sends no lease request, because the machine is not
        // connected yet.
        val backend = RecordingSshBackend(onOpenSurface = { inForeground = false })
        val manager = manager(backend, foregroundState = foreground)

        assertTrue(manager.connect(lanBox), debugLogDump())

        assertTrue(stateManager.isMachineConnected(lanBox.id))
        assertEquals(RoamingStatus.SurfaceParked, stateManager.roamingState.value[lanBox.id])
        val pollGate = assertNotNull(backend.surfaceGates[lanBox.id])
        assertFalse(pollGate(), "The poll must read no snapshot and no panes in the background")
        // The connect turned the lease off. Only a lease request turns it on again.
        inForeground = true
        assertFalse(pollGate(), "The lease must stay off until onStart sends a lease request")
    }

    @Test
    fun aLeaseRequestThatComesAfterOnStopKeepsTheLeaseOff() = runTest {
        // The workspace screen sends a connect and then a lease request. onStop occurs during the connect, so the
        // lease request comes from the control queue when the app is in the background.
        val backend = RecordingSshBackend(onOpenSurface = { inForeground = false })
        val manager = manager(backend, foregroundState = foreground)
        assertTrue(manager.connect(lanBox), debugLogDump())

        manager.handleRequest(SshRequest.SetSurfaceLease(lanBox.id, active = true))

        assertEquals(RoamingStatus.SurfaceParked, stateManager.roamingState.value[lanBox.id])
        assertFalse(assertNotNull(backend.surfaceGates[lanBox.id]).invoke())
        assertTrue(
            debugLog.entries.value.any { it.message == "The app is in the background, so the surface lease stays off." },
            debugLogDump(),
        )
    }

    @Test
    fun aReconnectInTheBackgroundKeepsTheLeaseOffAndAnOnStartTurnsItOn() = runTest {
        inForeground = false
        val backend = RecordingSshBackend()
        val manager = manager(backend, foregroundState = foreground)
        connectAll(manager, backend, lanBox)
        val events = assertNotNull(backend.sessionEvents)
        val pollGate = assertNotNull(backend.surfaceGates[lanBox.id])

        events.onReconnecting(lanBox.id, IOException("Connection reset"))
        assertFalse(queuePrompt(manager), "The prompt was not queued")
        events.onReconnected(lanBox.id)

        assertEquals(RoamingStatus.SurfaceParked, stateManager.roamingState.value[lanBox.id])
        assertFalse(pollGate(), "The poll must read nothing after a reconnect in the background")
        // The reconnect reads no surface, but it sends the queued prompt.
        assertEquals(listOf("submitPrompt lan-box w1:p1"), backend.calls)
        assertTrue(stateManager.queuedPromptsForMachine(lanBox.id).isEmpty())

        // onStart: MainActivity changes the foreground state, and then sends a lease request for each connected
        // machine.
        inForeground = true
        manager.handleRequest(SshRequest.SetSurfaceLease(lanBox.id, active = true))

        assertEquals(RoamingStatus.Healthy, stateManager.roamingState.value[lanBox.id])
        assertTrue(pollGate(), "The poll must read again after onStart")
    }

    @Test
    fun aNetworkCheckInTheBackgroundKeepsTheParkedStatus() = runTest {
        inForeground = false
        val backend = RecordingSshBackend()
        val manager = manager(backend, foregroundState = foreground)
        connectAll(manager, backend, lanBox)
        assertEquals(RoamingStatus.SurfaceParked, stateManager.roamingState.value[lanBox.id])

        manager.onNetworkLost()
        assertEquals(RoamingStatus.RoamingReconnect, stateManager.roamingState.value[lanBox.id])
        manager.onNetworkAvailable()

        assertEquals(RoamingStatus.SurfaceParked, stateManager.roamingState.value[lanBox.id])
        assertFalse(assertNotNull(backend.surfaceGates[lanBox.id]).invoke())
    }

    @Test
    fun anOnStartDuringTheConnectTurnsTheLeaseOnWhenTheConnectCompletes() = runTest {
        // The connect starts in the background. onStart occurs during the connect, and MainActivity sends no lease
        // request, because the machine is not connected yet.
        inForeground = false
        val backend = RecordingSshBackend(onOpenSurface = { inForeground = true })
        val manager = manager(backend, foregroundState = foreground)

        assertTrue(manager.connect(lanBox), debugLogDump())

        assertEquals(RoamingStatus.Healthy, stateManager.roamingState.value[lanBox.id])
        assertTrue(assertNotNull(backend.surfaceGates[lanBox.id]).invoke(), "The poll must read in the foreground")
    }

    @Test
    fun aLoopThatNeedsTheUserStopsTheMachineAndPutsTheCauseAndThePrompt() = runTest {
        val backend = RecordingSshBackend()
        val manager = manager(backend)
        connectAll(manager, backend, lanBox)
        val known = knownHost(fingerprint = "SHA256:old")
        val presented = knownHost(fingerprint = "SHA256:new")

        assertNotNull(backend.sessionEvents).onNeedsUser(
            lanBox.id,
            SshAuthResult.HostKeyChanged(known = known, presented = presented),
        )

        assertFalse(stateManager.isMachineConnected(lanBox.id))
        assertEquals(ConnectionProgress.Failed, stateManager.connectionProgress.value[lanBox.id])
        assertEquals(NeedsUserCause.HostKeyChanged(presented.hostPort), stateManager.needsUser.value[lanBox.id])
        assertEquals(
            HostKeyPrompt.Changed(machineId = lanBox.id, known = known, presented = presented),
            stateManager.hostKeyPrompts.value[lanBox.id],
        )
        assertEquals(listOf("disconnect lan-box"), backend.calls)

        // Cancel in the UI disconnects the machine and removes the cause.
        manager.disconnect(lanBox.id)
        assertNull(stateManager.needsUser.value[lanBox.id])
    }

    @Test
    fun aLoopThatTheLocalNetworkStopsPutsTheCauseAndAConnectAfterTheGrantRemovesIt() = runTest {
        val backend = RecordingSshBackend()
        val manager = manager(backend)
        connectAll(manager, backend, lanBox)

        val blocked = SshAuthResult.LocalNetworkBlocked("192.168.1.42:22")
        assertNotNull(backend.sessionEvents).onNeedsUser(lanBox.id, blocked)

        assertFalse(stateManager.isMachineConnected(lanBox.id))
        assertEquals(ConnectionProgress.Failed, stateManager.connectionProgress.value[lanBox.id])
        assertEquals(NeedsUserCause.LocalNetworkPermission("192.168.1.42:22"), stateManager.needsUser.value[lanBox.id])
        assertNull(stateManager.hostKeyPrompts.value[lanBox.id])
        assertEquals(listOf("disconnect lan-box"), backend.calls)

        // A network change does not connect the machine again.
        manager.onNetworkAvailable()
        assertEquals(listOf("disconnect lan-box"), backend.calls)

        // After the grant, the app connects again with the last profile of the machine.
        assertTrue(manager.connect(lanBox.id))
        assertNull(stateManager.needsUser.value[lanBox.id])
        assertTrue(stateManager.isMachineConnected(lanBox.id))
    }

    @Test
    fun submitAgentPromptWithAndWithoutAnAgentNameCallsSubmitPrompt() = runTest {
        val backend = RecordingSshBackend()
        val manager = manager(backend)
        connectAll(manager, backend, lanBox)

        assertTrue(manager.submitAgentPrompt(lanBox.id, "w1:p1", agentName = "claude", prompt = "Fix the build"))
        assertTrue(manager.submitAgentPrompt(lanBox.id, "w1:p2", agentName = null, prompt = "Run the tests"))

        assertEquals(listOf("submitPrompt lan-box w1:p1", "submitPrompt lan-box w1:p2"), backend.calls)
        assertTrue(backend.calls.none { it.startsWith("sendEndpointCommand") }, backend.calls.toString())
        assertEquals(listOf("Fix the build", "Run the tests"), backend.submittedPrompts)
        val promptLogs = debugLog.entries.value.filter { it.tag == "PromptSubmit" }
        assertEquals(2, promptLogs.size, debugLogDump())
        assertTrue(promptLogs[0].message.contains("${"Fix the build".length}"), promptLogs[0].message)
        assertTrue(promptLogs[1].message.contains("${"Run the tests".length}"), promptLogs[1].message)
        assertFalse(promptLogs[0].message.contains("Fix the build"), promptLogs[0].message)
        assertFalse(promptLogs[1].message.contains("Run the tests"), promptLogs[1].message)

        backend.submitPromptResult = null
        assertFalse(manager.submitAgentPrompt(lanBox.id, "w1:p1", agentName = "claude", prompt = "Retry"))
    }

    @Test
    fun submitAgentPromptWithNoMachineProfileReturnsFalseAndCallsNothing() = runTest {
        val backend = RecordingSshBackend()
        val manager = manager(backend)
        stateManager.markMachineConnected("unknown-box", ActiveBackbone.SshEndpoint(rttMs = 1))

        assertFalse(manager.submitAgentPrompt("unknown-box", "w1:p1", agentName = null, prompt = "Fix the test"))

        assertTrue(backend.calls.isEmpty(), "The backend got ${backend.calls}")
        assertTrue(stateManager.queuedPromptsForMachine("unknown-box").isEmpty())
        assertEquals(
            listOf("No machine profile for unknown-box; did not send prompt to w1:p1"),
            errorMessages(),
            debugLogDump(),
        )
    }

    @Test
    fun refreshPaneRequestReturnsFalseWhenNoMoshSessionIsActive() = runTest {
        val backend = RecordingSshBackend()
        val manager = manager(backend)
        connectAll(manager, backend, lanBox)

        assertFalse(manager.refreshPane(lanBox.id, "w1:p1"))
        manager.handleRequest(SshRequest.RefreshPane(lanBox.id, "w1:p1"))
    }

    private fun knownHost(fingerprint: String): KnownHost = KnownHost(
        host = "192.168.1.42",
        port = 22,
        keyType = "ssh-ed25519",
        fingerprint = fingerprint,
        publicKey = "AAAA",
    )
}
