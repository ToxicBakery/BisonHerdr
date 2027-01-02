package com.toxicbakery.app.bison.activity

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.activity.compose.ReportDrawn
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.tooling.preview.Preview
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.toxicbakery.app.bison.AppTheme
import com.toxicbakery.app.bison.common.App
import com.toxicbakery.app.bison.common.navigation.NotificationNavigationState
import com.toxicbakery.app.bison.common.theme.LocalSystemBarThemeStack
import com.toxicbakery.app.bison.common.theme.SystemBarThemeStack
import com.toxicbakery.app.bison.debug.DebugServer
import com.toxicbakery.app.bison.model.FeatureFlags
import com.toxicbakery.app.bison.service.BisonSessionService
import com.toxicbakery.app.bison.service.NotificationLaunchIntent
import com.toxicbakery.app.bison.ssh.LocalNetworkAccess
import com.toxicbakery.app.bison.ssh.LocalNetworkOutcome
import com.toxicbakery.app.bison.ssh.SecurityKeyHub
import com.toxicbakery.app.bison.ssh.SshRequest
import com.toxicbakery.app.bison.ssh.SshRequestManager
import com.toxicbakery.app.bison.ssh.SshStateManager
import com.toxicbakery.app.bison.ssh.hasLocalNetworkPermission
import com.toxicbakery.logging.Arbor
import com.yubico.yubikit.android.YubiKitManager
import kotlinx.coroutines.launch
import org.kodein.di.DI
import org.kodein.di.DIAware
import org.kodein.di.android.closestDI
import org.kodein.di.compose.withDI
import org.kodein.di.instance

/** A [FragmentActivity], because the `androidx.biometric` prompt needs one. */
class MainActivity : FragmentActivity(), DIAware {

    override val di: DI by closestDI()

    private val debugServer: DebugServer by instance()
    private val featureFlags: FeatureFlags by instance()
    private val localNetworkAccess: LocalNetworkAccess by instance()
    private val securityKeyHub: SecurityKeyHub by instance()
    private val sshRequestManager: SshRequestManager by instance()
    private val sshStateManager: SshStateManager by instance()
    private val startedActivityCounter: StartedActivityCounter by instance()
    private val notificationNavigationState = NotificationNavigationState()

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            log.d { "POST_NOTIFICATIONS granted: $granted" }
        }
    private var showNotificationRationale by mutableStateOf(false)
    private var shownMachineId: String? = null
    private val localNetworkRequester = LocalNetworkPermissionRequester(this) {
        lifecycleScope.launch { reconnectAfterLocalNetworkGrant(sshStateManager, sshRequestManager) }
    }

    /** The themes in the composition. The default value is dark, because the window background is dark. */
    private val systemBarThemeStack = SystemBarThemeStack(defaultIsDark = true)

    /**
     * Transparent system bars with icons for the visible theme. A dark theme gets light icons, and a light theme
     * gets dark icons. The mode of the device has no effect, because the app draws its own theme behind the bars.
     *
     * `enableEdgeToEdge` keeps the styles of its first call and applies them again after each configuration
     * change. Thus this one style reads the stack each time, and the activity has no style with a fixed value.
     * Only an `auto` style can read a value, and `enableEdgeToEdge` turns on the contrast scrim of the navigation
     * bar for an `auto` style. [applySystemBarStyle] turns the scrim off again.
     */
    private val systemBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) {
        systemBarThemeStack.isDark
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        applySystemBarStyle()
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)

        applyFakeServerIntent(intent)
        // Consume a notification launch target only on a fresh create so recreation keeps the active screen.
        if (savedInstanceState == null) {
            dispatchNotificationIntent(intent)
        }
        // A uiMode or locale change makes a new activity. Keep the rationale dialog open.
        showNotificationRationale = savedInstanceState?.getBoolean(STATE_SHOW_NOTIFICATION_RATIONALE) ?: false

        setContent {
            SystemBarStyleEffect()

            CompositionLocalProvider(LocalSystemBarThemeStack provides systemBarThemeStack) {
                withDI(di) {
                    AppTheme {
                        // No insets padding here. Each screen draws its background on the full window and then
                        // applies the window insets one time (ScreenInsets).
                        App(
                            onExitRequested = { finish() },
                            onShownMachineChanged = ::onShownMachineChanged,
                            notificationNavigationState = notificationNavigationState,
                        )
                        ReportDrawn()
                        ActivityPermissionDialogs()
                    }
                }
            }
        }

        // The app starts on the machine list, so this request comes before the first connect.
        if (savedInstanceState == null) {
            requestNotificationPermissionIfNeeded()
        }

        // Show the user authentication prompts of SSH keys and the keyboard-interactive questions of a login only
        // while this activity is started. In the background, such a login stops at once and does not wait for the
        // user. The App composable shows the keyboard-interactive questions.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                sshStateManager.hostUserAuthPrompts { prompt -> showUserAuthPrompt(prompt) }
            }
        }
        // Ask for the local network permission only while this activity is started. In the background, a connect
        // does not ask, and the machine waits for the user.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                localNetworkAccess.hostRequests { request -> askForLocalNetwork(request.hostPort, request.timedOut) }
            }
        }

        // Find FIDO2 security keys only while this activity is visible (issue #23). The hub starts each discovery
        // only while a security key call runs. The USB permission dialog pauses this activity, so the USB discovery
        // runs while the activity is started. The NFC reader mode needs a resumed activity.
        if (featureFlags.hardwareSecurityKeys) {
            val yubiKitManager = YubiKitManager(applicationContext)
            val usbDiscovery = YubiKeyUsbDiscovery(yubiKitManager = yubiKitManager, hub = securityKeyHub)
            val nfcDiscovery = YubiKeyNfcDiscovery(
                activity = this,
                yubiKitManager = yubiKitManager,
                hub = securityKeyHub,
            )
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    securityKeyHub.hostDiscovery(usbDiscovery)
                }
            }
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    securityKeyHub.hostDiscovery(nfcDiscovery)
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_SHOW_NOTIFICATION_RATIONALE, showNotificationRationale)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyFakeServerIntent(intent)
        dispatchNotificationIntent(intent)
        startSessionService()
    }

    override fun onStart() {
        super.onStart()
        // Change the count before the lease requests. A connect reads the count when it completes
        // (SshTransportManager.setSurfaceLease gives the order rule).
        startedActivityCounter.onActivityStarted()
        // The service is the only collector of the request queue, so start it before the requests.
        // The service can stop itself while this activity is stopped.
        startSessionService()
        // The user can allow the local network permission in the app settings while this activity is stopped.
        if (sshStateManager.needsUser.value.isNotEmpty() && hasLocalNetworkPermission(this)) {
            lifecycleScope.launch { reconnectAfterLocalNetworkGrant(sshStateManager, sshRequestManager) }
        }
        // Turn the surface leases on again, so that the poll reads the snapshot and the panes again.
        if (sshStateManager.connectedMachines.value.isNotEmpty()) {
            val currentShown = shownMachineId
            sshStateManager.setShownMachine(currentShown)
            lifecycleScope.launch {
                sshRequestManager.emit(SshRequest.SetShownMachine(currentShown))
                sendSurfaceLeaseRequests(active = true, startedActivityCounter, sshStateManager, sshRequestManager)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // Change the count before the lease requests. A connect reads the count when it completes
        // (SshTransportManager.setSurfaceLease gives the order rule).
        startedActivityCounter.onActivityStopped()
        // When no activity is started, turn the surface leases off, so that the poll reads no snapshot and no panes.
        // The SSH sessions stay open.
        if (sshStateManager.connectedMachines.value.isNotEmpty()) {
            lifecycleScope.launch {
                sendSurfaceLeaseRequests(active = false, startedActivityCounter, sshStateManager, sshRequestManager)
            }
        }
    }

    /** Updates the system bar icons when the visible theme or the configuration changes. */
    @Composable
    private fun SystemBarStyleEffect() {
        // The icons of the system bars follow the theme of the visible screen. The configuration is a key,
        // because `enableEdgeToEdge` applies its first styles again after each configuration change, and
        // that turns on the contrast scrim of the navigation bar again.
        val isDarkTheme = systemBarThemeStack.isDark
        val configuration = LocalConfiguration.current
        LaunchedEffect(isDarkTheme, configuration) { applySystemBarStyle() }
    }

    /** Shows the activity permission dialogs in an isolated scope so dialog toggles do not recompose [App]. */
    @Composable
    private fun ActivityPermissionDialogs() {
        if (showNotificationRationale) {
            NotificationPermissionRationale(
                onContinue = {
                    showNotificationRationale = false
                    launchNotificationPermissionRequest()
                },
                onDismiss = { showNotificationRationale = false },
            )
        }
        localNetworkRequester.openDialog?.let { LocalNetworkPermissionDialog(it) }
    }

    /**
     * Draws the app from edge to edge, and gives the icons of the system bars the color for the visible theme
     * ([systemBarStyle]). Call this function again after the visible theme changes and after a configuration
     * change.
     */
    private fun applySystemBarStyle() {
        enableEdgeToEdge(statusBarStyle = systemBarStyle, navigationBarStyle = systemBarStyle)
        // With 3-button navigation, the system draws a scrim behind a transparent navigation bar when the
        // contrast is enforced. The band then has a color that is different from the theme. The app draws its
        // own theme behind the bar and sets the icon color for it, so the scrim is not necessary.
        window.isNavigationBarContrastEnforced = false
    }

    private fun applyFakeServerIntent(intent: Intent?) {
        val enableFake = intent?.getBooleanExtra(EXTRA_FAKE_SERVER, false) == true
        if (enableFake) {
            log.d { "Enabling FakeHerdrServer via EXTRA_FAKE_SERVER" }
            debugServer.enable()
        }
    }

    /** Extracts a notification target from [intent] and posts it to [notificationNavigationState]. */
    private fun dispatchNotificationIntent(intent: Intent?) {
        val target = NotificationLaunchIntent.consumeFromIntent(intent) ?: return
        log.d {
            "Open notification source machine=${target.machineId} " +
                "workspace=${target.workspaceId} pane=${target.paneId}"
        }
        notificationNavigationState.post(target)
    }

    /**
     * Asks for `POST_NOTIFICATIONS` on API 33 and later. When the user denied the permission one
     * time, the activity first shows [NotificationPermissionRationale]. When the user denied it two
     * times, Android shows no dialog.
     */
    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) return
        if (shouldShowRequestPermissionRationale(permission)) {
            showNotificationRationale = true
        } else {
            notificationPermissionLauncher.launch(permission)
        }
    }

    /**
     * Asks for the local network permission for a connection to [hostPort]. [timedOut] is the reason of the request.
     * After a grant, the requester connects again the machines that stopped for the permission.
     */
    private suspend fun askForLocalNetwork(hostPort: String, timedOut: Boolean): LocalNetworkOutcome {
        val outcome = localNetworkRequester.flow.ask(hostPort, timedOut)
        log.d { "ACCESS_LOCAL_NETWORK for $hostPort: $outcome" }
        return outcome
    }

    private fun launchNotificationPermissionRequest() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    /** Updates the shown machine in [sshStateManager] and forwards changes to the transport service when connected. */
    private fun onShownMachineChanged(machineId: String?) {
        if (shownMachineId == machineId) return
        shownMachineId = machineId
        sshStateManager.setShownMachine(machineId)
        if (sshStateManager.connectedMachines.value.isNotEmpty()) {
            lifecycleScope.launch {
                sshRequestManager.emit(SshRequest.SetShownMachine(machineId))
            }
        }
    }

    private fun startSessionService() {
        runCatching {
            val serviceIntent = Intent(this, BisonSessionService::class.java)
            ContextCompat.startForegroundService(this, serviceIntent)
        }.onFailure { error ->
            log.w(error) { "Could not start BisonSessionService in foreground; starting standard service" }
            val _ = runCatching {
                startService(Intent(this, BisonSessionService::class.java))
            }
        }
    }

    companion object {
        const val EXTRA_FAKE_SERVER: String = "fake_server"
        private const val STATE_SHOW_NOTIFICATION_RATIONALE: String = "show_notification_rationale"

        private val log = Arbor.tag("MainActivity")
    }
}

@Preview
@Composable
fun AppAndroidPreview() {
    App()
}
