package com.toxicbakery.app.bison.common.screen

import com.toxicbakery.app.bison.common.screen.machine.BackboneLatencyDisplay
import com.toxicbakery.app.bison.common.screen.machine.MOSH_STALE_REPLY_THRESHOLD_SECONDS
import com.toxicbakery.app.bison.common.screen.machine.MoshControlLaneDisplay
import com.toxicbakery.app.bison.common.screen.machine.MoshPaneMarkDisplay
import com.toxicbakery.app.bison.common.screen.machine.backboneLatencyDisplay
import com.toxicbakery.app.bison.common.screen.machine.moshControlLaneDisplay
import com.toxicbakery.app.bison.common.screen.machine.moshFallbackReasonForBanner
import com.toxicbakery.app.bison.common.screen.machine.moshHudStatus
import com.toxicbakery.app.bison.common.screen.machine.moshPaneMarkDisplays
import com.toxicbakery.app.bison.common.screen.machine.staleReplyAgeSeconds
import com.toxicbakery.app.bison.model.ActiveBackbone
import com.toxicbakery.app.bison.ssh.MoshControlLaneState
import com.toxicbakery.app.bison.ssh.MoshMachineState
import com.toxicbakery.app.bison.ssh.MoshPaneState
import com.toxicbakery.app.bison.ssh.MoshPaneStatusMark
import com.toxicbakery.app.bison.ssh.MoshSessionEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** Tests the pure text classification functions for Mosh latency, contact age, and status marks. */
class BackboneLatencyTextTest {

    @Test
    fun backboneLatencyDisplayDistinguishesMoshRttFromSshPoll() {
        assertEquals(
            BackboneLatencyDisplay.MoshRttMs(24),
            backboneLatencyDisplay(ActiveBackbone.MoshUdp(udpPort = 60001, rttMs = 24)),
        )
        assertEquals(
            BackboneLatencyDisplay.MoshRttUnmeasured,
            backboneLatencyDisplay(
                ActiveBackbone.MoshUdp(udpPort = 60001, rttMs = ActiveBackbone.UNMEASURED_RTT_MS),
            ),
        )
        assertEquals(
            BackboneLatencyDisplay.SshPollMs(18),
            backboneLatencyDisplay(ActiveBackbone.SshEndpoint(rttMs = 18)),
        )
        assertEquals(
            BackboneLatencyDisplay.SshPollUnmeasured,
            backboneLatencyDisplay(ActiveBackbone.SshEndpoint(rttMs = ActiveBackbone.UNMEASURED_RTT_MS)),
        )
    }

    @Test
    fun staleReplyAgeSecondsAppliesFiveSecondThresholdAndParkRule() {
        assertNull(staleReplyAgeSeconds(lastReplyAge = null, isParked = false))
        assertNull(staleReplyAgeSeconds(lastReplyAge = 0.seconds, isParked = false))
        assertNull(staleReplyAgeSeconds(lastReplyAge = 4_999.milliseconds, isParked = false))
        assertEquals(
            MOSH_STALE_REPLY_THRESHOLD_SECONDS,
            staleReplyAgeSeconds(lastReplyAge = 5.seconds, isParked = false),
        )
        assertEquals(12L, staleReplyAgeSeconds(lastReplyAge = 12_800.milliseconds, isParked = false))
        // Parked sessions never show a stale reply age.
        assertNull(staleReplyAgeSeconds(lastReplyAge = 30.seconds, isParked = true))
    }

    @Test
    fun staleReplyAgeSecondsReadsElapsedTimeFromTimeMark() {
        val timeSource = TestTimeSource()
        val mark = timeSource.markNow()

        assertNull(staleReplyAgeSeconds(lastReplyMark = mark, isParked = false))

        timeSource += 4.seconds
        assertNull(staleReplyAgeSeconds(lastReplyMark = mark, isParked = false))

        timeSource += 1.seconds
        assertEquals(5L, staleReplyAgeSeconds(lastReplyMark = mark, isParked = false))

        timeSource += 6.seconds
        assertEquals(11L, staleReplyAgeSeconds(lastReplyMark = mark, isParked = false))
        assertNull(staleReplyAgeSeconds(lastReplyMark = mark, isParked = true))
    }

    @Test
    fun moshControlLaneDisplayMapsEachControlLaneState() {
        assertNull(moshControlLaneDisplay(null))
        assertNull(moshControlLaneDisplay(MoshMachineState(controlLane = MoshControlLaneState.Open)))
        assertNull(moshControlLaneDisplay(MoshMachineState(controlLane = MoshControlLaneState.Stopped)))

        assertEquals(
            MoshControlLaneDisplay.Offline,
            moshControlLaneDisplay(MoshMachineState(controlLane = MoshControlLaneState.Offline)),
        )
        assertEquals(
            MoshControlLaneDisplay.Offline,
            moshControlLaneDisplay(
                MoshMachineState(controlLane = MoshControlLaneState.Offline, controlLaneCause = "   "),
            ),
        )
        assertEquals(
            MoshControlLaneDisplay.OfflineWithCause("Connection reset"),
            moshControlLaneDisplay(
                MoshMachineState(controlLane = MoshControlLaneState.Offline, controlLaneCause = " Connection reset "),
            ),
        )
        assertEquals(
            MoshControlLaneDisplay.NeedsLogin,
            moshControlLaneDisplay(MoshMachineState(controlLane = MoshControlLaneState.NeedsLogin)),
        )
    }

    @Test
    fun moshPaneMarkDisplaysMapsPrimaryAndCombinedUnconfirmedMarks() {
        assertEquals(emptyList(), moshPaneMarkDisplays(null))
        assertEquals(
            listOf(MoshPaneMarkDisplay.SizeLock),
            moshPaneMarkDisplays(MoshPaneState(MoshPaneStatusMark.Mosh)),
        )
        assertEquals(
            listOf(MoshPaneMarkDisplay.InUseElsewhere),
            moshPaneMarkDisplays(MoshPaneState(MoshPaneStatusMark.InUseElsewhere)),
        )
        assertEquals(
            listOf(MoshPaneMarkDisplay.OverLimit),
            moshPaneMarkDisplays(MoshPaneState(MoshPaneStatusMark.OverLimit)),
        )
        assertEquals(
            listOf(MoshPaneMarkDisplay.UdpBlocked(null)),
            moshPaneMarkDisplays(MoshPaneState(MoshPaneStatusMark.UdpBlocked)),
        )
        assertEquals(
            listOf(
                MoshPaneMarkDisplay.UdpBlocked("No UDP reply after the network change"),
                MoshPaneMarkDisplay.NotConfirmed(3),
            ),
            moshPaneMarkDisplays(
                MoshPaneState(
                    mark = MoshPaneStatusMark.UdpBlocked,
                    unconfirmedCount = 3,
                    reason = "No UDP reply after the network change",
                ),
            ),
        )
        assertEquals(
            listOf(MoshPaneMarkDisplay.Failed("attach exited")),
            moshPaneMarkDisplays(MoshPaneState(MoshPaneStatusMark.Failed, reason = "attach exited")),
        )
        assertEquals(
            listOf(MoshPaneMarkDisplay.NotConfirmed(2)),
            moshPaneMarkDisplays(MoshPaneState(MoshPaneStatusMark.NotConfirmed, unconfirmedCount = 2)),
        )
    }

    @Test
    fun moshFallbackReasonForBannerFiltersFlagOffPlaceholdersAndDuplicates() {
        assertNull(
            moshFallbackReasonForBanner(
                backbone = ActiveBackbone.MoshUdp(udpPort = 60001, rttMs = 15),
                focusedPaneState = null,
            ),
        )
        assertNull(
            moshFallbackReasonForBanner(
                backbone = ActiveBackbone.SshEndpoint(rttMs = 12, fallbackReason = MoshSessionEngine.MOSH_SERVER_FOUND),
                focusedPaneState = null,
            ),
        )
        assertNull(
            moshFallbackReasonForBanner(
                backbone = ActiveBackbone.SshEndpoint(rttMs = 12, fallbackReason = MoshSessionEngine.NOT_AVAILABLE),
                focusedPaneState = null,
            ),
        )
        val udpReason = "No UDP reply after the network change"
        assertEquals(
            udpReason,
            moshFallbackReasonForBanner(
                backbone = ActiveBackbone.SshEndpoint(rttMs = 12, fallbackReason = udpReason),
                focusedPaneState = null,
            ),
        )
        // Do not duplicate the exact reason already shown on the focused pane mark.
        assertNull(
            moshFallbackReasonForBanner(
                backbone = ActiveBackbone.SshEndpoint(rttMs = 12, fallbackReason = udpReason),
                focusedPaneState = MoshPaneState(MoshPaneStatusMark.UdpBlocked, reason = udpReason),
            ),
        )
    }

    @Test
    fun moshHudStatusComputesRefreshAvailabilityAndBannerVisibility() {
        val sshStatus = moshHudStatus(
            backbone = ActiveBackbone.SshEndpoint(rttMs = 10),
            moshState = null,
            focusedPaneId = "w1:p1",
            staleReplySeconds = null,
        )
        assertFalse(sshStatus.hasBannerContent)
        assertFalse(sshStatus.canRefreshFocusedPane)
        assertFalse(sshStatus.isControlLaneOffline)

        val moshState = MoshMachineState(
            controlLane = MoshControlLaneState.Offline,
            paneStates = mapOf(
                "w1:p1" to MoshPaneState(MoshPaneStatusMark.Mosh),
                "w1:p2" to MoshPaneState(MoshPaneStatusMark.InUseElsewhere),
            ),
        )
        val focusedMoshPane = moshHudStatus(
            backbone = ActiveBackbone.MoshUdp(udpPort = 60001, rttMs = 20),
            moshState = moshState,
            focusedPaneId = "w1:p1",
            staleReplySeconds = 7L,
        )
        assertTrue(focusedMoshPane.hasBannerContent)
        assertTrue(focusedMoshPane.canRefreshFocusedPane)
        assertTrue(focusedMoshPane.isControlLaneOffline)
        assertEquals(7L, focusedMoshPane.staleReplySeconds)
        assertEquals(listOf(MoshPaneMarkDisplay.SizeLock), focusedMoshPane.focusedPaneMarks)

        val focusedFallbackPane = moshHudStatus(
            backbone = ActiveBackbone.MoshUdp(udpPort = 60001, rttMs = 20),
            moshState = moshState,
            focusedPaneId = "w1:p2",
            staleReplySeconds = null,
        )
        assertTrue(focusedFallbackPane.hasBannerContent)
        assertFalse(focusedFallbackPane.canRefreshFocusedPane)
        assertEquals(listOf(MoshPaneMarkDisplay.InUseElsewhere), focusedFallbackPane.focusedPaneMarks)
    }
}
