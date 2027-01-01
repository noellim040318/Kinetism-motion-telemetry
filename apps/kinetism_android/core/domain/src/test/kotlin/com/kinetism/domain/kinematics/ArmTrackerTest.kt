package com.kinetism.domain.kinematics

import com.kinetism.domain.clinical.Side
import com.kinetism.domain.math.dist
import com.kinetism.domain.sensor.SensorFrame
import com.kinetism.domain.sensor.TimedFrame
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of the `tracker.rs` unit tests. The desktop tests read `Instant::now()`; here the tracker
 * gets a fake monotonic clock that stands still, so "5 s ago" or "400 ms later" is exact.
 */
class ArmTrackerTest {
    private val nowNanos = 1_000_000_000_000L

    private fun newTracker(side: Side): ArmTracker = ArmTracker(side) { nowNanos }

    private fun frame(
        sim: SimArm,
        forearm: Boolean,
    ): SensorFrame {
        val (upper, fore) = sim.quats()
        return SensorFrame(upper = upper, forearm = if (forearm) fore else null)
    }

    private fun frames(
        sim: SimArm,
        n: Int,
        forearm: Boolean,
    ): List<TimedFrame> = List(n) { TimedFrame(frame(sim, forearm), nowNanos) }

    private fun forearmOnlyFrames(
        sim: SimArm,
        n: Int,
    ): List<TimedFrame> {
        val (_, fore) = sim.quats()
        return List(n) { TimedFrame(SensorFrame(upper = null, forearm = fore), nowNanos) }
    }

    /** Rest pose then forward pose, driven the way the Measure screen buttons do. */
    private fun calibrate(
        tracker: ArmTracker,
        sim: SimArm,
        forearm: Boolean,
    ) {
        sim.elevationDeg = 0.0
        sim.planeDeg = 0.0
        sim.elbowDeg = 0.0
        tracker.startRestCapture()
        tracker.feed(frames(sim, SAMPLES_PER_POSE, forearm))
        assertEquals(CalStep.FORWARD, tracker.step, "rest pose captured")
        sim.elevationDeg = 60.0
        sim.planeDeg = 90.0
        tracker.startForwardCapture()
        tracker.feed(frames(sim, SAMPLES_PER_POSE, forearm))
        assertTrue(tracker.isCalibrated(), "forward pose completes calibration: ${tracker.message}")
    }

    @Test
    fun calibrationRestartsOnMovementThenTracksPosePeaksAndHistory() {
        val sim = SimArm(Side.RIGHT)
        val tracker = newTracker(Side.RIGHT)
        assertFalse(tracker.isCalibrated(), "a new tracker needs calibration")
        tracker.startRestCapture()
        assertEquals(CalStep.CAPTURING_REST, tracker.step)
        tracker.feed(frames(sim, 5, true))
        sim.elevationDeg = 25.0
        tracker.feed(frames(sim, 1, true))
        assertTrue(tracker.movingWarning, "moving during capture warns")
        assertTrue(tracker.progress() < 0.1f, "capture restarts after movement")
        assertEquals(CalStep.CAPTURING_REST, tracker.step, "still capturing")

        sim.elevationDeg = 0.0
        tracker.feed(frames(sim, SAMPLES_PER_POSE, true))
        assertEquals(CalStep.FORWARD, tracker.step, "a still rest pose is captured")
        assertFalse(tracker.movingWarning, "warning clears once a pose is captured")

        sim.elevationDeg = 60.0
        sim.planeDeg = 90.0
        tracker.startForwardCapture()
        tracker.feed(frames(sim, SAMPLES_PER_POSE, true))
        assertTrue(tracker.isCalibrated(), "forward pose completes calibration")
        assertNull(tracker.message, "no hint after a good calibration")

        // The first pose after calibration seeds the smoother; later poses are smoothed.
        val before = assertNotNull(tracker.hand, "hand position after calibration")
        sim.elevationDeg = 90.0
        sim.planeDeg = 0.0
        tracker.feed(frames(sim, 1, true))
        val pose = assertNotNull(tracker.pose, "live pose after calibration")
        assertTrue(abs(pose.elevationDeg - 90.0) < 0.5, "abduction ${pose.elevationDeg}")
        val hand = assertNotNull(tracker.hand, "smoothed hand")
        for ((h, b, p) in listOf(
            Triple(hand.x, before.x, pose.hand.x),
            Triple(hand.y, before.y, pose.hand.y),
        )) {
            assertTrue(abs(h - (b + 0.45 * (p - b))) < 1e-9, "hand moves 45% of the way to the new pose")
        }

        sim.elevationDeg = 30.0
        sim.elbowDeg = 40.0
        tracker.feed(frames(sim, 1, true))
        assertTrue(
            abs(tracker.peakElevation - 90.0) < 0.5,
            "peak keeps the highest elevation, got ${tracker.peakElevation}",
        )
        assertTrue(abs(tracker.peakElbow - 40.0) < 0.5, "elbow peak ${tracker.peakElbow}")
        tracker.resetPeaks()
        assertTrue(
            abs(tracker.peakElevation - 30.0) < 0.5,
            "reset starts from the current pose, got ${tracker.peakElevation}",
        )

        val base = nowNanos
        for (s in 0L..20L) {
            tracker.feed(listOf(TimedFrame(frame(sim, true), base + s * 1_000_000_000L)))
        }
        val first = assertNotNull(tracker.history.firstOrNull(), "history").seconds
        val last = assertNotNull(tracker.history.lastOrNull(), "history").seconds
        assertTrue(last - first <= HISTORY_SECONDS + 1e-6, "history spans at most 15 s, got ${last - first}")
        assertTrue(last - first >= HISTORY_SECONDS - 1.0, "history keeps the recent 15 s, got ${last - first}")

        tracker.recalibrate()
        assertEquals(CalStep.REST, tracker.step, "recalibrate restarts at step 1")
        assertFalse(tracker.isCalibrated())
        assertTrue(tracker.pose == null && tracker.hand == null, "no stale pose after recalibrating")
    }

    @Test
    fun forwardPoseErrorsKeepStepTwoAndExplainTheFix() {
        val sim = SimArm(Side.LEFT)
        val tracker = newTracker(Side.LEFT)
        tracker.startForwardCapture()
        tracker.feed(frames(sim, SAMPLES_PER_POSE, true))
        assertEquals(CalStep.REST, tracker.step, "a forward pose without a rest pose goes back to step 1")
        assertNull(tracker.calibration)

        tracker.startRestCapture()
        tracker.feed(frames(sim, SAMPLES_PER_POSE, true))
        assertEquals(CalStep.FORWARD, tracker.step)

        sim.elevationDeg = 10.0
        sim.planeDeg = 90.0
        tracker.startForwardCapture()
        tracker.feed(frames(sim, SAMPLES_PER_POSE, true))
        assertEquals(CalStep.FORWARD, tracker.step, "a low arm stays on step 2")
        val lowHint = tracker.message.orEmpty()
        assertTrue(
            lowHint.startsWith("Raise the arm further forward") && lowHint.contains("at least 25 deg"),
            "low-arm hint: $lowHint",
        )
        assertFalse(tracker.isCalibrated())

        sim.elevationDeg = 50.0
        sim.elbowDeg = 70.0
        tracker.startForwardCapture()
        assertNull(tracker.message, "a new capture clears the old hint")
        tracker.feed(frames(sim, SAMPLES_PER_POSE, true))
        val bentHint = tracker.message.orEmpty()
        assertTrue(bentHint.startsWith("Keep the elbow straight"), "bent-elbow hint: $bentHint")
        assertEquals(CalStep.FORWARD, tracker.step)

        sim.elbowDeg = 0.0
        tracker.startForwardCapture()
        tracker.feed(frames(sim, SAMPLES_PER_POSE, true))
        assertTrue(tracker.isCalibrated(), "retrying with a straight elbow succeeds: ${tracker.message}")
    }

    @Test
    fun restOnlyCalibrationNeedsARestPoseAndSideChangesRecalibrate() {
        val sim = SimArm(Side.RIGHT)
        val tracker = newTracker(Side.RIGHT)
        tracker.skipForwardPose()
        assertEquals(CalStep.REST, tracker.step, "skip before step 1 does nothing")
        assertNull(tracker.calibration)

        tracker.startRestCapture()
        tracker.feed(frames(sim, SAMPLES_PER_POSE, true))
        tracker.skipForwardPose()
        assertTrue(tracker.isCalibrated(), "skip after the rest pose calibrates")
        assertFalse(assertNotNull(tracker.calibration, "calibration").headingMeasured, "the heading is only estimated")
        assertTrue(
            tracker.message?.startsWith("Rest-only calibration") == true,
            "rest-only hint: ${tracker.message}",
        )
        sim.elevationDeg = 80.0
        tracker.feed(frames(sim, 1, true))
        val elevation = assertNotNull(tracker.pose, "pose").elevationDeg
        assertTrue(abs(elevation - 80.0) < 0.5, "elevation stays exact: $elevation")

        tracker.setSide(Side.RIGHT)
        assertTrue(tracker.isCalibrated(), "same side keeps the calibration")
        tracker.setSide(Side.LEFT)
        assertEquals(Side.LEFT, tracker.side)
        assertEquals(CalStep.REST, tracker.step, "the other arm needs a new calibration")
        assertTrue(!tracker.isCalibrated() && tracker.pose == null)
        assertNull(tracker.message, "recalibration clears the hint")
    }

    @Test
    fun upperArmOnlyStreamCalibratesWithoutAnElbowAngle() {
        val sim = SimArm(Side.RIGHT)
        val tracker = newTracker(Side.RIGHT)
        tracker.startRestCapture()
        tracker.feed(forearmOnlyFrames(sim, SAMPLES_PER_POSE))
        assertEquals(
            CalStep.CAPTURING_REST,
            tracker.step,
            "without the upper-arm sensor calibration cannot progress",
        )
        assertEquals(0.0f, tracker.progress())

        // Wi-Fi KIN1 sensor: a single IMU on the upper arm.
        calibrate(tracker, sim, false)
        val cal = assertNotNull(tracker.calibration, "calibration")
        assertNull(cal.forearmAxis, "no forearm axis without a forearm sensor")
        assertEquals(0.0, cal.forearmYawOffset)
        assertTrue(tracker.forearmMissing(), "elbow flexion is flagged as unavailable")

        sim.elevationDeg = 75.0
        sim.planeDeg = 0.0
        sim.elbowDeg = 30.0
        tracker.feed(frames(sim, 1, true))
        val pose = assertNotNull(tracker.pose, "pose")
        assertTrue(abs(pose.elevationDeg - 75.0) < 0.5, "shoulder abduction works with one IMU: ${pose.elevationDeg}")
        assertTrue(pose.planeDeg?.let { abs(it) < 0.5 } == true, "measured heading: ${pose.planeDeg}")
        assertNull(pose.elbowFlexionDeg, "an uncalibrated forearm sensor is ignored")

        // Two-sensor calibration, then the forearm sensor drops out.
        val both = newTracker(Side.RIGHT)
        calibrate(both, sim, true)
        assertFalse(both.forearmMissing(), "both segments are streaming")
        both.feed(frames(sim, 1, false))
        assertTrue(both.forearmMissing(), "a forearm sensor that stops is flagged")
        assertNull(assertNotNull(both.pose, "pose").elbowFlexionDeg)
    }

    @Test
    fun aNewCaptureClearsAStaleMovementWarning() {
        val sim = SimArm(Side.RIGHT)
        val tracker = newTracker(Side.RIGHT)

        fun interruptedRest(tracker: ArmTracker) {
            sim.elevationDeg = 0.0
            tracker.startRestCapture()
            tracker.feed(frames(sim, 3, true))
            sim.elevationDeg = 30.0
            tracker.feed(frames(sim, 1, true))
            assertTrue(tracker.movingWarning, "moving during capture warns")
        }

        // Switching the sensor source or arm side mid-capture recalibrates.
        interruptedRest(tracker)
        tracker.recalibrate()
        assertFalse(tracker.movingWarning, "recalibrate clears the warning")

        interruptedRest(tracker)
        tracker.startRestCapture()
        assertFalse(tracker.movingWarning, "a new rest capture starts clean")

        interruptedRest(tracker)
        sim.elevationDeg = 0.0
        tracker.feed(frames(sim, SAMPLES_PER_POSE, true))
        assertEquals(CalStep.FORWARD, tracker.step, "rest pose captured")
        sim.elevationDeg = 60.0
        sim.planeDeg = 90.0
        tracker.startForwardCapture()
        tracker.feed(frames(sim, 2, true))
        sim.elevationDeg = 20.0
        tracker.feed(frames(sim, 1, true))
        assertTrue(tracker.movingWarning, "moving during the forward capture warns")
        tracker.startForwardCapture()
        assertFalse(tracker.movingWarning, "a new forward capture starts clean")
    }

    @Test
    fun peaksKeepThePostureTheyWereReachedInUntilReset() {
        val sim = SimArm(Side.RIGHT)
        val tracker = newTracker(Side.RIGHT)
        calibrate(tracker, sim, true)
        // Swing forward to 95 deg with a bent elbow, curl the elbow lower down, then rest the arm
        // near the side.
        for ((elevation, plane, elbow) in listOf(
            Triple(95.0, 80.0, 40.0),
            Triple(30.0, 0.0, 100.0),
            Triple(20.0, 10.0, 10.0),
        )) {
            sim.elevationDeg = elevation
            sim.planeDeg = plane
            sim.elbowDeg = elbow
            tracker.feed(frames(sim, 1, true))
        }
        val near = { value: Double?, expected: Double -> value?.let { abs(it - expected) < 0.5 } == true }
        val peak = assertNotNull(tracker.peakPose, "pose at the shoulder peak")
        assertTrue(abs(tracker.peakElevation - 95.0) < 0.5)
        assertEquals(tracker.peakElevation, peak.elevationDeg)
        assertTrue(
            near(peak.planeDeg, 80.0) && near(peak.elbowFlexionDeg, 40.0),
            "the peak's own plane and elbow: $peak",
        )
        val elbowPeak = assertNotNull(tracker.peakElbowPose, "pose at the elbow peak")
        assertTrue(abs(tracker.peakElbow - 100.0) < 0.5)
        assertTrue(abs(elbowPeak.elevationDeg - 30.0) < 0.5 && near(elbowPeak.planeDeg, 0.0), "$elbowPeak")
        val now = assertNotNull(tracker.pose, "current pose")
        assertTrue(near(now.planeDeg, 10.0), "the arm is back near the side")

        tracker.resetPeaks()
        assertEquals(now, tracker.peakPose, "a reset starts from the current pose")
        assertEquals(now, tracker.peakElbowPose)

        tracker.recalibrate()
        assertEquals(0.0 to 0.0, tracker.peakElevation to tracker.peakElbow)
        assertTrue(tracker.peakPose == null && tracker.peakElbowPose == null)
        assertTrue(tracker.history.isEmpty(), "no angle trace from the old calibration")
    }

    @Test
    fun forearmOnlyFramesDoNotMakeAFrozenAngleLookLive() {
        val sim = SimArm(Side.RIGHT)
        val tracker = newTracker(Side.RIGHT)
        assertFalse(tracker.hasLiveData(), "no data before the first frame")
        calibrate(tracker, sim, true)
        assertTrue(tracker.hasLiveData(), "upper-arm frames are live data")

        // The upper-arm IMU stopped 5 s ago; the forearm sensor keeps streaming.
        val stopped = nowNanos - 5_000_000_000L
        tracker.feed(listOf(TimedFrame(frame(sim, true), stopped)))
        assertFalse(tracker.hasLiveData(), "upper-arm data from 5 s ago is stale")
        val frozen = assertNotNull(tracker.pose, "pose").elevationDeg
        sim.elevationDeg = 90.0
        tracker.feed(forearmOnlyFrames(sim, 10))
        assertFalse(
            tracker.hasLiveData(),
            "forearm-only frames keep the data stale, so Record and the game pause",
        )
        assertEquals(stopped, tracker.lastFrameAtNanos)
        assertEquals(
            frozen,
            assertNotNull(tracker.pose, "pose").elevationDeg,
            "the shoulder angle cannot change without the upper arm",
        )

        tracker.feed(frames(sim, 1, true))
        assertTrue(tracker.hasLiveData(), "upper-arm data resumes")
    }

    @Test
    fun onlyFramesFromTheLastQuarterSecondCountAsFresh() {
        val sim = SimArm(Side.RIGHT)
        val tracker = newTracker(Side.RIGHT)
        assertFalse(tracker.hasFreshData(), "nothing before the first frame")
        calibrate(tracker, sim, false)
        assertTrue(tracker.hasFreshData() && tracker.hasLiveData())
        for ((ms, fresh, live) in listOf(
            Triple(100L, true, true),
            Triple(400L, false, true),
            Triple(1400L, false, true),
            Triple(2000L, false, false),
        )) {
            val at = nowNanos - ms * 1_000_000L
            tracker.feed(listOf(TimedFrame(frame(sim, false), at)))
            assertEquals(
                fresh to live,
                tracker.hasFreshData() to tracker.hasLiveData(),
                "newest upper-arm frame $ms ms old",
            )
        }
    }

    @Test
    fun freshnessEndsBetween249And250Milliseconds() {
        val sim = SimArm(Side.RIGHT)
        val tracker = newTracker(Side.RIGHT)
        calibrate(tracker, sim, false)
        for ((ms, fresh) in listOf(249L to true, 250L to false, 251L to false)) {
            tracker.feed(listOf(TimedFrame(frame(sim, false), nowNanos - ms * 1_000_000L)))
            assertEquals(fresh, tracker.hasFreshData(), "newest upper-arm frame $ms ms old")
        }
    }

    @Test
    fun afterAGapTheHandJumpsToTheArmInsteadOfGlidingAcross() {
        val sim = SimArm(Side.RIGHT)
        val tracker = newTracker(Side.RIGHT)
        calibrate(tracker, sim, false)

        // A steady 25 Hz stream is smoothed: one frame moves the hand part of the way.
        val steady = assertNotNull(tracker.lastFrameAtNanos, "calibration frames") + 40_000_000L
        sim.elevationDeg = 90.0
        sim.planeDeg = 0.0
        val steadyResumed = tracker.feed(listOf(TimedFrame(frame(sim, false), steady)))
        assertFalse(steadyResumed, "no gap in a steady stream")
        val hand = assertNotNull(tracker.hand, "hand")
        val arm = assertNotNull(tracker.pose, "pose").hand
        assertTrue(dist(hand, arm) > 0.1, "smoothed: $hand vs $arm")

        // After 0.4 s without frames the hand is shown where the arm is.
        sim.elevationDeg = 30.0
        sim.planeDeg = 45.0
        val resumed = tracker.feed(listOf(TimedFrame(frame(sim, false), steady + 400_000_000L)))
        assertTrue(resumed, "the game is told the frames resumed after a gap")
        assertEquals(assertNotNull(tracker.pose, "pose").hand, tracker.hand, "no glide across the gap")
    }

    @Test
    fun neutralCaptureNeedsCalibrationThenEnablesForearmRotation() {
        val sim = SimArm(Side.RIGHT)
        val tracker = newTracker(Side.RIGHT)
        tracker.startNeutralCapture()
        assertFalse(tracker.isCapturingNeutral(), "no neutral capture before the arm is calibrated")

        calibrate(tracker, sim, true)
        assertFalse(tracker.hasRotationCalibration())
        assertNull(tracker.forearmRotation, "no estimate before the neutral is set")
        assertNull(tracker.reliableRotationDeg())

        tracker.startNeutralCapture()
        assertTrue(tracker.isCapturingNeutral())
        tracker.feed(frames(sim, NEUTRAL_SAMPLES, true))
        assertTrue(tracker.hasRotationCalibration())
        assertFalse(tracker.isCapturingNeutral())
        val neutral = assertNotNull(tracker.reliableRotationDeg(), "estimate")
        assertTrue(abs(neutral) < 0.5, "neutral reads about 0: $neutral")

        sim.pronationDeg = -45.0
        tracker.feed(frames(sim, 2, true))
        val supination = assertNotNull(tracker.reliableRotationDeg(), "estimate")
        assertTrue(abs(supination + 45.0) < 0.5, "$supination")
        val sk = assertNotNull(tracker.skeleton(), "skeleton")
        assertTrue(sk.forearmMeasured)

        // Without the forearm sensor there is no estimate and the wrist is not measured.
        tracker.feed(frames(sim, 2, false))
        assertEquals(RotationResult.Err(Unreliable.NO_FOREARM_SENSOR), tracker.forearmRotation)
        assertNull(tracker.reliableRotationDeg())
        assertFalse(assertNotNull(tracker.skeleton(), "skeleton").forearmMeasured)

        // A new calibration invalidates the neutral.
        tracker.recalibrate()
        assertFalse(tracker.hasRotationCalibration())
        assertNull(tracker.forearmRotation)
        assertNull(tracker.skeleton())
    }

    @Test
    fun neutralCaptureRestartsWhileTheForearmMoves() {
        val sim = SimArm(Side.LEFT)
        val tracker = newTracker(Side.LEFT)
        calibrate(tracker, sim, true)
        tracker.startNeutralCapture()
        tracker.feed(frames(sim, 5, true))
        sim.pronationDeg = 30.0
        tracker.feed(frames(sim, 1, true))
        assertTrue(tracker.movingWarning, "moving during the capture warns")
        assertTrue(tracker.neutralProgress() < 0.1f)
        assertFalse(tracker.hasRotationCalibration())
        sim.pronationDeg = 0.0
        tracker.feed(frames(sim, NEUTRAL_SAMPLES, true))
        assertTrue(tracker.hasRotationCalibration())
    }

    @Test
    fun switchingArmDiscardsTheForearmNeutral() {
        val sim = SimArm(Side.RIGHT)
        val tracker = newTracker(Side.RIGHT)
        calibrate(tracker, sim, true)
        tracker.startNeutralCapture()
        tracker.feed(frames(sim, NEUTRAL_SAMPLES, true))
        assertTrue(tracker.hasRotationCalibration())
        tracker.setSide(Side.LEFT)
        assertFalse(tracker.hasRotationCalibration(), "mirrored sign: recalibrate")
    }
}
