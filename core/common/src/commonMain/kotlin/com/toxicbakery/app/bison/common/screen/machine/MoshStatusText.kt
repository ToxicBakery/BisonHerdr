package com.toxicbakery.app.bison.common.screen.machine

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.resources.Res
import com.toxicbakery.app.bison.resources.mosh_control_lane_needs_login
import com.toxicbakery.app.bison.resources.mosh_control_lane_offline
import com.toxicbakery.app.bison.resources.mosh_control_lane_offline_cause
import com.toxicbakery.app.bison.resources.mosh_pane_mark_failed
import com.toxicbakery.app.bison.resources.mosh_pane_mark_failed_reason
import com.toxicbakery.app.bison.resources.mosh_pane_mark_in_use_elsewhere
import com.toxicbakery.app.bison.resources.mosh_pane_mark_not_confirmed
import com.toxicbakery.app.bison.resources.mosh_pane_mark_not_confirmed_one
import com.toxicbakery.app.bison.resources.mosh_pane_mark_not_confirmed_some
import com.toxicbakery.app.bison.resources.mosh_pane_mark_over_limit
import com.toxicbakery.app.bison.resources.mosh_pane_mark_udp_blocked
import com.toxicbakery.app.bison.resources.mosh_pane_size_lock
import com.toxicbakery.app.bison.resources.mosh_paste_did_not_arrive
import com.toxicbakery.app.bison.resources.mosh_paste_too_large
import com.toxicbakery.app.bison.resources.mosh_prompt_not_sent
import com.toxicbakery.app.bison.ssh.MoshControlLaneState
import com.toxicbakery.app.bison.ssh.MoshMachineState
import com.toxicbakery.app.bison.ssh.MoshPaneState
import com.toxicbakery.app.bison.ssh.MoshPaneStatusMark
import com.toxicbakery.app.bison.ssh.MoshSessionEngine
import com.toxicbakery.app.bison.ssh.TransportFeedback
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * The display form of the SSH control lane mark of a Mosh machine.
 */
@Immutable
sealed interface MoshControlLaneDisplay {
    /** The SSH control lane is offline with no failure text. */
    data object Offline : MoshControlLaneDisplay

    /** The SSH control lane is offline and has [cause]. */
    data class OfflineWithCause(val cause: String) : MoshControlLaneDisplay

    /** The SSH control lane needs an interactive login or key unlock. */
    data object NeedsLogin : MoshControlLaneDisplay
}

/**
 * The display form of one Mosh pane mark.
 */
@Immutable
sealed interface MoshPaneMarkDisplay {
    /** A live Mosh session locks the pane size on Herdr. */
    data object SizeLock : MoshPaneMarkDisplay

    /** Another attach client holds the pane. */
    data object InUseElsewhere : MoshPaneMarkDisplay

    /** The machine reached its Mosh session limit. */
    data object OverLimit : MoshPaneMarkDisplay

    /** UDP replies stopped; [reason] gives the cause when available. */
    data class UdpBlocked(val reason: String?) : MoshPaneMarkDisplay

    /** Mosh attach or restart failed; [reason] gives the cause when available. */
    data class Failed(val reason: String?) : MoshPaneMarkDisplay

    /** The server did not confirm [count] keys before a session stop or switch. */
    data class NotConfirmed(val count: Int) : MoshPaneMarkDisplay
}

/**
 * Immutable summary of Mosh status values shown in the top HUD and pane header.
 */
@Immutable
data class MoshHudStatus(
    val controlLane: MoshControlLaneDisplay? = null,
    val staleReplySeconds: Long? = null,
    val focusedPaneMarks: List<MoshPaneMarkDisplay> = emptyList(),
    val paneMarks: Map<String, MoshPaneStatusMark> = emptyMap(),
    val fallbackReason: String? = null,
    val canRefreshFocusedPane: Boolean = false,
) {
    /** True when the HUD has a Mosh control lane mark, contact age, pane mark, or fallback reason to show. */
    val hasBannerContent: Boolean
        get() = controlLane != null ||
            staleReplySeconds != null ||
            focusedPaneMarks.isNotEmpty() ||
            fallbackReason != null

    /** True when the SSH control lane is not open, so polled agent status can be old. */
    val isControlLaneOffline: Boolean
        get() = controlLane != null
}

/**
 * Returns the [MoshControlLaneDisplay] for [state], or null when the control lane is open or stopped.
 */
fun moshControlLaneDisplay(state: MoshMachineState?): MoshControlLaneDisplay? {
    if (state == null) return null
    return when (state.controlLane) {
        MoshControlLaneState.Open,
        MoshControlLaneState.Stopped,
        -> null

        MoshControlLaneState.NeedsLogin -> MoshControlLaneDisplay.NeedsLogin

        MoshControlLaneState.Offline -> {
            val cause = state.controlLaneCause?.trim()?.takeIf { it.isNotEmpty() }
            if (cause != null) {
                MoshControlLaneDisplay.OfflineWithCause(cause)
            } else {
                MoshControlLaneDisplay.Offline
            }
        }
    }
}

/**
 * Returns the ordered [MoshPaneMarkDisplay] list for [paneState].
 *
 * A pane with a primary mark such as [MoshPaneStatusMark.UdpBlocked] and a positive [MoshPaneState.unconfirmedCount]
 * returns both the primary mark and [MoshPaneMarkDisplay.NotConfirmed].
 */
fun moshPaneMarkDisplays(paneState: MoshPaneState?): List<MoshPaneMarkDisplay> {
    if (paneState == null) return emptyList()
    val reason = paneState.reason?.trim()?.takeIf { it.isNotEmpty() }
    val primary = when (paneState.mark) {
        MoshPaneStatusMark.Mosh -> MoshPaneMarkDisplay.SizeLock
        MoshPaneStatusMark.InUseElsewhere -> MoshPaneMarkDisplay.InUseElsewhere
        MoshPaneStatusMark.OverLimit -> MoshPaneMarkDisplay.OverLimit
        MoshPaneStatusMark.UdpBlocked -> MoshPaneMarkDisplay.UdpBlocked(reason)
        MoshPaneStatusMark.Failed -> MoshPaneMarkDisplay.Failed(reason)
        MoshPaneStatusMark.NotConfirmed -> MoshPaneMarkDisplay.NotConfirmed(paneState.unconfirmedCount)
    }
    return if (paneState.mark != MoshPaneStatusMark.NotConfirmed && paneState.unconfirmedCount > 0) {
        listOf(primary, MoshPaneMarkDisplay.NotConfirmed(paneState.unconfirmedCount))
    } else {
        listOf(primary)
    }
}

/**
 * Returns the machine-level Mosh fallback reason to show in the terminal banner, or null when no fallback reason
 * applies or when [focusedPaneState] already shows the same text.
 *
 * The flag-off placeholder messages [MoshSessionEngine.MOSH_SERVER_FOUND] and [MoshSessionEngine.NOT_AVAILABLE] stay
 * off the terminal banner so SSH sessions keep a clean viewport.
 */
fun moshFallbackReasonForBanner(
    backbone: ActiveBackbone?,
    focusedPaneState: MoshPaneState?,
): String? {
    val ssh = backbone as? ActiveBackbone.SshEndpoint ?: return null
    val reason = ssh.fallbackReason?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (reason == MoshSessionEngine.MOSH_SERVER_FOUND || reason == MoshSessionEngine.NOT_AVAILABLE) {
        return null
    }
    if (focusedPaneState?.reason?.trim() == reason) {
        return null
    }
    return reason
}

/**
 * Builds the [MoshHudStatus] for the top HUD and pane header from [backbone], [moshState], [focusedPaneId], and
 * [staleReplySeconds].
 */
fun moshHudStatus(
    backbone: ActiveBackbone?,
    moshState: MoshMachineState?,
    focusedPaneId: String?,
    staleReplySeconds: Long?,
): MoshHudStatus {
    val focusedPaneState = focusedPaneId?.let { moshState?.paneStates?.get(it) }
    val paneMarks = moshState?.paneStates?.mapValues { (_, state) -> state.mark }.orEmpty()
    val canRefresh = focusedPaneState?.mark == MoshPaneStatusMark.Mosh ||
        (focusedPaneState == null && backbone is ActiveBackbone.MoshUdp)
    return MoshHudStatus(
        controlLane = moshControlLaneDisplay(moshState),
        staleReplySeconds = staleReplySeconds,
        focusedPaneMarks = moshPaneMarkDisplays(focusedPaneState),
        paneMarks = paneMarks,
        fallbackReason = moshFallbackReasonForBanner(backbone, focusedPaneState),
        canRefreshFocusedPane = canRefresh,
    )
}

/** Returns the localized text of [display]. */
@Composable
fun moshControlLaneText(display: MoshControlLaneDisplay): String = when (display) {
    MoshControlLaneDisplay.Offline -> stringResource(Res.string.mosh_control_lane_offline)
    is MoshControlLaneDisplay.OfflineWithCause ->
        stringResource(Res.string.mosh_control_lane_offline_cause, display.cause)

    MoshControlLaneDisplay.NeedsLogin -> stringResource(Res.string.mosh_control_lane_needs_login)
}

/** Returns the localized text of [display]. */
@Composable
fun moshPaneMarkText(display: MoshPaneMarkDisplay): String = when (display) {
    MoshPaneMarkDisplay.SizeLock -> stringResource(Res.string.mosh_pane_size_lock)
    MoshPaneMarkDisplay.InUseElsewhere -> stringResource(Res.string.mosh_pane_mark_in_use_elsewhere)
    MoshPaneMarkDisplay.OverLimit -> stringResource(Res.string.mosh_pane_mark_over_limit)
    is MoshPaneMarkDisplay.UdpBlocked -> display.reason ?: stringResource(Res.string.mosh_pane_mark_udp_blocked)
    is MoshPaneMarkDisplay.Failed -> if (display.reason != null) {
        stringResource(Res.string.mosh_pane_mark_failed_reason, display.reason)
    } else {
        stringResource(Res.string.mosh_pane_mark_failed)
    }

    is MoshPaneMarkDisplay.NotConfirmed -> when {
        display.count == 1 -> stringResource(Res.string.mosh_pane_mark_not_confirmed_one)
        display.count > 1 -> stringResource(Res.string.mosh_pane_mark_not_confirmed, display.count)
        else -> stringResource(Res.string.mosh_pane_mark_not_confirmed_some)
    }
}

/** Returns the localized string resource for a [TransportFeedback] event (decision 5, R7, R9). */
fun transportFeedbackResource(feedback: TransportFeedback): StringResource = when (feedback) {
    is TransportFeedback.PasteTooLarge -> Res.string.mosh_paste_too_large
    is TransportFeedback.PasteDidNotArrive -> Res.string.mosh_paste_did_not_arrive
    is TransportFeedback.PromptNotSent -> Res.string.mosh_prompt_not_sent
}
