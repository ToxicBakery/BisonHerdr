package com.toxicbakery.app.bison.common.screen.machine

import androidx.compose.runtime.Composable
import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.resources.Res
import com.toxicbakery.app.bison.resources.transport_last_reply_seconds
import com.toxicbakery.app.bison.resources.transport_poll_time_ms
import com.toxicbakery.app.bison.resources.transport_poll_time_unmeasured
import com.toxicbakery.app.bison.resources.transport_rtt_time_ms
import com.toxicbakery.app.bison.resources.transport_rtt_time_unmeasured
import kotlin.time.Duration
import kotlin.time.TimeMark
import org.jetbrains.compose.resources.stringResource

/**
 * The minimum elapsed silence in seconds before the UI shows the last reply age for an active Mosh session.
 */
const val MOSH_STALE_REPLY_THRESHOLD_SECONDS: Long = 5L

/**
 * The display form of the latency value of an [ActiveBackbone].
 */
sealed interface BackboneLatencyDisplay {
    /** A measured Mosh round trip time in milliseconds. */
    data class MoshRttMs(val rttMs: Int) : BackboneLatencyDisplay

    /** A Mosh backbone with no measured round trip time yet. */
    data object MoshRttUnmeasured : BackboneLatencyDisplay

    /** A measured SSH poll time in milliseconds. */
    data class SshPollMs(val pollMs: Int) : BackboneLatencyDisplay

    /** An SSH backbone with no measured poll time yet. */
    data object SshPollUnmeasured : BackboneLatencyDisplay
}

/**
 * Returns the [BackboneLatencyDisplay] for [backbone].
 *
 * [ActiveBackbone.MoshUdp] shows round trip time. [ActiveBackbone.SshEndpoint] shows poll time, because the SSH
 * measurement includes the run time of Herdr commands on the host.
 */
fun backboneLatencyDisplay(backbone: ActiveBackbone): BackboneLatencyDisplay = when (backbone) {
    is ActiveBackbone.MoshUdp -> if (backbone.rttMs == ActiveBackbone.UNMEASURED_RTT_MS) {
        BackboneLatencyDisplay.MoshRttUnmeasured
    } else {
        BackboneLatencyDisplay.MoshRttMs(backbone.rttMs)
    }

    is ActiveBackbone.SshEndpoint -> if (backbone.rttMs == ActiveBackbone.UNMEASURED_RTT_MS) {
        BackboneLatencyDisplay.SshPollUnmeasured
    } else {
        BackboneLatencyDisplay.SshPollMs(backbone.rttMs)
    }
}

/**
 * Returns the elapsed whole seconds of [lastReplyAge] when the session is not [isParked] and [lastReplyAge] is at
 * least [MOSH_STALE_REPLY_THRESHOLD_SECONDS]. Returns null in all other cases.
 */
fun staleReplyAgeSeconds(lastReplyAge: Duration?, isParked: Boolean): Long? {
    if (isParked || lastReplyAge == null) return null
    val seconds = lastReplyAge.inWholeSeconds
    return seconds.takeIf { it >= MOSH_STALE_REPLY_THRESHOLD_SECONDS }
}

/**
 * Returns the elapsed whole seconds since [lastReplyMark] when the session is not [isParked] and at least
 * [MOSH_STALE_REPLY_THRESHOLD_SECONDS] passed. Returns null in all other cases.
 */
fun staleReplyAgeSeconds(lastReplyMark: TimeMark?, isParked: Boolean): Long? =
    staleReplyAgeSeconds(lastReplyMark?.elapsedNow(), isParked)

/**
 * Returns the latency text of [backbone]: "RTT n ms" for [ActiveBackbone.MoshUdp] and "poll n ms" for
 * [ActiveBackbone.SshEndpoint]. Before the first measurement, the text shows no number.
 */
@Composable
fun backboneLatencyText(backbone: ActiveBackbone): String = when (val display = backboneLatencyDisplay(backbone)) {
    is BackboneLatencyDisplay.MoshRttMs -> stringResource(Res.string.transport_rtt_time_ms, display.rttMs)
    BackboneLatencyDisplay.MoshRttUnmeasured -> stringResource(Res.string.transport_rtt_time_unmeasured)
    is BackboneLatencyDisplay.SshPollMs -> stringResource(Res.string.transport_poll_time_ms, display.pollMs)
    BackboneLatencyDisplay.SshPollUnmeasured -> stringResource(Res.string.transport_poll_time_unmeasured)
}

/**
 * Returns the contact text ("Last reply n s ago") for [elapsedSeconds].
 */
@Composable
fun lastReplyText(elapsedSeconds: Long): String =
    stringResource(Res.string.transport_last_reply_seconds, elapsedSeconds)
