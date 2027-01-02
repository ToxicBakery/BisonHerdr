package com.toxicbakery.app.bison.fakeserver

import com.toxicbakery.app.bison.debug.DebugServer
import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.model.ConnectionProgress
import com.toxicbakery.app.bison.model.HostMachine
import com.toxicbakery.app.bison.model.KeyAlgorithm
import com.toxicbakery.app.bison.model.RoamingStatus
import com.toxicbakery.app.bison.model.SshAuthMethod
import com.toxicbakery.app.bison.model.TransportMode
import com.toxicbakery.app.bison.protocol.AgentStatus
import com.toxicbakery.app.bison.protocol.CellData
import com.toxicbakery.app.bison.protocol.ClientKeyCode
import com.toxicbakery.app.bison.protocol.ClientPaneInputEvent
import com.toxicbakery.app.bison.protocol.ClientShellAgent
import com.toxicbakery.app.bison.protocol.ClientShellCommand
import com.toxicbakery.app.bison.protocol.ClientShellPane
import com.toxicbakery.app.bison.protocol.ClientShellSnapshot
import com.toxicbakery.app.bison.protocol.ClientShellTab
import com.toxicbakery.app.bison.protocol.ClientShellWorkspace
import com.toxicbakery.app.bison.protocol.ClientShellWorktreeInfo
import com.toxicbakery.app.bison.protocol.CursorShape
import com.toxicbakery.app.bison.protocol.CursorState
import com.toxicbakery.app.bison.protocol.FrameData
import com.toxicbakery.app.bison.protocol.PaneLayoutPane
import com.toxicbakery.app.bison.protocol.PaneLayoutSnapshot
import com.toxicbakery.app.bison.protocol.PaneSurfaceFrame
import com.toxicbakery.app.bison.protocol.PaneSurfacePane
import com.toxicbakery.app.bison.protocol.PaneSurfaceScroll
import com.toxicbakery.app.bison.protocol.PaneSurfaceSplitDirection
import com.toxicbakery.app.bison.protocol.SemanticNotification
import com.toxicbakery.app.bison.protocol.SurfaceRect
import com.toxicbakery.app.bison.protocol.deriveSplitsFromLayout
import com.toxicbakery.app.bison.ssh.EndpointSnapshotBus
import com.toxicbakery.app.bison.ssh.MoshSessionEngine
import com.toxicbakery.app.bison.ssh.PaneSurfaceBus
import com.toxicbakery.app.bison.ssh.SemanticNotificationBus
import com.toxicbakery.app.bison.ssh.SshDebugLog
import com.toxicbakery.app.bison.ssh.SshStateManager
import com.toxicbakery.app.bison.store.MachineStore
import kotlin.concurrent.Volatile
import kotlin.math.max
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Simulated multi-machine Herdr server for debug / demo builds (`DemoActivity`).
 *
 * Seeds two realistic machines on the SSH backbone (`workbox` with a simulated poll time of 11 ms, and `gpu-rig`
 * with 28 ms), multiple workspaces & Git worktrees, tabs,
 * a 3-pane BSP split terminal layout with TrueColor cells matching the Zen Canvas specification,
 * and federated coding agents (`Claude Code` in `Blocked` state, `Codex CLI` in `Working` state,
 * and `Gemini CLI` in `Done` state).
 */
class FakeHerdrServer(
    private val machineStore: MachineStore? = null,
    private val sshStateManager: SshStateManager,
    private val sshDebugLog: SshDebugLog,
    private val endpointSnapshotBus: EndpointSnapshotBus,
    private val paneSurfaceBus: PaneSurfaceBus,
    private val semanticNotificationBus: SemanticNotificationBus,
) : DebugServer {

    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var enabled: Boolean = false

    override val isEnabled: Boolean
        get() = enabled

    private data class SimulatedMachineState(
        val machine: HostMachine,
        val backbone: ActiveBackbone,
        var cols: UShort = DEFAULT_COLS,
        var rows: UShort = DEFAULT_ROWS,
        /** The text that the user typed in each pane and did not send, by pane id. */
        val paneInputs: MutableMap<String, String> = mutableMapOf(),
        var claudeApprovalNote: String? = null,
        val paneExtraLines: MutableMap<String, MutableList<String>> = mutableMapOf(),
        /** The pane tree of each tab, by tab id. A tab with no tree gets one from [fakeLayoutOf]. */
        val layouts: MutableMap<String, FakeLayoutNode> = mutableMapOf(),
        /** The demo text of each pane that has one, by pane id. A pane with no demo text shows a shell. */
        val paneScripts: MutableMap<String, DemoScript> = mutableMapOf(),
        /** The highest number of the closed ids of each kind. See [nextIdNumber]. */
        val closedIdNumbers: MutableMap<String, Int> = mutableMapOf(),
        var snapshot: ClientShellSnapshot,
    )

    /** The demo texts of the panes of the seeded `workbox` machine. */
    private enum class DemoScript { Claude, SshSession, Gemini }

    /** The first state of a simulated machine: its snapshot, its pane trees, and its demo texts. */
    private data class MachineSeed(
        val snapshot: ClientShellSnapshot,
        val layouts: Map<String, FakeLayoutNode> = emptyMap(),
        val paneScripts: Map<String, DemoScript> = emptyMap(),
    )

    private val machineStates = mutableMapOf<String, SimulatedMachineState>()

    /** The first state of each machine, by machine id. See [restoreFirstStateIfEmpty]. */
    private val machineSeeds = mutableMapOf<String, MachineSeed>()

    /** The ids of the machines that this server made. The seeded demo machines are always in the set. */
    @Volatile
    private var fakeMachineIds: Set<String> = setOf(WORKBOX_ID, GPU_RIG_ID)

    /**
     * Returns true when this server made the machine with [machineId]: a seeded demo machine, or an
     * ad hoc machine that has no entry in the machine store. The host name has no effect.
     */
    fun isFakeMachine(machineId: String): Boolean = machineId in fakeMachineIds

    override fun enable() {
        if (enabled && machineStates.isNotEmpty()) return
        enabled = true
        seedDemoFleet()
    }

    private fun seedDemoFleet() {
        val workboxMachine = HostMachine(
            id = WORKBOX_ID,
            name = "workbox",
            hostname = "100.64.0.12",
            port = 22,
            username = "ian",
            authMethod = SshAuthMethod.KeystoreKey(
                keyAlias = "bison_default_ed25519",
                algorithm = KeyAlgorithm.Ed25519,
            ),
            transportMode = TransportMode.AutoPreferMosh,
            moshUdpPortRange = "60000:61000",
            herdrSessionName = "herdr-core",
            themeOverrideId = "gruvbox",
            fontSizeSp = 13f,
        )
        val gpuRigMachine = HostMachine(
            id = GPU_RIG_ID,
            name = "gpu-rig",
            hostname = "gpu-rig.tailnet.ts.net",
            port = 22,
            username = "ian",
            authMethod = SshAuthMethod.KeystoreKey(
                keyAlias = "bison_default_ed25519",
                algorithm = KeyAlgorithm.Ed25519,
            ),
            transportMode = TransportMode.AutoPreferMosh,
            moshUdpPortRange = "60000:61000",
            herdrSessionName = "cuda-kernels",
            themeOverrideId = "tokyo-night",
            fontSizeSp = 13f,
        )

        machineStore?.update { existing ->
            val seededIds = setOf(WORKBOX_ID, GPU_RIG_ID)
            listOf(workboxMachine, gpuRigMachine) + existing.filterNot { it.id in seededIds }
        }

        val workboxSnapshot = ClientShellSnapshot(
            bootId = "boot-workbox-demo",
            revision = 1u,
            focusedWorkspaceId = "w1",
            focusedTabId = "w1:t1",
            focusedPaneId = "w1:p1",
            worktreeDirectory = "/home/ian/workspace/worktrees",
            workspaces = listOf(
                ClientShellWorkspace(
                    workspaceId = "w1",
                    activeTabId = "w1:t1",
                    newWorkspaceCwd = "/home/ian/workspace/herdr-tablet",
                    number = 1,
                    label = "herdr-core",
                    branch = "main",
                    gitAheadBehind = listOf(2, 0),
                    tokens = listOf(listOf("model", "claude-opus-4")),
                    focused = true,
                    agentStatus = AgentStatus.Blocked,
                ),
                ClientShellWorkspace(
                    workspaceId = "w2",
                    activeTabId = "w2:t1",
                    newWorkspaceCwd = "/home/ian/workspace/herdr-tablet-mosh",
                    number = 2,
                    label = "wt/mosh-ssp",
                    branch = "feat/mosh-udp-ssp",
                    gitAheadBehind = listOf(1, 0),
                    worktree = ClientShellWorktreeInfo(
                        key = "herdr-tablet/feat/mosh-udp-ssp",
                        label = "wt/mosh-ssp",
                        isLinkedWorktree = true,
                    ),
                    focused = false,
                    agentStatus = AgentStatus.Done,
                ),
                ClientShellWorkspace(
                    workspaceId = "w3",
                    activeTabId = "w3:t1",
                    newWorkspaceCwd = "/home/ian/workspace/herdr-tablet/rust/ghostty-vt",
                    number = 3,
                    label = "ghostty-jni",
                    branch = "feat/ghostty-vt",
                    focused = false,
                    agentStatus = AgentStatus.Idle,
                ),
            ),
            tabs = listOf(
                ClientShellTab(
                    tabId = "w1:t1",
                    workspaceId = "w1",
                    number = 1,
                    label = "1:claude-mosh",
                    zoomed = false,
                    focused = true,
                    agentStatus = AgentStatus.Blocked,
                ),
                ClientShellTab(
                    tabId = "w1:t2",
                    workspaceId = "w1",
                    number = 2,
                    label = "2:gradle-test",
                    zoomed = false,
                    focused = false,
                    agentStatus = AgentStatus.Idle,
                ),
                ClientShellTab(
                    tabId = "w2:t1",
                    workspaceId = "w2",
                    number = 1,
                    label = "1:ssp-crypto",
                    zoomed = false,
                    focused = false,
                    agentStatus = AgentStatus.Done,
                ),
                ClientShellTab(
                    tabId = "w3:t1",
                    workspaceId = "w3",
                    number = 1,
                    label = "1:zig-ndk",
                    zoomed = false,
                    focused = false,
                    agentStatus = AgentStatus.Idle,
                ),
            ),
            panes = listOf(
                ClientShellPane(
                    paneId = "w1:p1",
                    workspaceId = "w1",
                    tabId = "w1:t1",
                    label = "Claude Code · Pane #1",
                    cwd = "/home/ian/workspace/herdr-tablet",
                    foregroundCwd = "/home/ian/workspace/herdr-tablet",
                    focused = true,
                ),
                ClientShellPane(
                    paneId = "w1:p2",
                    workspaceId = "w1",
                    tabId = "w1:t1",
                    label = "SSH Session · Pane #2",
                    cwd = "/home/ian/workspace/herdr-tablet/rust/herdr-mobile-core",
                    foregroundCwd = "/home/ian/workspace/herdr-tablet/rust/herdr-mobile-core",
                    focused = false,
                ),
                ClientShellPane(
                    paneId = "w1:p3",
                    workspaceId = "w1",
                    tabId = "w1:t1",
                    label = "Gemini CLI · Pane #3",
                    cwd = "/home/ian/workspace/herdr-tablet/core/common",
                    foregroundCwd = "/home/ian/workspace/herdr-tablet/core/common",
                    focused = false,
                ),
                ClientShellPane(
                    paneId = "w1:p4",
                    workspaceId = "w1",
                    tabId = "w1:t2",
                    label = "Gradle Runner",
                    cwd = "/home/ian/workspace/herdr-tablet",
                    foregroundCwd = "/home/ian/workspace/herdr-tablet",
                    focused = false,
                ),
                // Each tab of a Herdr server has a minimum of one pane, so the tabs of the other workspaces have one.
                ClientShellPane(
                    paneId = "w2:p1",
                    workspaceId = "w2",
                    tabId = "w2:t1",
                    label = "SSP Crypto · Pane #1",
                    cwd = "/home/ian/workspace/herdr-tablet-mosh",
                    foregroundCwd = "/home/ian/workspace/herdr-tablet-mosh",
                    focused = false,
                ),
                ClientShellPane(
                    paneId = "w3:p1",
                    workspaceId = "w3",
                    tabId = "w3:t1",
                    label = "Zig NDK · Pane #1",
                    cwd = "/home/ian/workspace/herdr-tablet/rust/ghostty-vt",
                    foregroundCwd = "/home/ian/workspace/herdr-tablet/rust/ghostty-vt",
                    focused = false,
                ),
            ),
            agents = listOf(
                ClientShellAgent(
                    paneId = "w1:p1",
                    workspaceId = "w1",
                    tabId = "w1:t1",
                    name = "claude",
                    displayAgent = "Claude Code",
                    agent = "claude",
                    title = "Allow Bash: ./gradlew :app:android:assembleDebug?",
                    terminalTitle = "Claude Code — herdr-tablet",
                    terminalTitleStripped = "Claude Code — herdr-tablet",
                    agentStatus = AgentStatus.Blocked,
                    stateChangeSeq = 14u,
                    stateLabels = listOf(listOf("blocked", "permission_prompt")),
                    tokens = listOf(listOf("tool", "Bash"), listOf("branch", "main")),
                    focused = true,
                ),
                ClientShellAgent(
                    paneId = "w1:p3",
                    workspaceId = "w1",
                    tabId = "w1:t1",
                    name = "gemini",
                    displayAgent = "Gemini CLI",
                    agent = "gemini",
                    title = "Verified 19 Herdr color themes (Gruvbox Dark default)",
                    terminalTitle = "Gemini CLI — core/common",
                    terminalTitleStripped = "Gemini CLI — core/common",
                    agentStatus = AgentStatus.Done,
                    stateChangeSeq = 11u,
                    stateLabels = listOf(listOf("done", "completed")),
                    tokens = listOf(listOf("theme", "gruvbox")),
                    focused = false,
                ),
            ),
            commands = listOf(
                ClientShellCommand(
                    commandId = "split_right",
                    bindingLabel = "prefix+v",
                    bindingLabels = listOf("prefix+v"),
                    action = "SplitRight",
                    description = "Split active pane vertically to the right",
                ),
                ClientShellCommand(
                    commandId = "toggle_zoom",
                    bindingLabel = "prefix+z",
                    bindingLabels = listOf("prefix+z"),
                    action = "ToggleZoom",
                    description = "Toggle single-pane fullscreen zoom",
                ),
            ),
        )

        val gpuRigSnapshot = ClientShellSnapshot(
            bootId = "boot-gpurig-demo",
            revision = 1u,
            focusedWorkspaceId = "w1",
            focusedTabId = "w1:t1",
            focusedPaneId = "w1:p2",
            workspaces = listOf(
                ClientShellWorkspace(
                    workspaceId = "w1",
                    activeTabId = "w1:t1",
                    newWorkspaceCwd = "/home/ian/ghostty-vt-bench",
                    number = 1,
                    label = "ghostty-simd",
                    branch = "main",
                    focused = true,
                    agentStatus = AgentStatus.Working,
                ),
            ),
            tabs = listOf(
                ClientShellTab(
                    tabId = "w1:t1",
                    workspaceId = "w1",
                    number = 1,
                    label = "1:cargo-ndk",
                    zoomed = false,
                    focused = true,
                    agentStatus = AgentStatus.Working,
                ),
            ),
            panes = listOf(
                ClientShellPane(
                    paneId = "w1:p2",
                    workspaceId = "w1",
                    tabId = "w1:t1",
                    label = "Codex CLI · Pane #2",
                    cwd = "/home/ian/ghostty-vt-bench",
                    foregroundCwd = "/home/ian/ghostty-vt-bench",
                    focused = true,
                ),
            ),
            agents = listOf(
                ClientShellAgent(
                    paneId = "w1:p2",
                    workspaceId = "w1",
                    tabId = "w1:t1",
                    name = "codex",
                    displayAgent = "Codex CLI",
                    agent = "codex",
                    title = "Compiling libghostty-vt...",
                    terminalTitle = "Codex CLI — gpu-rig",
                    terminalTitleStripped = "Codex CLI — gpu-rig",
                    agentStatus = AgentStatus.Working,
                    stateChangeSeq = 8u,
                    stateLabels = listOf(listOf("working", "cargo_build")),
                    focused = true,
                ),
            ),
        )

        // This version has no Mosh transport (issue #22), so each machine uses the SSH session.
        val workboxBackbone = ActiveBackbone.SshEndpoint(
            rttMs = 11,
            fallbackReason = MoshSessionEngine.MOSH_SERVER_FOUND,
        )
        val gpuRigBackbone = ActiveBackbone.SshEndpoint(
            rttMs = 28,
            fallbackReason = null,
        )

        machineStates[WORKBOX_ID] = newMachineState(
            machine = workboxMachine,
            backbone = workboxBackbone,
            seed = MachineSeed(
                snapshot = workboxSnapshot,
                layouts = mapOf(
                    "w1:t1" to FakeLayoutNode.Split(
                        direction = PaneSurfaceSplitDirection.Vertical,
                        ratio = 0.56f,
                        first = FakeLayoutNode.Leaf("w1:p1"),
                        second = FakeLayoutNode.Split(
                            direction = PaneSurfaceSplitDirection.Horizontal,
                            ratio = 0.52f,
                            first = FakeLayoutNode.Leaf("w1:p2"),
                            second = FakeLayoutNode.Leaf("w1:p3"),
                        ),
                    ),
                ),
                paneScripts = mapOf(
                    "w1:p1" to DemoScript.Claude,
                    "w1:p2" to DemoScript.SshSession,
                    "w1:p3" to DemoScript.Gemini,
                ),
            ),
        )
        machineStates[GPU_RIG_ID] = newMachineState(
            machine = gpuRigMachine,
            backbone = gpuRigBackbone,
            seed = MachineSeed(snapshot = gpuRigSnapshot),
        )

        publishMachineState(WORKBOX_ID, markConnected = true)
        publishMachineState(GPU_RIG_ID, markConnected = true)

        semanticNotificationBus.updateAgentSnippet(
            machineId = WORKBOX_ID,
            paneId = "w1:p1",
            snippet = "Allow Bash: `./gradlew :app:android:assembleDebug`?\n❯ [1] Approve (Enter)   [2] Always allow   [3] Cancel (Esc)",
        )
        semanticNotificationBus.updateAgentSnippet(
            machineId = WORKBOX_ID,
            paneId = "w1:p3",
            snippet = "✓ Verified all 19 Herdr color palettes (Gruvbox Dark default)",
        )
        semanticNotificationBus.updateAgentSnippet(
            machineId = GPU_RIG_ID,
            paneId = "w1:p2",
            snippet = "Compiling libghostty-vt (aarch64-linux-android) [120Hz SIMD]...",
        )
        semanticNotificationBus.publish(
            machineId = WORKBOX_ID,
            notification = SemanticNotification(
                bootId = workboxSnapshot.bootId,
                sequence = 1u,
                title = "Claude Code waiting for approval",
                body = "Allow Bash: ./gradlew :app:android:assembleDebug?",
                paneId = "w1:p1",
                agentName = "claude",
                agentStatus = AgentStatus.Blocked,
            ),
        )
        sshDebugLog.record(
            machineId = WORKBOX_ID,
            tag = "Demo",
            message = "Simulated SSH session of the demo host (simulated poll time 11 ms)",
        )
        sshDebugLog.record(
            machineId = GPU_RIG_ID,
            tag = "Demo",
            message = "Simulated SSH session of the demo host (simulated poll time 28 ms)",
        )
    }

    override suspend fun handleConnect(machineId: String): Boolean {
        if (!enabled) return false
        val state = machineStates[machineId]?.also { restoreFirstStateIfEmpty(machineId, it) }
            ?: createAdHocMachineState(machineId)
        sshStateManager.setConnectionProgress(machineId, ConnectionProgress.AuthenticatingSsh)
        sshStateManager.setConnectionProgress(machineId, ConnectionProgress.BootstrappingMoshOrBridge)
        sshStateManager.setConnectionProgress(machineId, ConnectionProgress.VerifyingUdpOrHello)
        sshStateManager.setConnectionProgress(machineId, ConnectionProgress.SyncingHerdrSnapshot)
        publishMachineState(state.machine.id, markConnected = true)
        sshDebugLog.record(
            machineId = machineId,
            tag = "DemoConnect",
            message = "Connected simulated machine $machineId (${state.backbone})",
        )
        return true
    }

    override suspend fun handleDisconnect(machineId: String): Boolean {
        if (!enabled) return false
        sshStateManager.markMachineDisconnected(machineId)
        sshDebugLog.record(
            machineId = machineId,
            tag = "DemoDisconnect",
            message = "Disconnected simulated machine $machineId",
        )
        return true
    }

    override suspend fun handleSetSurfaceLease(machineId: String, active: Boolean): Boolean {
        if (!enabled) return false
        val state = machineStates[machineId] ?: return false
        if (active) {
            sshStateManager.setRoamingStatus(machineId, RoamingStatus.Healthy)
            state.snapshot = state.snapshot.copy(revision = state.snapshot.revision + 1u)
            publishMachineState(machineId, markConnected = false)
            sshDebugLog.record(
                machineId = machineId,
                tag = "SurfaceLease",
                message = "Surface lease on: the demo host shows new frames again",
            )
        } else {
            sshStateManager.setRoamingStatus(machineId, RoamingStatus.SurfaceParked)
            sshDebugLog.record(
                machineId = machineId,
                tag = "SurfaceLease",
                message = "Surface lease off: the demo host shows no new frames",
            )
        }
        return true
    }

    override suspend fun handleEndpointCommand(
        machineId: String,
        method: String,
        paramsJson: String,
    ): String? {
        if (!enabled) return null
        val state = machineStates[machineId] ?: return null

        sshDebugLog.record(
            machineId = machineId,
            tag = "RPC",
            message = "$method $paramsJson",
        )

        val params by lazy(LazyThreadSafetyMode.NONE) {
            if (paramsJson.isBlank() || paramsJson == "{}") {
                EMPTY_JSON_OBJECT
            } else {
                runCatching { json.parseToJsonElement(paramsJson).jsonObject }
                    .getOrElse { EMPTY_JSON_OBJECT }
            }
        }

        when (method) {
            "client_shell.surface.set" -> {
                val active = params["active"]?.jsonPrimitive?.booleanOrNull ?: true
                handleSetSurfaceLease(machineId, active)
                return """{"result":{"type":"client_shell_surface_set","active":$active}}"""
            }

            "workspace.focus" -> {
                val targetWsId = params["workspace_id"]?.jsonPrimitive?.content ?: return null
                focusWorkspace(state, targetWsId)
                publishMachineState(machineId, markConnected = false)
                return """{"result":{"type":"workspace_info","workspace_id":"$targetWsId"}}"""
            }

            "workspace.create" -> {
                val nextIndex = nextIdNumber(state, "w", state.snapshot.workspaces.map { it.workspaceId })
                val newWsId = "w$nextIndex"
                val newTabId = "$newWsId:t1"
                val newPaneId = "$newWsId:p1"
                val label = params["label"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: "workspace-$nextIndex"
                val cwd = params["cwd"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: "/home/ian/workspace/herdr-tablet"
                val focus = params["focus"]?.jsonPrimitive?.booleanOrNull ?: true

                val newWorkspace = ClientShellWorkspace(
                    workspaceId = newWsId,
                    activeTabId = newTabId,
                    newWorkspaceCwd = cwd,
                    number = nextIndex,
                    label = label,
                    customLabel = true,
                    branch = "main",
                    focused = focus,
                    agentStatus = AgentStatus.Idle,
                )
                val newTab = ClientShellTab(
                    tabId = newTabId,
                    workspaceId = newWsId,
                    number = 1,
                    label = "1:main",
                    focused = focus,
                    agentStatus = AgentStatus.Idle,
                )
                val newPane = ClientShellPane(
                    paneId = newPaneId,
                    workspaceId = newWsId,
                    tabId = newTabId,
                    label = "$label · Pane #1",
                    cwd = cwd,
                    foregroundCwd = cwd,
                    focused = focus,
                )
                state.snapshot = state.snapshot.copy(
                    revision = state.snapshot.revision + 1u,
                    workspaces = state.snapshot.workspaces + newWorkspace,
                    tabs = state.snapshot.tabs + newTab,
                    panes = state.snapshot.panes + newPane,
                )
                if (focus) {
                    focusWorkspace(state, newWsId)
                }
                publishMachineState(machineId, markConnected = false)
                return """{"result":{"type":"workspace_created","workspace_id":"$newWsId"}}"""
            }

            "worktree.create" -> {
                val branch = params["branch"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: "feat/tablet-roam"
                val nextIndex = nextIdNumber(state, "w", state.snapshot.workspaces.map { it.workspaceId })
                val newWsId = "w$nextIndex"
                val newTabId = "$newWsId:t1"
                val newPaneId = "$newWsId:p1"
                val focus = params["focus"]?.jsonPrimitive?.booleanOrNull ?: true
                val label = "wt/${branch.substringAfterLast('/')}"

                val newWorkspace = ClientShellWorkspace(
                    workspaceId = newWsId,
                    activeTabId = newTabId,
                    newWorkspaceCwd = "/home/ian/workspace/worktrees/${branch.replace('/', '-')}",
                    number = nextIndex,
                    label = label,
                    branch = branch,
                    worktree = ClientShellWorktreeInfo(
                        key = "herdr-tablet/$branch",
                        label = label,
                        isLinkedWorktree = true,
                    ),
                    focused = focus,
                    agentStatus = AgentStatus.Idle,
                )
                val newTab = ClientShellTab(
                    tabId = newTabId,
                    workspaceId = newWsId,
                    number = 1,
                    label = "1:$label",
                    focused = focus,
                    agentStatus = AgentStatus.Idle,
                )
                val newPane = ClientShellPane(
                    paneId = newPaneId,
                    workspaceId = newWsId,
                    tabId = newTabId,
                    label = "$label · Pane #1",
                    cwd = newWorkspace.newWorkspaceCwd,
                    foregroundCwd = newWorkspace.newWorkspaceCwd,
                    focused = focus,
                )
                state.snapshot = state.snapshot.copy(
                    revision = state.snapshot.revision + 1u,
                    workspaces = state.snapshot.workspaces + newWorkspace,
                    tabs = state.snapshot.tabs + newTab,
                    panes = state.snapshot.panes + newPane,
                )
                if (focus) {
                    focusWorkspace(state, newWsId)
                }
                publishMachineState(machineId, markConnected = false)
                return """{"result":{"type":"worktree_created","workspace_id":"$newWsId","branch":"$branch"}}"""
            }

            "tab.focus" -> {
                val targetTabId = params["tab_id"]?.jsonPrimitive?.content ?: return null
                focusTab(state, targetTabId)
                publishMachineState(machineId, markConnected = false)
                return """{"result":{"type":"tab_info","tab_id":"$targetTabId"}}"""
            }

            "workspace.rename" -> {
                val wsId = params["workspace_id"]?.jsonPrimitive?.content
                    ?: return errorResponse("invalid_request", "invalid request: missing field `workspace_id`")
                val label = params["label"]?.jsonPrimitive?.content
                    ?: return errorResponse("invalid_request", "invalid request: missing field `label`")
                if (state.snapshot.workspaces.none { it.workspaceId == wsId }) {
                    return errorResponse("workspace_not_found", "workspace $wsId not found")
                }
                state.snapshot = state.snapshot.copy(
                    revision = state.snapshot.revision + 1u,
                    workspaces = state.snapshot.workspaces.map { ws ->
                        if (ws.workspaceId == wsId) ws.copy(label = label, customLabel = true) else ws
                    },
                )
                publishMachineState(machineId, markConnected = false)
                return """{"result":{"type":"workspace_info","workspace_id":"$wsId"}}"""
            }

            "tab.rename" -> {
                val tabId = params["tab_id"]?.jsonPrimitive?.content
                    ?: return errorResponse("invalid_request", "invalid request: missing field `tab_id`")
                val label = params["label"]?.jsonPrimitive?.content
                    ?: return errorResponse("invalid_request", "invalid request: missing field `label`")
                if (state.snapshot.tabs.none { it.tabId == tabId }) {
                    return errorResponse("tab_not_found", "tab $tabId not found")
                }
                state.snapshot = state.snapshot.copy(
                    revision = state.snapshot.revision + 1u,
                    tabs = state.snapshot.tabs.map { if (it.tabId == tabId) it.copy(label = label) else it },
                )
                publishMachineState(machineId, markConnected = false)
                return """{"result":{"type":"tab_info","tab_id":"$tabId"}}"""
            }

            "tab.create" -> {
                val wsId = params["workspace_id"]?.jsonPrimitive?.content
                    ?: state.snapshot.focusedWorkspaceId
                    ?: "w1"
                if (state.snapshot.workspaces.none { it.workspaceId == wsId }) {
                    return errorResponse("workspace_not_found", "workspace $wsId not found")
                }
                val wsTabs = state.snapshot.tabs.filter { it.workspaceId == wsId }
                val nextNum = nextIdNumber(state, "$wsId:t", wsTabs.map { it.tabId })
                val newTabId = "$wsId:t$nextNum"
                val newPaneId = "$wsId:p${nextPaneNumber(state, wsId)}"
                val label = params["label"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: "$nextNum:shell"
                val focus = params["focus"]?.jsonPrimitive?.booleanOrNull ?: true

                val newTab = ClientShellTab(
                    tabId = newTabId,
                    workspaceId = wsId,
                    number = nextNum,
                    label = label,
                    focused = focus,
                    agentStatus = AgentStatus.Idle,
                )
                val newPane = ClientShellPane(
                    paneId = newPaneId,
                    workspaceId = wsId,
                    tabId = newTabId,
                    label = "Shell · $newPaneId",
                    cwd = "/home/ian/workspace/herdr-tablet",
                    foregroundCwd = "/home/ian/workspace/herdr-tablet",
                    focused = focus,
                )
                state.snapshot = state.snapshot.copy(
                    revision = state.snapshot.revision + 1u,
                    tabs = state.snapshot.tabs + newTab,
                    panes = state.snapshot.panes + newPane,
                )
                if (focus) {
                    focusTab(state, newTabId)
                }
                publishMachineState(machineId, markConnected = false)
                return """{"result":{"type":"tab_created","tab_id":"$newTabId"}}"""
            }

            "pane.focus" -> {
                val targetPaneId = params["pane_id"]?.jsonPrimitive?.content ?: return null
                focusPane(state, targetPaneId)
                publishMachineState(machineId, markConnected = false)
                return """{"result":{"type":"pane_info","pane_id":"$targetPaneId"}}"""
            }

            "pane.split" -> {
                // Herdr reads `target_pane_id` here. It ignores `pane_id`.
                val targetPaneId = params["target_pane_id"]?.jsonPrimitive?.content ?: state.snapshot.focusedPaneId
                val target = state.snapshot.panes.firstOrNull { it.paneId == targetPaneId }
                    ?: return errorResponse("pane_not_found", "pane ${targetPaneId.orEmpty()} not found")
                val newPaneIndex = nextPaneNumber(state, target.workspaceId)
                val newPaneId = "${target.workspaceId}:p$newPaneIndex"
                val direction = params["direction"]?.jsonPrimitive?.content ?: "right"
                // The target pane keeps the part `ratio` of its area, and the new pane gets the remainder.
                val ratio = params["ratio"]?.jsonPrimitive?.floatOrNull?.coerceIn(0.15f, 0.85f) ?: 0.5f
                val newPane = ClientShellPane(
                    paneId = newPaneId,
                    workspaceId = target.workspaceId,
                    tabId = target.tabId,
                    label = "Split ($direction) · Pane #$newPaneIndex",
                    cwd = "/home/ian/workspace/herdr-tablet",
                    foregroundCwd = "/home/ian/workspace/herdr-tablet",
                    focused = true,
                )
                // Read the tree before the snapshot gets the new pane: the tree must agree with the snapshot.
                layoutFor(state, target.tabId)?.let { root ->
                    state.layouts[target.tabId] = root.withSplit(
                        paneId = target.paneId,
                        newPaneId = newPaneId,
                        direction = if (direction == "down") {
                            PaneSurfaceSplitDirection.Horizontal
                        } else {
                            PaneSurfaceSplitDirection.Vertical
                        },
                        ratio = ratio,
                    )
                }
                state.snapshot = state.snapshot.copy(
                    revision = state.snapshot.revision + 1u,
                    panes = state.snapshot.panes + newPane,
                )
                focusPane(state, newPaneId)
                publishMachineState(machineId, markConnected = false)
                return """{"result":{"type":"pane_info","pane_id":"$newPaneId"}}"""
            }

            "tab.close" -> {
                val tabId = (params["tab_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: return errorResponse("invalid_request", "invalid request: missing field `tab_id`")
                if (!closeTab(machineId, state, tabId)) {
                    return errorResponse("tab_not_found", "tab $tabId not found")
                }
                publishMachineState(machineId, markConnected = false)
                return """{"result":{"type":"ok"}}"""
            }

            "pane.close" -> {
                val paneId = (params["pane_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: return errorResponse("invalid_request", "invalid request: missing field `pane_id`")
                if (!closePane(machineId, state, paneId)) {
                    return errorResponse("pane_not_found", "pane $paneId not found")
                }
                publishMachineState(machineId, markConnected = false)
                return """{"result":{"type":"ok"}}"""
            }

            "pane.zoom" -> {
                val activeTabId = state.snapshot.focusedTabId ?: "w1:t1"
                val mode = params["mode"]?.jsonPrimitive?.content ?: "toggle"
                state.snapshot = state.snapshot.copy(
                    revision = state.snapshot.revision + 1u,
                    tabs = state.snapshot.tabs.map { tab ->
                        if (tab.tabId == activeTabId) {
                            val nextZoom = when (mode) {
                                "on", "enable", "true" -> true
                                "off", "disable", "false" -> false
                                else -> !tab.zoomed
                            }
                            tab.copy(zoomed = nextZoom)
                        } else {
                            tab
                        }
                    },
                )
                publishMachineState(machineId, markConnected = false)
                return """{"result":{"type":"pane_zoom","tab_id":"$activeTabId"}}"""
            }

            "layout.set_split_ratio" -> {
                val ratio = params["ratio"]?.jsonPrimitive?.floatOrNull?.coerceIn(0.15f, 0.85f) ?: 0.5f
                val pathArray = params["path"] as? JsonArray
                val path = pathArray?.mapNotNull { it.jsonPrimitive.booleanOrNull }.orEmpty()
                val tabId = params["tab_id"]?.jsonPrimitive?.content ?: state.snapshot.focusedTabId
                if (tabId != null) {
                    layoutFor(state, tabId)?.let { root -> state.layouts[tabId] = root.withRatio(path, ratio) }
                }
                state.snapshot = state.snapshot.copy(revision = state.snapshot.revision + 1u)
                publishMachineState(machineId, markConnected = false)
                return """{"result":{"type":"layout_split_ratio_set","ratio":$ratio}}"""
            }

            "agent.focus" -> {
                val targetPaneId = when (val resolved = resolveAgentTargetParam(state, params)) {
                    is TargetResolution.Found -> resolved.paneId
                    is TargetResolution.Error -> return resolved.response
                }
                focusPane(state, targetPaneId)
                publishMachineState(machineId, markConnected = false)
                return """{"result":{"type":"agent_info","pane_id":"$targetPaneId"}}"""
            }

            "agent.send_keys" -> {
                val targetPaneId = when (val resolved = resolveAgentTargetParam(state, params)) {
                    is TargetResolution.Found -> resolved.paneId
                    is TargetResolution.Error -> return resolved.response
                }
                applySendKeys(machineId, state, targetPaneId, params)
                return """{"result":{"type":"ok"}}"""
            }

            "pane.send_keys" -> {
                val targetPaneId = params["pane_id"]?.jsonPrimitive?.content
                    ?: state.snapshot.focusedPaneId
                    ?: "w1:p1"
                applySendKeys(machineId, state, targetPaneId, params)
                return """{"result":{"type":"ok"}}"""
            }

            "agent.prompt" -> {
                val targetPaneId = when (val resolved = resolveAgentTargetParam(state, params)) {
                    is TargetResolution.Found -> resolved.paneId
                    is TargetResolution.Error -> return resolved.response
                }
                val promptText = (params["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: return errorResponse("invalid_request", "invalid request: missing field `text`")
                if (promptText.isEmpty()) {
                    return errorResponse("empty_agent_prompt", "agent prompt must not be empty")
                }
                submitPromptToPane(machineId, state, targetPaneId, promptText)
                publishMachineState(machineId, markConnected = false)
                return """{"result":{"type":"agent_prompted","pane_id":"$targetPaneId"}}"""
            }

            "pane.send_input" -> {
                val targetPaneId = params["pane_id"]?.jsonPrimitive?.content
                    ?: state.snapshot.focusedPaneId
                    ?: "w1:p1"
                val promptText = params["text"]?.jsonPrimitive?.content
                    ?: ""
                submitPromptToPane(machineId, state, targetPaneId, promptText)
                publishMachineState(machineId, markConnected = false)
                return """{"result":{"type":"agent_prompted","pane_id":"$targetPaneId"}}"""
            }

            "agent.read" -> {
                val targetPaneId = when (val resolved = resolveAgentTargetParam(state, params)) {
                    is TargetResolution.Found -> resolved.paneId
                    is TargetResolution.Error -> return resolved.response
                }
                return buildPaneReadResponse(machineId, targetPaneId)
            }

            "pane.read" -> {
                val targetPaneId = params["pane_id"]?.jsonPrimitive?.content
                    ?: state.snapshot.focusedPaneId
                    ?: "w1:p1"
                return buildPaneReadResponse(machineId, targetPaneId)
            }

            "pane.selection.read" -> {
                val targetPaneId = params["pane_id"]?.jsonPrimitive?.content
                    ?: state.snapshot.focusedPaneId
                    ?: "w1:p1"
                return """{"result":{"type":"pane_selection","pane_id":"$targetPaneId","text":"./gradlew :app:android:assembleDebug"}}"""
            }

            else -> {
                return """{"result":{"type":"ok"}}"""
            }
        }
    }

    override suspend fun handlePaneInput(
        machineId: String,
        paneId: String,
        inputJson: String,
    ): Boolean {
        if (!enabled) return false
        val state = machineStates[machineId] ?: return false
        val decodedEvent = runCatching {
            json.decodeFromString(ClientPaneInputEvent.serializer(), inputJson)
        }.getOrNull()
        val keyEvent = (decodedEvent as? ClientPaneInputEvent.Key)?.event
        val lower = inputJson.lowercase()

        when {
            keyEvent?.code == ClientKeyCode.Enter ||
                (keyEvent?.resolvedCharacter?.equals("y", ignoreCase = true) == true && !keyEvent.ctrl) ||
                lower.contains("\"enter\"") ||
                lower.contains("char_y") ||
                lower.contains("approve") -> {
                resolveAgentPermissionPrompt(machineId, state, paneId, approved = true)
            }

            keyEvent?.code == ClientKeyCode.Escape ||
                (keyEvent?.resolvedCharacter?.equals("n", ignoreCase = true) == true && !keyEvent.ctrl) ||
                (keyEvent?.resolvedCharacter?.equals("c", ignoreCase = true) == true && keyEvent.ctrl) ||
                lower.contains("\"escape\"") ||
                lower.contains("char_n") ||
                lower.contains("reject") ||
                lower.contains("char_c") ||
                lower.contains("\"ctrl+c\"") -> {
                resolveAgentPermissionPrompt(machineId, state, paneId, approved = false)
            }

            lower.contains("backspace") -> {
                val input = state.paneInputs[paneId].orEmpty()
                if (input.isNotEmpty()) {
                    // A surrogate pair is one character for the user, so Backspace removes the two units.
                    val endsWithPair = input.length >= 2 &&
                        input.last().isLowSurrogate() &&
                        input[input.length - 2].isHighSurrogate()
                    state.paneInputs[paneId] = input.dropLast(if (endsWithPair) 2 else 1)
                }
            }

            else -> {
                val extractedText = extractTextFromInputJson(inputJson)
                if (!extractedText.isNullOrEmpty()) {
                    if (extractedText.contains('\n')) {
                        submitPromptToPane(machineId, state, paneId, extractedText.trim())
                    } else if (state.snapshot.panes.any { it.paneId == paneId }) {
                        // The typed text stays with its pane, as on a real server. A closed pane keeps no text.
                        state.paneInputs[paneId] = state.paneInputs[paneId].orEmpty() + extractedText
                    }
                }
            }
        }

        state.snapshot = state.snapshot.copy(revision = state.snapshot.revision + 1u)
        publishMachineState(machineId, markConnected = false)
        return true
    }

    override suspend fun handleResizeShell(
        machineId: String,
        cols: UShort,
        rows: UShort,
    ): Boolean {
        if (!enabled) return false
        val state = machineStates[machineId] ?: return false
        state.cols = cols.toInt().coerceIn(MIN_COLS, MAX_COLS).toUShort()
        state.rows = rows.toInt().coerceIn(MIN_ROWS, MAX_ROWS).toUShort()
        state.snapshot = state.snapshot.copy(revision = state.snapshot.revision + 1u)
        publishMachineState(machineId, markConnected = false)
        return true
    }

    private sealed interface TargetResolution {
        data class Found(val paneId: String) : TargetResolution
        data class Error(val response: String) : TargetResolution
    }

    /**
     * Resolves an `agent.*` [target] against the snapshot of [state] with the Herdr rules. When a pane of the snapshot
     * has that pane ID, this function returns it. Else when one agent of the snapshot has that name, this function
     * returns the `paneId` of that agent. Else it returns null.
     */
    private fun resolveAgentTarget(state: SimulatedMachineState, target: String): String? =
        if (state.snapshot.panes.any { it.paneId == target }) {
            target
        } else {
            state.snapshot.agents.singleOrNull { it.name == target }?.paneId
        }

    private fun resolveAgentTargetParam(state: SimulatedMachineState, params: JsonObject): TargetResolution {
        val target = (params["target"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.isNotBlank() }
            ?: return TargetResolution.Error(
                errorResponse("invalid_request", "invalid request: missing field `target`"),
            )
        val resolvedPaneId = resolveAgentTarget(state, target)
            ?: return TargetResolution.Error(
                errorResponse("agent_not_found", "agent target $target not found"),
            )
        return TargetResolution.Found(resolvedPaneId)
    }

    private fun applySendKeys(
        machineId: String,
        state: SimulatedMachineState,
        targetPaneId: String,
        params: JsonObject,
    ) {
        val keys = (params["keys"] as? JsonArray)
            ?.map { it.jsonPrimitive.content }
            .orEmpty()
        val joinedKeys = keys.joinToString(" ").lowercase()
        if (joinedKeys.contains("enter") || joinedKeys.contains("y") || joinedKeys.contains("1")) {
            resolveAgentPermissionPrompt(machineId, state, targetPaneId, approved = true)
        } else if (joinedKeys.contains("esc") || joinedKeys.contains("n") || joinedKeys.contains("3")) {
            resolveAgentPermissionPrompt(machineId, state, targetPaneId, approved = false)
        }
        publishMachineState(machineId, markConnected = false)
    }

    private fun buildPaneReadResponse(machineId: String, targetPaneId: String): String {
        val snippet = semanticNotificationBus.snippetFor(machineId, targetPaneId)
            ?: "Pane $targetPaneId ready."
        val escaped = snippet.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        return """{"result":{"type":"pane_read","pane_id":"$targetPaneId","text":"$escaped"}}"""
    }

    private fun errorResponse(code: String, message: String): String =
        json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                putJsonObject("error") {
                    put("code", code)
                    put("message", message)
                }
            },
        )

    private fun resolveAgentPermissionPrompt(
        machineId: String,
        state: SimulatedMachineState,
        paneId: String,
        approved: Boolean,
    ) {
        val nextStatus = if (approved) AgentStatus.Working else AgentStatus.Idle
        val statusSummary = if (approved) {
            "✓ Approved: running `./gradlew :app:android:assembleDebug` (BUILD SUCCESSFUL in 1.8s)"
        } else {
            "✕ Rejected bash command; awaiting next instruction."
        }
        state.claudeApprovalNote = statusSummary
        state.paneInputs.remove(paneId)

        val updatedAgents = state.snapshot.agents.map { agent ->
            if (agent.paneId == paneId || agent.agentStatus == AgentStatus.Blocked) {
                agent.copy(
                    agentStatus = nextStatus,
                    title = statusSummary,
                    stateChangeSeq = agent.stateChangeSeq + 1u,
                )
            } else {
                agent
            }
        }
        val activeWsId = state.snapshot.focusedWorkspaceId ?: "w1"
        val activeTabId = state.snapshot.focusedTabId ?: "w1:t1"
        state.snapshot = state.snapshot.copy(
            revision = state.snapshot.revision + 1u,
            agents = updatedAgents,
            workspaces = state.snapshot.workspaces.map { ws ->
                if (ws.workspaceId == activeWsId) ws.copy(agentStatus = nextStatus) else ws
            },
            tabs = state.snapshot.tabs.map { tab ->
                if (tab.tabId == activeTabId) tab.copy(agentStatus = nextStatus) else tab
            },
        )
        semanticNotificationBus.updateAgentSnippet(
            machineId = machineId,
            paneId = paneId,
            snippet = statusSummary,
        )
    }

    private fun submitPromptToPane(
        machineId: String,
        state: SimulatedMachineState,
        paneId: String,
        promptText: String,
    ) {
        if (promptText.isBlank()) return
        val lines = state.paneExtraLines.getOrPut(paneId) { mutableListOf() }
        lines.add("❯ $promptText")
        lines.add("● Agent executing: $promptText")
        state.paneInputs.remove(paneId)
        state.claudeApprovalNote = "✓ Prompt submitted: $promptText"

        val updatedAgents = state.snapshot.agents.map { agent ->
            if (agent.paneId == paneId) {
                agent.copy(
                    agentStatus = AgentStatus.Working,
                    title = "Working: $promptText",
                    stateChangeSeq = agent.stateChangeSeq + 1u,
                )
            } else {
                agent
            }
        }
        state.snapshot = state.snapshot.copy(
            revision = state.snapshot.revision + 1u,
            agents = updatedAgents,
        )
        semanticNotificationBus.updateAgentSnippet(
            machineId = machineId,
            paneId = paneId,
            snippet = "❯ $promptText\n● Agent executing task...",
        )
    }

    private fun focusWorkspace(state: SimulatedMachineState, workspaceId: String) {
        val ws = state.snapshot.workspaces.firstOrNull { it.workspaceId == workspaceId } ?: return
        val tabId = ws.activeTabId
            ?: state.snapshot.tabs.firstOrNull { it.workspaceId == workspaceId }?.tabId
            ?: "w1:t1"
        val paneId = state.snapshot.panes.firstOrNull { it.tabId == tabId }?.paneId
            ?: state.snapshot.focusedPaneId
            ?: "w1:p1"
        state.snapshot = state.snapshot.copy(
            revision = state.snapshot.revision + 1u,
            focusedWorkspaceId = workspaceId,
            focusedTabId = tabId,
            focusedPaneId = paneId,
            workspaces = state.snapshot.workspaces.map { it.copy(focused = it.workspaceId == workspaceId) },
            tabs = state.snapshot.tabs.map { it.copy(focused = it.tabId == tabId) },
            panes = state.snapshot.panes.map { it.copy(focused = it.paneId == paneId) },
            agents = state.snapshot.agents.map { it.copy(focused = it.paneId == paneId) },
        )
    }

    private fun focusTab(state: SimulatedMachineState, tabId: String) {
        val tab = state.snapshot.tabs.firstOrNull { it.tabId == tabId } ?: return
        val paneId = state.snapshot.panes.firstOrNull { it.tabId == tabId }?.paneId
            ?: state.snapshot.focusedPaneId
            ?: "w1:p1"
        state.snapshot = state.snapshot.copy(
            revision = state.snapshot.revision + 1u,
            focusedWorkspaceId = tab.workspaceId,
            focusedTabId = tabId,
            focusedPaneId = paneId,
            workspaces = state.snapshot.workspaces.map {
                it.copy(
                    focused = it.workspaceId == tab.workspaceId,
                    activeTabId = if (it.workspaceId == tab.workspaceId) tabId else it.activeTabId,
                )
            },
            tabs = state.snapshot.tabs.map { it.copy(focused = it.tabId == tabId) },
            panes = state.snapshot.panes.map { it.copy(focused = it.paneId == paneId) },
            agents = state.snapshot.agents.map { it.copy(focused = it.paneId == paneId) },
        )
    }

    private fun focusPane(state: SimulatedMachineState, paneId: String) {
        val pane = state.snapshot.panes.firstOrNull { it.paneId == paneId } ?: return
        state.snapshot = state.snapshot.copy(
            revision = state.snapshot.revision + 1u,
            focusedWorkspaceId = pane.workspaceId,
            focusedTabId = pane.tabId,
            focusedPaneId = paneId,
            workspaces = state.snapshot.workspaces.map { it.copy(focused = it.workspaceId == pane.workspaceId) },
            tabs = state.snapshot.tabs.map { it.copy(focused = it.tabId == pane.tabId) },
            panes = state.snapshot.panes.map { it.copy(focused = it.paneId == paneId) },
            agents = state.snapshot.agents.map { it.copy(focused = it.paneId == paneId) },
        )
    }

    /**
     * Closes the pane [paneId], as `pane.close` of Herdr does. Returns false when the snapshot has no such pane.
     *
     * The design document gives these rules: the parameter is `pane_id`, the answer is `ok`, and the close of the
     * last pane of a tab also closes the tab. The repository has no evidence for the other rules of an upstream
     * Herdr server. Thus this function uses the most plain rules:
     * - The other node of the split of the closed pane gets the area of the closed pane.
     * - When the closed pane had the focus, the first pane of that other node gets the focus.
     * - A zoom of the tab stops.
     * - The ids of the other panes do not change.
     */
    private fun closePane(machineId: String, state: SimulatedMachineState, paneId: String): Boolean {
        val pane = state.snapshot.panes.firstOrNull { it.paneId == paneId } ?: return false
        val tabPanes = state.snapshot.panes.filter { it.tabId == pane.tabId }
        if (tabPanes.size == 1) return closeTab(machineId, state, pane.tabId)

        val root = layoutFor(state, pane.tabId)
        val nextFocusId = root?.siblingOf(paneId)?.paneIds()?.firstOrNull()
            ?: tabPanes.first { it.paneId != paneId }.paneId
        val hadFocus = state.snapshot.focusedPaneId == paneId
        root?.withoutPane(paneId)?.let { state.layouts[pane.tabId] = it }
        state.snapshot = state.snapshot.copy(
            tabs = state.snapshot.tabs.map { if (it.tabId == pane.tabId) it.copy(zoomed = false) else it },
        )
        removePanes(machineId, state, pane.workspaceId, setOf(paneId))
        if (hadFocus) focusPane(state, nextFocusId)
        return true
    }

    /**
     * Closes the tab [tabId] and its panes, as `tab.close` of Herdr does. Returns false when the snapshot has no
     * such tab.
     *
     * The design document gives these rules: the parameter is `tab_id`, the answer is `ok`, and the panes of the tab
     * close. The repository has no evidence for the other rules of an upstream Herdr server. Thus this function
     * uses the most plain rules:
     * - The close of the last tab of a workspace also closes the workspace, as the close of the last pane does.
     * - When the closed tab was the active tab of its workspace, the tab before it becomes the active tab. When the
     *   closed tab was the first tab, the tab after it becomes the active tab.
     * - When the closed tab had the focus, the new active tab gets the focus.
     * - The ids and the numbers of the other tabs do not change.
     */
    private fun closeTab(machineId: String, state: SimulatedMachineState, tabId: String): Boolean {
        val tab = state.snapshot.tabs.firstOrNull { it.tabId == tabId } ?: return false
        val workspaceTabs = state.snapshot.tabs.filter { it.workspaceId == tab.workspaceId }
        if (workspaceTabs.size == 1) return closeWorkspace(machineId, state, tab.workspaceId)

        val index = workspaceTabs.indexOf(tab)
        val nextTabId = (workspaceTabs.getOrNull(index - 1) ?: workspaceTabs[index + 1]).tabId
        val hadFocus = state.snapshot.focusedTabId == tabId
        val paneIds = state.snapshot.panes.filter { it.tabId == tabId }.map { it.paneId }.toSet()
        state.layouts.remove(tabId)
        keepClosedIdNumber(state, "${tab.workspaceId}:t", tabId)
        state.snapshot = state.snapshot.copy(
            tabs = state.snapshot.tabs.filterNot { it.tabId == tabId },
            workspaces = state.snapshot.workspaces.map { workspace ->
                if (workspace.workspaceId == tab.workspaceId && workspace.activeTabId == tabId) {
                    workspace.copy(activeTabId = nextTabId)
                } else {
                    workspace
                }
            },
        )
        removePanes(machineId, state, tab.workspaceId, paneIds)
        if (hadFocus) focusTab(state, nextTabId)
        return true
    }

    /**
     * Closes the workspace [workspaceId] with its tabs and its panes. The close of the last tab of a workspace
     * calls it. The repository has no evidence for the focus rule of an upstream Herdr server, so this function
     * uses the most plain rule: when the closed workspace had the focus, the workspace before it gets the focus.
     * When the closed workspace was the first workspace, the workspace after it gets the focus. When no workspace
     * stays, the snapshot has no focus, and the frame has the one pane of [fallbackLayout].
     */
    private fun closeWorkspace(machineId: String, state: SimulatedMachineState, workspaceId: String): Boolean {
        val workspaces = state.snapshot.workspaces
        val index = workspaces.indexOfFirst { it.workspaceId == workspaceId }
        val nextWorkspaceId = (workspaces.getOrNull(index - 1) ?: workspaces.getOrNull(index + 1))?.workspaceId
        val hadFocus = state.snapshot.focusedWorkspaceId == workspaceId
        val tabIds = state.snapshot.tabs.filter { it.workspaceId == workspaceId }.map { it.tabId }
        val paneIds = state.snapshot.panes.filter { it.workspaceId == workspaceId }.map { it.paneId }.toSet()
        tabIds.forEach { state.layouts.remove(it) }
        keepClosedIdNumber(state, "w", workspaceId)
        state.snapshot = state.snapshot.copy(
            workspaces = workspaces.filterNot { it.workspaceId == workspaceId },
            tabs = state.snapshot.tabs.filterNot { it.workspaceId == workspaceId },
        )
        removePanes(machineId, state, workspaceId, paneIds)
        if (hadFocus) {
            if (nextWorkspaceId != null) {
                focusWorkspace(state, nextWorkspaceId)
            } else {
                state.snapshot = state.snapshot.copy(
                    focusedWorkspaceId = null,
                    focusedTabId = null,
                    focusedPaneId = null,
                )
            }
        }
        return true
    }

    /**
     * Removes the panes [paneIds] of the workspace [workspaceId] from [state], with their agents and their texts,
     * and adds one to the revision. When a removed pane had an agent, the agent does not need the user after the
     * close, and the workspace and its tabs get the status of the agents that stay ([refreshAgentStatus]).
     */
    private fun removePanes(
        machineId: String,
        state: SimulatedMachineState,
        workspaceId: String,
        paneIds: Set<String>,
    ) {
        val hadAgent = state.snapshot.agents.any { it.paneId in paneIds }
        state.snapshot = state.snapshot.copy(
            revision = state.snapshot.revision + 1u,
            panes = state.snapshot.panes.filterNot { it.paneId in paneIds },
            agents = state.snapshot.agents.filterNot { it.paneId in paneIds },
        )
        paneIds.forEach { paneId ->
            keepClosedIdNumber(state, "$workspaceId:p", paneId)
            state.paneInputs.remove(paneId)
            state.paneExtraLines.remove(paneId)
            state.paneScripts.remove(paneId)
        }
        if (hadAgent) {
            semanticNotificationBus.setAgentsNeedingUser(
                machineId = machineId,
                statuses = semanticNotificationBus.agentsNeedingUser.value[machineId].orEmpty() - paneIds,
            )
            refreshAgentStatus(state, workspaceId)
        }
    }

    /**
     * Sets the agent status of the workspace [workspaceId] and of each of its tabs from the agents that they have
     * now: the status with the highest priority, or [AgentStatus.Idle] with no agent. The repository has no
     * evidence that an upstream Herdr server uses this rule.
     */
    private fun refreshAgentStatus(state: SimulatedMachineState, workspaceId: String) {
        fun statusOf(agents: List<ClientShellAgent>): AgentStatus =
            agents.minByOrNull { it.agentStatus.priorityOrder }?.agentStatus ?: AgentStatus.Idle

        val agents = state.snapshot.agents
        state.snapshot = state.snapshot.copy(
            workspaces = state.snapshot.workspaces.map { workspace ->
                if (workspace.workspaceId == workspaceId) {
                    workspace.copy(agentStatus = statusOf(agents.filter { it.workspaceId == workspaceId }))
                } else {
                    workspace
                }
            },
            tabs = state.snapshot.tabs.map { tab ->
                if (tab.workspaceId == workspaceId) {
                    tab.copy(agentStatus = statusOf(agents.filter { it.tabId == tab.tabId }))
                } else {
                    tab
                }
            },
        )
    }

    /** Returns the number at the end of [id], for example 4 for `w1:p4`, or 0 when [id] has no number there. */
    private fun idNumber(id: String): Int = id.takeLastWhile { it.isDigit() }.toIntOrNull() ?: 0

    /**
     * Returns the number for a new id of [kind]: one more than the highest number of the open [ids] and of the
     * closed ids of [kind]. Thus a new workspace, tab, or pane does not get the id of one that is open, and it
     * does not get the id of one that closed.
     */
    private fun nextIdNumber(state: SimulatedMachineState, kind: String, ids: List<String>): Int =
        max(ids.maxOfOrNull(::idNumber) ?: 0, state.closedIdNumbers[kind] ?: 0) + 1

    /** Keeps the number of the closed [id] of [kind], so that [nextIdNumber] does not give it again. */
    private fun keepClosedIdNumber(state: SimulatedMachineState, kind: String, id: String) {
        state.closedIdNumbers[kind] = max(state.closedIdNumbers[kind] ?: 0, idNumber(id))
    }

    /** Returns the number for the id of a new pane of the workspace [workspaceId]. See [nextIdNumber]. */
    private fun nextPaneNumber(state: SimulatedMachineState, workspaceId: String): Int =
        nextIdNumber(
            state = state,
            kind = "$workspaceId:p",
            ids = state.snapshot.panes.filter { it.workspaceId == workspaceId }.map { it.paneId },
        )

    private fun createAdHocMachineState(machineId: String): SimulatedMachineState {
        val machine = machineStore?.getMachine(machineId) ?: HostMachine(
            id = machineId,
            name = machineId,
            hostname = "$machineId.tailnet.ts.net",
            username = "ian",
        ).also { fakeMachineIds = fakeMachineIds + machineId }
        val backbone = ActiveBackbone.SshEndpoint(rttMs = 14)
        // An ad hoc machine starts as a copy of the first state of the `workbox` machine: its snapshot, its pane
        // trees, and its demo texts. A change of `workbox`, for example a pane close, has no effect on the copy.
        val workboxSeed = machineSeeds[WORKBOX_ID]
        val seed = workboxSeed?.copy(snapshot = workboxSeed.snapshot.copy(bootId = "boot-$machineId"))
            ?: MachineSeed(snapshot = ClientShellSnapshot(bootId = "boot-$machineId", revision = 1u))
        return newMachineState(machine, backbone, seed).also { machineStates[machineId] = it }
    }

    /** Makes the state of a machine from its [seed], and keeps the [seed] for [restoreFirstStateIfEmpty]. */
    private fun newMachineState(
        machine: HostMachine,
        backbone: ActiveBackbone,
        seed: MachineSeed,
    ): SimulatedMachineState {
        machineSeeds[machine.id] = seed
        return SimulatedMachineState(
            machine = machine,
            backbone = backbone,
            layouts = seed.layouts.toMutableMap(),
            paneScripts = seed.paneScripts.toMutableMap(),
            snapshot = seed.snapshot,
        )
    }

    /**
     * Gives a machine its first state again when its snapshot has no workspace. Each new connection calls it.
     *
     * The close of the last workspace gives a snapshot with no workspace. `tab.create` and `pane.split` then have
     * no target. The repository has no evidence for the behavior of an upstream Herdr server that has no workspace.
     * Thus the simulated server uses the most plain rule: a new connection to a machine that has no workspace
     * finds the first workspaces, tabs, panes, and agents of that machine, as after a new start of its server.
     * The revision continues to increase. A machine that has a workspace does not change.
     */
    private fun restoreFirstStateIfEmpty(machineId: String, state: SimulatedMachineState) {
        if (state.snapshot.workspaces.isNotEmpty()) return
        val seed = machineSeeds[machineId] ?: return
        state.snapshot = seed.snapshot.copy(revision = state.snapshot.revision + 1u)
        state.layouts.clear()
        state.layouts.putAll(seed.layouts)
        state.paneScripts.clear()
        state.paneScripts.putAll(seed.paneScripts)
        state.paneInputs.clear()
        state.paneExtraLines.clear()
        state.closedIdNumbers.clear()
        state.claudeApprovalNote = null
        semanticNotificationBus.setAgentsNeedingUser(
            machineId = machineId,
            statuses = seed.snapshot.agents.associate { it.paneId to it.agentStatus },
        )
    }

    private fun publishMachineState(machineId: String, markConnected: Boolean) {
        val state = machineStates[machineId] ?: return
        if (markConnected) {
            sshStateManager.markMachineConnected(machineId, state.backbone)
        }
        endpointSnapshotBus.publish(machineId, state.snapshot)
        paneSurfaceBus.publish(machineId, buildSurfaceFrame(state))
    }

    /**
     * Returns the pane tree of the tab [tabId], or null when the tab has no pane. When the stored tree does not have
     * the same panes as the snapshot, a new tree from [fakeLayoutOf] replaces it.
     */
    private fun layoutFor(state: SimulatedMachineState, tabId: String): FakeLayoutNode? {
        val paneIds = state.snapshot.panes.filter { it.tabId == tabId }.map { it.paneId }
        val stored = state.layouts[tabId]
        if (stored != null && stored.paneIds().toSet() == paneIds.toSet()) return stored
        val next = fakeLayoutOf(paneIds)
        if (next == null) state.layouts.remove(tabId) else state.layouts[tabId] = next
        return next
    }

    /**
     * Makes the frame of the focused tab with the rules of `RealHerdrSshClient`. The frame shows each pane of the tab
     * in the area that the pane tree gives to it. When the tab has a zoom, the frame shows only the focused pane.
     * Each pane shows its last rows, and its long lines wrap ([layoutPaneRows]). The cursor is in the focused pane.
     * When the focused tab has no pane, the frame has the one pane of [fallbackLayout]. Thus each frame has a
     * minimum of one pane, one pane with the focus, and a cursor.
     */
    private fun buildSurfaceFrame(state: SimulatedMachineState): PaneSurfaceFrame {
        val totalCols = state.cols.toInt().coerceIn(MIN_COLS, MAX_COLS)
        val totalRows = state.rows.toInt().coerceIn(MIN_ROWS, MAX_ROWS)
        val cells = MutableList(totalCols * totalRows) { CellData.EMPTY }
        val fullRect = SurfaceRect(0u, 0u, totalCols.toUShort(), totalRows.toUShort())

        val snapshot = state.snapshot
        val activeTab = snapshot.tabs.firstOrNull { it.tabId == snapshot.focusedTabId }
        val root = activeTab?.let { layoutFor(state, it.tabId) }
        val focusedPaneId = snapshot.focusedPaneId?.takeIf { root?.paneIds()?.contains(it) == true }
        val layout = when {
            activeTab == null || root == null -> fallbackLayout(snapshot, fullRect)

            activeTab.zoomed && focusedPaneId != null -> PaneLayoutSnapshot(
                workspaceId = activeTab.workspaceId,
                tabId = activeTab.tabId,
                zoomed = true,
                panes = listOf(PaneLayoutPane(paneId = focusedPaneId, rect = fullRect, focused = true)),
            )

            else -> root.toLayoutSnapshot(activeTab.workspaceId, activeTab.tabId, fullRect, focusedPaneId)
        }

        var cursor: CursorState? = null
        val surfacePanes = layout.panes.map { layoutPane ->
            val rect = layoutPane.rect
            val agent = snapshot.agents.firstOrNull { it.paneId == layoutPane.paneId }
            val paneRows = writeLinesIntoRect(
                cells = cells,
                gridCols = totalCols,
                gridRows = totalRows,
                rect = rect,
                lines = paneLines(state, layoutPane.paneId, layoutPane.focused),
            )
            if (layoutPane.focused) {
                cursor = CursorState(
                    x = (rect.x.toInt() + paneRows.cursorCol).toUShort(),
                    y = (rect.y.toInt() + paneRows.cursorRow).toUShort(),
                    shape = CursorShape.Block,
                    visible = true,
                )
            }
            PaneSurfacePane(
                paneId = layoutPane.paneId,
                rect = rect,
                innerRect = rect,
                // The simulated server does not apply `pane.scroll`, so the view is always at the last row.
                scroll = PaneSurfaceScroll(
                    offsetFromBottom = 0u,
                    maxScrollback = paneRows.rowsAbove.toUInt(),
                    viewportRows = rect.height,
                ),
                focused = layoutPane.focused,
                zoomed = layout.zoomed,
                // The title has the order of `RealHerdrSshClient`: the agent name, the pane label, the pane id.
                title = agent?.displayAgent?.takeIf { it.isNotBlank() }
                    ?: snapshot.panes.firstOrNull { it.paneId == layoutPane.paneId }?.label
                    ?: layoutPane.paneId,
                agentStatus = agent?.agentStatus ?: AgentStatus.Unknown,
            )
        }

        return PaneSurfaceFrame(
            bootId = snapshot.bootId,
            revision = snapshot.revision,
            frame = FrameData(
                width = totalCols.toUShort(),
                height = totalRows.toUShort(),
                cells = cells,
                cursor = cursor,
            ),
            panes = surfacePanes,
            splits = deriveSplitsFromLayout(layout),
        )
    }

    /**
     * Returns the layout for a snapshot that has no pane in its focused tab, for example after the close of the
     * last workspace. `buildCompositeSurfaceFrame` of `RealHerdrSshClient` makes a frame with one pane for such a
     * snapshot: the pane has the full frame, the focus, and no text. Its id is the focused pane id of the snapshot,
     * or the id of the first pane, or `w1:p1`. The simulated server gives the same frame.
     */
    private fun fallbackLayout(snapshot: ClientShellSnapshot, fullRect: SurfaceRect): PaneLayoutSnapshot =
        PaneLayoutSnapshot(
            panes = listOf(
                PaneLayoutPane(
                    paneId = snapshot.focusedPaneId ?: snapshot.panes.firstOrNull()?.paneId ?: FALLBACK_PANE_ID,
                    rect = fullRect,
                    focused = true,
                ),
            ),
        )

    /**
     * Returns the text of the pane [paneId]: its demo text, or the text of a shell when the pane has no demo text.
     * The last line is the prompt, with the text that the user typed in this pane and did not send. A pane that
     * the snapshot does not have shows no text.
     */
    private fun paneLines(state: SimulatedMachineState, paneId: String, focused: Boolean): List<StyledLine> {
        val pane = state.snapshot.panes.firstOrNull { it.paneId == paneId } ?: return emptyList()
        val agent = state.snapshot.agents.firstOrNull { it.paneId == paneId }
        val input = state.paneInputs[paneId].orEmpty()
        val extraLines = state.paneExtraLines[paneId].orEmpty().map { StyledLine(it, MAUVE_PURPLE) }

        return when (state.paneScripts[paneId]) {
            DemoScript.Claude -> buildList {
                val workspace = state.snapshot.workspaces.firstOrNull { it.workspaceId == pane.workspaceId }
                val wsTitle = workspace?.label ?: "herdr-core"
                val wsBranch = workspace?.branch ?: "main"
                add(StyledLine("╭─ Claude Code · Pane #1 (${if (focused) "Focused" else "Ready"}) ─ [$wsTitle:$wsBranch] ─╮", ACCENT_GOLD, bold = true))
                add(StyledLine("│ Host: ${state.machine.name} (simulated SSH session) · poll 11 ms │", DIM_TEXT))
                add(StyledLine("╰────────────────────────────────────────────────────────────────────╯", ACCENT_GOLD))
                add(StyledLine("", WARM_TEXT))
                add(StyledLine("● Inspecting platform/android/di/SshModule.kt", GREEN_OK))
                add(StyledLine("● Verified Kodein bindSingleton wiring for MoshUdpEngine", GREEN_OK))
                add(StyledLine("● Verified Gruvbox Dark (#1d2021) default theme & 19 Herdr palettes", GREEN_OK))
                add(StyledLine("", WARM_TEXT))
                val approvalNote = state.claudeApprovalNote
                if (approvalNote != null) {
                    add(StyledLine(approvalNote, GREEN_OK, bold = true))
                } else {
                    add(StyledLine("⚠ Permission Prompt — Pane #1 (Claude Code Blocked)", RED_ALERT, bold = true))
                    add(StyledLine("  Allow Bash: `./gradlew :app:android:assembleDebug`?", WARM_TEXT, bold = true))
                    add(StyledLine("  ❯ [1] Approve (Enter)   [2] Always allow   [3] Cancel (Esc)", ACCENT_GOLD, bold = true))
                }
                addAll(extraLines)
                add(StyledLine("", WARM_TEXT))
                add(StyledLine("Prompt > $input", ACCENT_GOLD, bold = true, predicted = input.isNotEmpty()))
            }

            DemoScript.SshSession -> buildList {
                add(StyledLine("╭─ SSH Session · Pane #2 ──────────────────────────╮", MAUVE_PURPLE, bold = true))
                add(StyledLine("$ herdr api snapshot", WARM_TEXT))
                add(StyledLine("herdr remote-api-bridge: pane.read (visible panes)", ACCENT_GOLD, bold = true))
                add(StyledLine("✓ Reconnect after a network change: ready", GREEN_OK))
                add(StyledLine("✓ Poll: snapshot + visible panes while the lease is on", GREEN_OK))
                add(StyledLine("✓ Background lease: the poll stops in the background", DIM_TEXT))
                addAll(extraLines)
                add(StyledLine("$ $input", WARM_TEXT, predicted = input.isNotEmpty()))
            }

            DemoScript.Gemini -> buildList {
                add(StyledLine("╭─ Gemini CLI · Pane #3 (Done) ────────────────────╮", GREEN_OK, bold = true))
                add(StyledLine("✓ 19 Themes registered · Default: Gruvbox Dark", WARM_TEXT))
                add(StyledLine("✓ Split-Thumb Clusters & Native Prompt Composer", WARM_TEXT))
                add(StyledLine("✓ Drag BSP dividers (24.dp) or double-tap to zoom", DIM_TEXT))
                addAll(extraLines)
                add(StyledLine("> $input", WARM_TEXT, predicted = input.isNotEmpty()))
            }

            null -> buildList {
                add(StyledLine("╭─ ${pane.label.takeIf { it.isNotBlank() } ?: paneId} ─╮", DIM_TEXT, bold = true))
                add(StyledLine("$ pwd", WARM_TEXT))
                add(StyledLine(pane.cwd.takeIf { it.isNotBlank() } ?: "/home/ian", DIM_TEXT))
                agent?.title?.let { title -> add(StyledLine("● $title", GREEN_OK)) }
                addAll(extraLines)
                add(StyledLine("$ $input", WARM_TEXT, predicted = input.isNotEmpty()))
            }
        }
    }

    /**
     * Writes the rows of [lines] that are in view into [rect] of the grid. A long line continues on the next row,
     * and the last rows stay in view. Returns the rows and the cursor of the pane. See [layoutPaneRows].
     */
    private fun writeLinesIntoRect(
        cells: MutableList<CellData>,
        gridCols: Int,
        gridRows: Int,
        rect: SurfaceRect,
        lines: List<StyledLine>,
    ): PaneRows {
        val paneRows = layoutPaneRows(
            lines = lines.map { it.toCells() },
            width = rect.width.toInt(),
            height = rect.height.toInt(),
        )
        for ((rowIdx, rowCells) in paneRows.rows.withIndex()) {
            val row = rect.y.toInt() + rowIdx
            if (row !in 0..<gridRows) continue
            for ((colIdx, cell) in rowCells.withIndex()) {
                val col = rect.x.toInt() + colIdx
                if (col !in 0..<gridCols) continue
                cells[row * gridCols + col] = cell
            }
        }
        return paneRows
    }

    private fun extractTextFromInputJson(inputJson: String): String? =
        runCatching {
            val obj = json.parseToJsonElement(inputJson).jsonObject
            obj["text"]?.jsonPrimitive?.content
        }.getOrNull()

    companion object {
        const val WORKBOX_ID: String = "workbox"
        const val GPU_RIG_ID: String = "gpu-rig"
        val DEFAULT_COLS: UShort = 120u
        val DEFAULT_ROWS: UShort = 36u

        // The limits of the frame size. They are the limits of `resizeShell` in `RealHerdrSshClient`.
        private const val MIN_COLS = 20
        private const val MAX_COLS = 300
        private const val MIN_ROWS = 8
        private const val MAX_ROWS = 150

        /** The id of the fallback pane of `RealHerdrSshClient` for a snapshot that has no pane. */
        private const val FALLBACK_PANE_ID = "w1:p1"

        private val ACCENT_GOLD = CellData.rgbColor(0xD7, 0x99, 0x21)
        private val GREEN_OK = CellData.rgbColor(0xB8, 0xBB, 0x26)
        private val RED_ALERT = CellData.rgbColor(0xFB, 0x49, 0x34)
        private val MAUVE_PURPLE = CellData.rgbColor(0xD3, 0x86, 0x9B)
        private val WARM_TEXT = CellData.rgbColor(0xEB, 0xDB, 0xB2)
        private val DIM_TEXT = CellData.rgbColor(0xA8, 0x99, 0x84)
        private val EMPTY_JSON_OBJECT = JsonObject(emptyMap())
    }
}
