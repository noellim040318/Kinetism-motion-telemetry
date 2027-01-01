package com.kinetism.app.recording

import com.kinetism.app.ui.session.SensorAvailability
import com.kinetism.app.ui.session.UNKNOWN
import com.kinetism.app.ui.session.arrivalText
import com.kinetism.app.ui.session.countText
import com.kinetism.app.ui.session.fileCheckText
import com.kinetism.app.ui.session.oneSensorText
import com.kinetism.app.ui.session.percentText
import com.kinetism.app.ui.session.rateText
import com.kinetism.app.ui.session.secondsText
import com.kinetism.app.ui.session.sensorsNow
import com.kinetism.domain.math.Quat
import com.kinetism.domain.sensor.LinkState
import com.kinetism.domain.sensor.SensorFrame
import com.kinetism.domain.sensor.SensorLink
import com.kinetism.domain.sensor.Source
import com.kinetism.sensor.recording.RecordingOutcome
import com.kinetism.sensor.recording.RecordingState
import com.kinetism.sensor.recording.RecordingStats
import com.kinetism.sensor.recording.VerificationProblemKind
import com.kinetism.sensor.recording.liveQuality
import org.junit.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The panel's words and the link facts behind them. SYNTHETIC frames on a clock of the test's. */
class RecordingTextTest {
    private var nanos = 0L
    private val link = SensorLink { nanos }

    private fun now() = sensorsNow(link.source(), Source.BLUETOOTH, link.state(), link.stats(), link.lastFrameAgeNanos())

    private fun push(forearm: Quat?) = link.push(Source.BLUETOOTH, SensorFrame(Quat.IDENTITY, forearm))

    @Test
    fun eachSensorShowsWhatItIsDoingNow() {
        fun both(expected: SensorAvailability) = assertEquals(expected to expected, now().let { it.upper to it.forearm })
        both(SensorAvailability.DISCONNECTED)
        link.reset(Source.BLUETOOTH, LinkState.Scanning)
        both(SensorAvailability.DISCONNECTED)
        link.reset(Source.BLUETOOTH, LinkState.Streaming("Physio_A"))
        both(SensorAvailability.WAITING)

        push(null)
        assertEquals(SensorAvailability.REPORTING, now().upper)
        assertEquals(SensorAvailability.NOT_REPORTING, now().forearm)
        push(Quat.IDENTITY)
        both(SensorAvailability.REPORTING)

        nanos += 2_000_000_000
        both(SensorAvailability.STALE)
        link.setState(Source.BLUETOOTH, LinkState.NoData("Physio_A"))
        both(SensorAvailability.STALE)
        link.setState(Source.BLUETOOTH, LinkState.Reconnecting("lost"))
        both(SensorAvailability.DISCONNECTED)

        link.reset(Source.BLUETOOTH, LinkState.Streaming("Physio_A"))
        assertNull(link.lastFrameAgeNanos(), "a new source starts without a frame")
    }

    @Test
    fun unknownValuesAreNeverZeroAndAShareIsNeverRoundedUpToAll() {
        assertEquals(listOf(UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN), listOf(percentText(null), rateText(null), secondsText(null), countText(null)))
        assertEquals("99.9 %", percentText(99.999))
        assertEquals("100.0 %", percentText(100.0))
        assertEquals("0.0 %", percentText(0.0))
        val empty = checkNotNull(RecordingStats().liveQuality())
        assertNull(empty.pairedCoveragePercent)
        assertNull(empty.receivedNotificationHz)
    }

    @Test
    fun liveSharesUseTheRecordingsDenominators() {
        val quality = checkNotNull(
            RecordingStats(received = 750, decoded = 750, upperReadings = 750, forearmReadings = 150, bothSensorFrames = 150, durationNanos = 15_000_000_000).liveQuality(),
        )
        assertEquals(20.0, quality.pairedCoveragePercent)
        assertEquals(100.0, quality.upperArmAvailabilityPercent)
        assertEquals(50.0, quality.receivedNotificationHz)
        // Counters read between two updates are shown as unknown, not as a wrong share.
        assertNull(RecordingStats(received = 1, decoded = 1, upperReadings = 2).liveQuality())
    }

    @Test
    fun onlyAVerifiedCompletedRecordingReadsAsSaved() {
        val id = UUID.randomUUID()
        val completed = RecordingOutcome(id, RecordingState.COMPLETED, null, null)
        val failed = completed.copy(state = RecordingState.FAILED)
        assertEquals("Checking the files…", fileCheckText(completed, null))
        assertEquals("Files saved on this phone and verified.", fileCheckText(completed, FileCheck(id, found = true, verified = true)))
        assertEquals("Partial files kept and verified. The recording is not complete.", fileCheckText(failed, FileCheck(id, found = true, verified = true)))
        assertEquals("No files were found for this recording.", fileCheckText(completed, FileCheck(id, found = false, verified = false)))
        val problem = VerificationProblemKind.entries.first()
        assertEquals("Files kept, not verified: ${problem.name}", fileCheckText(completed, FileCheck(id, found = true, verified = false, problems = listOf(problem))))
    }

    @Test
    fun aVeryLowRateDoesNotReadAsNone() {
        assertEquals("<0.1 Hz", rateText(0.01))
        assertEquals("<0.1 Hz", rateText(0.099))
        assertEquals("0.1 Hz", rateText(0.1))
        assertEquals("0.0 Hz", rateText(0.0))
    }

    @Test
    fun askingForTheFrameAgeLeavesTheTrackersFramesAlone() {
        link.reset(Source.BLUETOOTH, LinkState.Streaming("Physio_A"))
        push(null)
        nanos += 10_000_000
        push(Quat.IDENTITY)
        val stats = link.stats()
        repeat(3) { assertEquals(0L, link.lastFrameAgeNanos()) }
        assertEquals(stats, link.stats())
        assertEquals(listOf(null, Quat.IDENTITY), link.drain().map { it.frame.forearm })
        // Draining takes the frames, not the fact that they arrived.
        assertEquals(0L, link.lastFrameAgeNanos())
    }

    @Test
    fun timeSinceAnArrivalDistinguishesDisconnectedNoneYetActiveAndSilent() {
        val streaming = LinkState.Streaming("Physio_A")
        fun text(
            age: Long?,
            source: Source = Source.BLUETOOTH,
            state: LinkState = streaming,
        ) = arrivalText(source, Source.BLUETOOTH, state, age)
        assertEquals("None yet", text(null))
        assertEquals("0.2 s ago", text(200_000_000L))
        assertEquals("Silent for 12.0 s", text(12_000_000_000L))
        assertEquals("Silent for 4.0 s", text(4_000_000_000L, state = LinkState.NoData("Physio_A")))
        assertEquals("Disconnected", text(200_000_000L, state = LinkState.Reconnecting("lost")))
        assertEquals("Disconnected", text(200_000_000L, source = Source.NONE))
    }

    @Test
    fun theOneSensorWarningSaysTheElbowCannotBeMeasured() {
        val noForearm = oneSensorText(upperReports = true)
        assertTrue(noForearm.startsWith("Forearm measurement unavailable, so elbow movement cannot be measured."))
        assertTrue("upper-arm readings" in noForearm)
        assertTrue("diagnos" !in noForearm)
        assertTrue(oneSensorText(upperReports = false).startsWith("Upper-arm measurement unavailable"))
    }
}
