package com.kinetism.app.ui.games

import com.kinetism.app.ui.session.LiveArm
import com.kinetism.app.ui.session.SensorPort
import com.kinetism.data.model.GameSessionRow
import com.kinetism.data.model.PatientRow
import com.kinetism.domain.clinical.Side
import com.kinetism.domain.game.Mode
import com.kinetism.domain.game.Stage
import com.kinetism.domain.math.Quat
import com.kinetism.domain.model.GameLevel
import com.kinetism.domain.plans.PlanItem
import com.kinetism.domain.sensor.FrameParser
import com.kinetism.domain.sensor.LinkState
import com.kinetism.domain.sensor.LinkStats
import com.kinetism.domain.sensor.SensorLink
import com.kinetism.domain.sensor.Source
import com.kinetism.domain.sensor.TimedFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlin.math.roundToInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The play screen's own path without Android views: simulator arm, sensor link, live arm and
 * play session. SYNTHETIC frames; sensor faults are injected between the arm and its link.
 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class GameRig {
    enum class Sensors { BOTH, UPPER_ONLY, FOREARM_ONLY, SILENT }

    protected var sensors = Sensors.BOTH
    protected var now = 1_000_000_000_000L
    private val clock = { now }
    private val link = SensorLink(clock)
    protected val port =
        object : SensorPort {
            override fun source(): Source = link.source()

            override fun stats(): LinkStats = link.stats()

            override fun drain(): List<TimedFrame> = link.drain()

            override fun pushSimulated(
                upper: Quat,
                forearm: Quat?,
            ) {
                if (sensors == Sensors.SILENT) return
                // Four zero wire values are how the sensor reports an orientation it does not have.
                val sent = if (sensors == Sensors.FOREARM_ONLY) Quat(0.0, 0.0, 0.0, 0.0) else upper
                link.pushSimulated(FrameParser.encode(sent, forearm.takeIf { sensors != Sensors.UPPER_ONLY }))
            }

            override fun connect(
                source: Source,
                udpPort: Int,
            ) = link.reset(source, if (source == Source.SIMULATOR) LinkState.Simulated else LinkState.Idle)
        }
    private val speaker =
        object : GameSpeaker {
            override fun speak(
                text: String,
                urgent: Boolean,
            ) = Unit

            override fun stop() = Unit

            override fun shutdown() = Unit
        }
    protected val saved = mutableListOf<GameSessionRow>()
    protected val patient = PatientRow(id = "10000000-0000-0000-0000-0000000000a1", patientCode = "PT-1", fullName = "Siti", affectedSide = "right")

    @BeforeTest
    fun setMain() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun resetMain() = Dispatchers.resetMain()

    private fun tick(
        arm: LiveArm,
        seconds: Double,
    ) {
        repeat((seconds / 0.02).roundToInt()) {
            now += 20_000_000L
            arm.tick()
        }
    }

    private fun calibratedArm(): LiveArm {
        val arm = LiveArm(port, patient.id, Side.RIGHT, clock)
        arm.connect(Source.SIMULATOR)
        arm.simRestPose()
        tick(arm, 0.2)
        arm.startRestCapture()
        tick(arm, 1.2)
        arm.simForwardPose()
        tick(arm, 0.2)
        arm.startForwardCapture()
        tick(arm, 1.2)
        assertTrue(arm.state.value.isCalibrated)
        return arm
    }

    /** A round past its countdown, the simulator's autopilot moving the hand. */
    protected inner class Round(
        level: GameLevel,
        warmup: Boolean = false,
        reps: Int = 1,
        isDemo: Boolean = true,
        save: suspend (GameSessionRow) -> Unit = { saved += it },
    ) {
        val arm = calibratedArm()
        val session = PlaySession(speaker)

        init {
            session.env = PlayEnv(arm, isDemo, patient, CoroutineScope(UnconfinedTestDispatcher()), emptyList(), save)
            val item = PlanItem("30000000-0000-0000-0000-0000000000b2", "supine_lift", 2, "active_assisted", 1, caregiverRequired = true, caregiverInstructions = "", resistanceNote = "")
            session.start(if (warmup) assertNotNull(roundSpec(PlayTarget.Warmup, Side.RIGHT, null)) else RoundSpec(level, Side.RIGHT, null, reps, item, warmup = false))
            session.autoPlay = true
            until { game.stage == Stage.Playing }
        }

        val game get() = assertNotNull(session.game)
        val reach get() = assertIs<Mode.Reach>(game.mode).round
        val tracer get() = assertIs<Mode.Apple3d>(game.mode).round.tracer

        fun step() {
            now += 20_000_000L
            session.step(arm.tick(), 0.02)
        }

        fun play(seconds: Double) = repeat((seconds / 0.02).roundToInt()) { if (session.result == null) step() }

        fun until(condition: Round.() -> Boolean) {
            var steps = 0
            while (!condition()) {
                assertTrue(steps++ < 3_000, "never reached")
                step()
            }
        }
    }

    /** Loses the forearm and waits for the first frame without it: until then the last one still counts. */
    protected fun Round.dropForearm() {
        sensors = Sensors.UPPER_ONLY
        until { arm.state.value.pose?.forearmDir == null }
    }

    /** Holds the virtual arm still for [seconds], without the autopilot. */
    protected fun Round.pose(
        elevationDeg: Double,
        elbowDeg: Double,
        seconds: Double,
    ) {
        session.autoPlay = false
        arm.simSetAngles(elevationDeg = elevationDeg, planeDeg = 90.0, elbowDeg = elbowDeg)
        play(seconds)
    }
}
