package com.kinetism.app.ui.session

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kinetism.app.ui.PatientDeps
import com.kinetism.app.ui.common.KScaffold
import com.kinetism.app.ui.demo.FigureView
import com.kinetism.app.ui.patient.PatientPlans
import com.kinetism.app.ui.patient.ProposePlanCard
import com.kinetism.app.ui.patient.canProposePlan
import com.kinetism.app.ui.patient.gradeMeaning
import com.kinetism.app.ui.patient.levelUp
import com.kinetism.app.ui.patient.patientPlans
import com.kinetism.app.ui.patient.suggestionLevel
import com.kinetism.data.backend.BackendException
import com.kinetism.data.local.OutboxItem
import com.kinetism.data.model.MmtAssessmentRow
import com.kinetism.data.model.PatientRow
import com.kinetism.data.repo.KinetismRepository
import com.kinetism.domain.clinical.Anthropometrics
import com.kinetism.domain.clinical.MmtResult
import com.kinetism.domain.clinical.Movement
import com.kinetism.domain.clinical.PHONE_APP_DEFAULT_ACCEL_G
import com.kinetism.domain.clinical.Side
import com.kinetism.domain.clinical.mmtTitle
import com.kinetism.domain.kinematics.CalStep
import com.kinetism.domain.sensor.Source
import com.kinetism.sensor.SensorSnapshot
import com.kinetism.ui.body.CalibrationPose
import com.kinetism.ui.charts.ChartPoint
import com.kinetism.ui.charts.FanJoint
import com.kinetism.ui.charts.GradeBar
import com.kinetism.ui.charts.GradeFan
import com.kinetism.ui.charts.LineChart
import com.kinetism.ui.charts.Series
import com.kinetism.ui.components.Banner
import com.kinetism.ui.components.EmptyState
import com.kinetism.ui.components.GradeBadge
import com.kinetism.ui.components.KCard
import com.kinetism.ui.components.KeyValue
import com.kinetism.ui.components.Pill
import com.kinetism.ui.components.PrimaryButton
import com.kinetism.ui.components.QuietButton
import com.kinetism.ui.components.Reading
import com.kinetism.ui.components.SecondaryButton
import com.kinetism.ui.components.SectionHeader
import com.kinetism.ui.components.SegmentedTabs
import com.kinetism.ui.components.StatTile
import com.kinetism.ui.components.StepBar
import com.kinetism.ui.components.TileHeader
import com.kinetism.ui.components.Tone
import com.kinetism.ui.icons.KinIcons
import com.kinetism.ui.theme.Kin
import com.kinetism.ui.theme.KinType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.Locale
import java.util.UUID

enum class AssessStage { SETUP, CALIBRATE, LIVE, SUMMARY }

/** One visit of the assessment screen; survives rotation (the live arm itself is app-wide). */
class AssessSession(
    initialSide: Side,
    initialSizes: Anthropometrics?,
) : ViewModel() {
    var stage by mutableStateOf(AssessStage.SETUP)
    var side by mutableStateOf(initialSide)
    var bicep by mutableStateOf(formatCm(initialSizes?.bicepCm))
    var forearm by mutableStateOf(formatCm(initialSizes?.forearmCm))
    var length by mutableStateOf(formatCm(initialSizes?.armLengthCm))
    var editSizes by mutableStateOf(false)

    /** The checked sizes this session's estimates use. */
    var arm by mutableStateOf<Anthropometrics?>(null)
    var sizeError by mutableStateOf<String?>(null)
    var sizeNotice by mutableStateOf<String?>(null)
    val attempts = mutableStateListOf<SessionAttempt>()
    var showResult by mutableStateOf(false)
    var discomfort by mutableStateOf(false)
    var leaving = false

    /** Which test is measured: the MMT test runs two, the shoulder then the elbow. */
    var index by mutableIntStateOf(0)

    /** The degrees behind the live MMT estimate are shown (folded away by default). */
    var showAngles by mutableStateOf(false)

    /** Why the live grade is what it is: the grading rationale and the physiotherapist's part (folded by default). */
    var showWhy by mutableStateOf(false)

    /** The recorded try's degrees and loads (folded by default). */
    var showDetails by mutableStateOf(false)

    /**
     * The current test is done: on to the next test of [tests], straight into its live
     * measurement while the calibration holds (desktop `advance_test`), or to the results.
     */
    fun finishTest(
        tests: Int,
        calibrated: Boolean,
    ) {
        showResult = false
        discomfort = false
        if (index + 1 < tests) {
            index += 1
            stage = if (calibrated) AssessStage.LIVE else AssessStage.CALIBRATE
        } else {
            stage = AssessStage.SUMMARY
        }
    }

    fun showSizes(sizes: Anthropometrics) {
        bicep = formatCm(sizes.bicepCm)
        forearm = formatCm(sizes.forearmCm)
        length = formatCm(sizes.armLengthCm)
    }

    fun typedSizes(): Anthropometrics = Anthropometrics(parseCm(bicep), parseCm(forearm), parseCm(length))

    fun update(attempt: SessionAttempt) {
        val index = attempts.indexOfFirst { it.clientId == attempt.clientId }
        if (index >= 0) attempts[index] = attempt
    }
}

/**
 * Check one movement (`shoulder_abduction` or `elbow_flexion`), or run the MMT test ([MMT_TEST]:
 * the shoulder test, then the elbow test, as the desktop's "START YOUR DAY"). Set up the arm,
 * calibrate (desktop two-pose flow), then the live measurement: the MMT estimate graded at the
 * attempt's peak while the patient moves (desktop "Step 5 · Live measurement"), with the degrees
 * folded away under it. Grades are provisional until the physiotherapist confirms them;
 * simulator attempts in a real account are practice only.
 */
@Composable
fun AssessScreen(
    deps: PatientDeps,
    movement: String,
    onBack: () -> Unit,
    onConnectSensor: () -> Unit,
    onDone: () -> Unit,
) {
    val queue = remember(movement) { testQueue(movement) }
    if (queue.isEmpty()) {
        KScaffold(title = "Check my arm", onBack = onBack) {
            EmptyState("Unknown check", "This measurement is not available in the app.")
        }
        return
    }
    val testFlow = queue.size > 1
    val patient = deps.patient
    val repository = deps.repository
    val affected = patient.affectedSide?.let(Side::fromKey)
    val saved = savedArm(patient)
    val session = viewModel { AssessSession(affected ?: Side.DEFAULT, saved) }
    val move = queue[session.index.coerceIn(queue.indices)]
    val arm = rememberLiveArm(deps)
    val live by arm.state.collectAsStateWithLifecycle()
    val sensor by deps.container.sensorHub.snapshot.collectAsStateWithLifecycle()
    val assessmentFlow = remember(repository, patient.id) { repository.assessments(patient.id) }
    val planFlow = remember(repository, patient.id) { repository.plans(patient.id) }
    val assessments by assessmentFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val planRows by planFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val outbox by repository.outboxItems.collectAsStateWithLifecycle(initialValue = emptyList())
    val scope = rememberCoroutineScope()

    LaunchedEffect(arm) { arm.setSide(session.side) }
    LaunchedEffect(live.isCalibrated, session.stage) {
        if (session.stage == AssessStage.CALIBRATE && live.isCalibrated) {
            arm.resetPeaks()
            session.stage = AssessStage.LIVE
        } else if (session.stage == AssessStage.LIVE && !live.isCalibrated) {
            session.showResult = false
            session.stage = AssessStage.CALIBRATE
        }
    }

    fun leave(done: Boolean) {
        if (session.leaving) return
        session.leaving = true
        if (done) onDone() else onBack()
    }

    fun back() {
        when (session.stage) {
            AssessStage.SETUP -> leave(done = false)
            AssessStage.CALIBRATE -> session.stage = AssessStage.SETUP
            AssessStage.LIVE -> session.stage = if (session.attempts.isEmpty()) AssessStage.SETUP else AssessStage.SUMMARY
            AssessStage.SUMMARY -> leave(done = true)
        }
    }
    BackHandler { back() }

    val showForm = session.editSizes || saved == null || saved.validate() != null || session.side != (affected ?: session.side)
    val sizes = session.arm ?: saved?.takeIf { it.validate() == null } ?: Anthropometrics()

    fun chooseSide(side: Side) {
        if (side == session.side) return
        session.side = side
        arm.setSide(side)
        // The affected arm's saved sizes come back; another arm keeps the form to be edited for it.
        if (side == affected && saved != null) session.showSizes(saved)
    }

    fun start() {
        val chosen = if (showForm) session.typedSizes() else saved
        val error = chosen.validate()
        if (error != null) {
            session.sizeError = error
            session.editSizes = true
            return
        }
        session.sizeError = null
        session.arm = chosen
        patientArmChanges(patient, session.side, chosen)?.let { changes ->
            scope.launch {
                session.sizeNotice =
                    try {
                        repository.updatePatient(patient.id, changes)
                        null
                    } catch (e: BackendException) {
                        if (e is BackendException.Offline) {
                            "No connection: the arm sizes were not saved with your record, but this check uses them."
                        } else {
                            "The arm sizes were not saved with your record (${e.message}), but this check uses them."
                        }
                    }
            }
        }
        session.stage = if (live.isCalibrated) AssessStage.LIVE else AssessStage.CALIBRATE
        arm.resetPeaks()
    }

    fun record() {
        val state = arm.state.value
        val measure = state.attempt(move, sizes, arm.attemptDurationSeconds())
        val result = gradeAttempt(measure)
        val practice = practiceOnly(state.simulated, deps.isDemo)
        val number = session.attempts.count { it.measure.movement == move } + 1
        val attempt = SessionAttempt(number, UUID.randomUUID().toString(), measure, result, practice, demo = deps.isDemo)
        session.attempts.add(attempt)
        session.showDetails = false
        session.showResult = true
        arm.resetPeaks()
        if (practice) return
        val upload =
            attemptUpload(
                clientId = attempt.clientId,
                patientId = patient.id,
                measure = measure,
                result = result,
                sensorQuality = sensorQuality(sensor.source, sensor.stats),
                simulated = state.simulated,
                at = Instant.now(),
            )
        // The app scope: leaving the screen must never cancel a half-written save.
        deps.container.scope.launch(Dispatchers.Main) {
            val outcome =
                try {
                    repository.recordAttempt(upload.assessment, upload.measurement)
                    attempt.copy(saved = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    attempt.copy(saveError = e.message ?: "this phone could not store it")
                }
            session.update(outcome)
        }
    }

    /** This test is done: the next test of the MMT test, or the results. */
    fun finishTest() {
        session.finishTest(queue.size, live.isCalibrated)
        arm.resetPeaks()
    }

    val nextTest = queue.getOrNull(session.index + 1)
    val finishLabel =
        when {
            nextTest != null -> "Next: ${testName(nextTest)}"
            testFlow -> "See my results"
            else -> "Finish"
        }
    val summary = session.stage == AssessStage.SUMMARY
    val title =
        when {
            testFlow && !summary -> testName(move).replaceFirstChar { it.uppercase() }
            testFlow -> "MMT test"
            else -> move.label
        }
    val subtitle = if (summary) "${session.side.label} arm · ${if (testFlow) "results" else "summary"}" else "${session.side.label} arm"
    KScaffold(
        title = title,
        subtitle = subtitle,
        onBack = { back() },
        actions = {
            if (testFlow && !summary) {
                Pill("Test ${session.index + 1} of ${queue.size}", tone = Tone.NEUTRAL, icon = KinIcons.Test)
                Spacer(Modifier.width(12.dp))
            }
        },
    ) {
        if (session.stage != AssessStage.SETUP) {
            session.sizeNotice?.let { Banner(it, tone = Tone.WARN, actionLabel = "OK", onAction = { session.sizeNotice = null }) }
        }
        if (!summary) {
            AssessSteps(
                when (session.stage) {
                    AssessStage.SETUP -> 0
                    AssessStage.CALIBRATE -> 1
                    else -> 2
                },
            )
        }
        when (session.stage) {
            AssessStage.SETUP -> {
                SetupStage(
                    forearmMovement = if (Movement.ELBOW_FLEXION in queue) Movement.ELBOW_FLEXION else move,
                    session = session,
                    affected = affected,
                    saved = saved,
                    showForm = showForm,
                    sensor = sensor,
                    onChooseSide = ::chooseSide,
                    onConnectSensor = onConnectSensor,
                    onContinue = ::start,
                )
            }

            AssessStage.CALIBRATE -> {
                CalibrateStage(live, sensor, arm, deps.isDemo, onConnectSensor)
            }

            AssessStage.LIVE -> {
                LiveStage(
                    move = move,
                    live = live,
                    session = session,
                    arm = arm,
                    sizes = sizes,
                    isDemo = deps.isDemo,
                    outbox = outbox,
                    finishLabel = finishLabel,
                    onRecord = ::record,
                    onFinish = ::finishTest,
                    onSkip = if (testFlow) ::finishTest else null,
                    onConnectSensor = onConnectSensor,
                )
            }

            AssessStage.SUMMARY -> {
                SummaryStage(
                    movements = queue,
                    title = if (testFlow) "MMT results" else "Session summary",
                    side = session.side,
                    affected = affected,
                    attempts = session.attempts,
                    assessments = assessments,
                    plans = remember(planRows) { patientPlans(planRows, Instant.now()) },
                    repository = repository,
                    patient = patient,
                    onDone = { leave(done = true) },
                    onMeasureAgain = {
                        session.showResult = false
                        session.index = 0
                        arm.resetPeaks()
                        session.stage = if (live.isCalibrated) AssessStage.LIVE else AssessStage.CALIBRATE
                    },
                )
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

/** The assessment's three steps as icons with their words: sensors, calibration, the live MMT. */
@Composable
internal fun AssessSteps(current: Int) {
    StepBar(listOf("Sensors", "Calibrate", "Live MMT"), listOf(KinIcons.Sensor, KinIcons.Pose, KinIcons.Gauge), current)
}

/**
 * Step 1 in pictures: where the sensors go (each with a tick once it reports), which arm, the
 * sensor link in one line, the arm's sizes in one line, and Start.
 */
@Composable
private fun SetupStage(
    forearmMovement: Movement,
    session: AssessSession,
    affected: Side?,
    saved: Anthropometrics?,
    showForm: Boolean,
    sensor: SensorSnapshot,
    onChooseSide: (Side) -> Unit,
    onConnectSensor: () -> Unit,
    onContinue: () -> Unit,
) {
    val stats = sensor.stats
    val simulated = sensor.source == Source.SIMULATOR
    val wifi = sensor.source == Source.WIFI
    val reporting = simulated || stats.packets > 0
    KCard {
        SensorMap(
            wifi = wifi,
            side = session.side,
            upper = if (reporting) simulated || stats.upperPresent else null,
            forearm = if (reporting && !wifi) simulated || stats.forearmPresent else null,
            height = 200.dp,
        )
        Spacer(Modifier.height(12.dp))
        SegmentedTabs(
            options = Side.entries,
            selected = session.side,
            label = { it.label },
            onSelect = onChooseSide,
            marked = { it == affected },
            describe = { if (it == affected) "${it.label} arm, your affected arm" else "${it.label} arm" },
        )
        val note =
            when {
                affected == null -> "The arm you measure becomes the affected arm on your record."
                session.side != affected -> "Baseline on the other arm: the affected side stays ${affected.label}."
                else -> null
            }
        note?.let {
            Spacer(Modifier.height(6.dp))
            Text(it, style = MaterialTheme.typography.bodySmall, color = Kin.Faint)
        }
    }
    SensorLine(sensorStatus(sensor.source, sensor.state, stats), sensor.source, stats, onConnectSensor)
    forearmProblem(forearmMovement, sensor.source, stats.packets > 0 && !stats.forearmPresent)?.let { Banner(it, tone = Tone.WARN) }
    KCard(contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)) {
        if (!showForm && saved != null) {
            val sizes = "${shortCm(saved.bicepCm)} · ${shortCm(saved.forearmCm)} · ${shortCm(saved.armLengthCm)} cm"
            Row(
                Modifier.semantics(mergeDescendants = true) {
                    contentDescription =
                        "Arm sizes: bicep ${shortCm(saved.bicepCm)} cm, forearm ${shortCm(saved.forearmCm)} cm, arm length ${shortCm(saved.armLengthCm)} cm"
                },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(KinIcons.Ruler, contentDescription = null, tint = Kin.Muted, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(10.dp))
                Text(sizes, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f).clearAndSetSemantics {})
                QuietButton("Edit", { session.editSizes = true })
            }
        } else {
            Spacer(Modifier.height(6.dp))
            TileHeader("Arm size", KinIcons.Ruler, Kin.Muted)
            Spacer(Modifier.height(4.dp))
            Text(
                when {
                    affected != null && session.side != affected -> "Sizes of the arm you measure now. The affected arm's saved sizes are kept."
                    saved == null -> "Measure the arm with a tape measure. The sizes are saved with your record."
                    else -> "The affected arm's sizes are saved with your record."
                },
                style = MaterialTheme.typography.bodySmall,
                color = Kin.Muted,
            )
            Spacer(Modifier.height(6.dp))
            SizeField("Bicep circumference (cm)", "Mid-upper arm", session.bicep) { session.bicep = it }
            SizeField("Forearm circumference (cm)", "Widest part, just below the elbow", session.forearm) { session.forearm = it }
            SizeField("Arm length (cm)", "Shoulder tip (acromion) to the wrist bone", session.length) { session.length = it }
            QuietButton("Use typical sizes", { session.showSizes(Anthropometrics()) })
        }
        session.sizeError?.let {
            Spacer(Modifier.height(6.dp))
            Banner(it, tone = Tone.ERROR)
            Spacer(Modifier.height(6.dp))
        }
    }
    PrimaryButton("Start", onContinue, icon = KinIcons.Play)
}

/** Why elbow flexion cannot be measured with this setup, if it cannot. */
private fun forearmProblem(
    move: Movement,
    source: Source,
    forearmSilent: Boolean,
): String? = when {
    move != Movement.ELBOW_FLEXION -> null
    source == Source.WIFI -> "Elbow flexion needs the forearm sensor of the Bluetooth pair. The Wi-Fi sensor measures the upper arm only."
    source == Source.BLUETOOTH && forearmSilent -> "Elbow flexion needs the forearm (slave) sensor. Check that it is on and synced to the master."
    else -> null
}

@Composable
private fun SizeField(
    label: String,
    hint: String,
    value: String,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = { text -> onChange(text.filter { it.isDigit() || it == '.' || it == ',' }.take(6)) },
        label = { Text(label) },
        supportingText = { Text(hint) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun CalibrateStage(
    live: LiveArmState,
    sensor: SensorSnapshot,
    arm: LiveArm,
    isDemo: Boolean,
    onConnectSensor: () -> Unit,
) {
    val stats = sensor.stats
    val linkLive = sensor.state.isLive() && (stats.packets == 0L || stats.upperPresent)
    val firstStep = live.step == CalStep.REST || live.step == CalStep.CAPTURING_REST
    val capturing = live.step == CalStep.CAPTURING_REST || live.step == CalStep.CAPTURING_FORWARD
    live.notice?.let { Banner(it, tone = Tone.WARN, actionLabel = "OK", onAction = arm::clearNotice) }
    if (stats.packets > 0 && !stats.upperPresent && sensor.source != Source.SIMULATOR) {
        Banner(
            "The upper-arm (master) sensor sends no orientation, so calibration cannot start. Its IMU is not reporting.",
            tone = Tone.WARN,
        )
    } else if (!linkLive) {
        Banner("Connect a sensor (Bluetooth, Wi-Fi or the simulator) to calibrate.", tone = Tone.WARN)
        PrimaryButton("Connect sensor", onConnectSensor)
    }
    if (live.simulated) SimulatorBanner(isDemo)
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        PoseCard(1, "Rest", "arm relaxed at the side", done = !firstStep, current = firstStep, Modifier.weight(1f).fillMaxHeight())
        PoseCard(2, "Forward", "arm forward, elbow straight", done = false, current = !firstStep, Modifier.weight(1f).fillMaxHeight())
    }
    Text(
        if (firstStep) "Arm hanging by your side, elbow straight, palm to the thigh." else "Arm straight forward, elbow straight. A helper may support it.",
        style = MaterialTheme.typography.bodyLarge,
    )
    if (live.simulated) {
        Text(
            "Simulator: set the ${if (firstStep) "Rest pose" else "Forward pose"} in the panel below, then capture.",
            style = MaterialTheme.typography.bodySmall,
            color = Kin.Muted,
        )
    }
    if (capturing) {
        LinearProgressIndicator(
            progress = { live.captureProgress },
            modifier = Modifier.fillMaxWidth().height(10.dp),
            color = Kin.Accent,
            trackColor = Kin.SurfaceHi,
        )
        Text("Hold still…", style = MaterialTheme.typography.titleSmall)
        if (live.movingWarning) {
            Text("Movement detected - restarting. Hold still.", style = MaterialTheme.typography.bodyMedium, color = Kin.Warn)
        }
    } else {
        PrimaryButton(
            "Capture",
            { if (firstStep) arm.startRestCapture() else arm.startForwardCapture() },
            enabled = linkLive,
            icon = KinIcons.Record,
        )
        if (!firstStep) QuietButton("Skip: elevation only", { arm.skipForwardPose() }, Modifier.fillMaxWidth())
    }
    live.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Kin.Warn) }
    if (live.step != CalStep.REST) QuietButton("Calibrate again", { arm.recalibrate() }, Modifier.fillMaxWidth())
    if (live.simulated) SimulatorControls(arm, live.sim)
}

/** One calibration pose as a small card: its picture, its number (a tick once captured) and name; the pose to do now is outlined. */
@Composable
private fun PoseCard(
    step: Int,
    name: String,
    pose: String,
    done: Boolean,
    current: Boolean,
    modifier: Modifier,
) {
    val state =
        when {
            done -> "captured"
            current -> "hold it now"
            else -> "next"
        }
    KCard(
        modifier.semantics(mergeDescendants = true) { contentDescription = "Pose $step, $name: $pose, $state" },
        highlight = current,
        contentPadding = PaddingValues(10.dp),
    ) {
        Column(Modifier.clearAndSetSemantics {}) {
            CalibrationPose(step = step, active = current || done, height = 116.dp, caption = false)
            Spacer(Modifier.height(8.dp))
            val (fill, tint) =
                when {
                    done -> Kin.Good to Kin.Bg
                    current -> Kin.palette.tinted(Kin.Accent) to Kin.Accent
                    else -> Kin.SurfaceHi to Kin.Muted
                }
            val fontScale = LocalDensity.current.fontScale
            // The circle grows with the font size, so its number always fits inside.
            val grow = fontScale.coerceIn(1f, 2f)
            val number: @Composable () -> Unit = {
                Box(Modifier.size(26.dp * grow).background(fill, CircleShape), contentAlignment = Alignment.Center) {
                    if (done) {
                        Icon(KinIcons.Check, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp * grow))
                    } else {
                        Text("$step", style = KinType.count.copy(fontSize = 16.sp, lineHeight = 18.sp), color = tint)
                    }
                }
            }
            val label: @Composable () -> Unit = {
                Text(name, style = MaterialTheme.typography.titleSmall, color = if (current) Kin.Accent else Kin.Text)
            }
            // At large text sizes the name goes under the number, so it is never broken mid-word.
            if (fontScale > 1.3f) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    number()
                    label()
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    number()
                    Spacer(Modifier.width(8.dp))
                    label()
                }
            }
        }
    }
}

@Composable
private fun SimulatorBanner(isDemo: Boolean) {
    Banner(
        if (isDemo) {
            "SIMULATOR: not real sensors. In the demo its attempts are saved to the demo only."
        } else {
            "SIMULATOR: not real sensors, results are practice only and never saved."
        },
        tone = Tone.WARN,
    )
}

@Composable
internal fun LiveStage(
    move: Movement,
    live: LiveArmState,
    session: AssessSession,
    arm: LiveArm,
    sizes: Anthropometrics,
    isDemo: Boolean,
    outbox: List<OutboxItem>,
    finishLabel: String,
    onRecord: () -> Unit,
    onFinish: () -> Unit,
    onSkip: (() -> Unit)?,
    onConnectSensor: () -> Unit,
) {
    val practice = practiceOnly(live.simulated, isDemo)
    val attempts = session.attempts.filter { it.measure.movement == move }
    if (live.simulated) SimulatorBanner(isDemo)
    live.notice?.let { Banner(it, tone = Tone.WARN, actionLabel = "OK", onAction = arm::clearNotice) }
    if (!live.hasLiveData) {
        Banner("No live sensor data. Connect a sensor or start the simulator.", tone = Tone.WARN, actionLabel = "Connect", onAction = onConnectSensor)
    }
    if (move == Movement.ELBOW_FLEXION && live.forearmMissing) {
        Banner(
            if (live.source == Source.WIFI) {
                "Elbow flexion needs the forearm sensor of the Bluetooth pair. The Wi-Fi sensor measures the upper arm only."
            } else {
                "Elbow flexion needs the forearm (slave) sensor. Check that it is on and synced to the master, then calibrate again."
            },
            tone = Tone.WARN,
        )
        if (onSkip != null && attempts.isEmpty()) SecondaryButton("Skip the elbow test", onSkip, Modifier.fillMaxWidth())
    }

    val last = attempts.lastOrNull()
    when {
        session.discomfort -> {
            Banner(
                "Test stopped. Rest, and tell your physiotherapist or caregiver about the discomfort. Nothing was saved.",
                tone = Tone.WARN,
            )
            PrimaryButton(
                "Continue when ready",
                {
                    session.discomfort = false
                    arm.resetPeaks()
                },
            )
        }

        session.showResult && last != null -> {
            ResultCard(
                attempt = last,
                outbox = outbox,
                finishLabel = finishLabel,
                showDetails = session.showDetails,
                onToggleDetails = { session.showDetails = !session.showDetails },
                onAgain = {
                    session.showResult = false
                    arm.resetPeaks()
                },
                onFinish = onFinish,
            )
        }

        else -> {
            MeasurePanel(move, live, arm, sizes, practice, session, onRecord)
            AngleDetails(move, live, sizes, session.showAngles) { session.showAngles = !session.showAngles }
        }
    }

    if (attempts.isNotEmpty()) TriesCard(attempts, outbox)
    FigureView(live.side, { live.skeleton }, height = 300.dp)
    if (live.simulated) SimulatorControls(arm, live.sim)
    if (attempts.isNotEmpty() && !session.showResult) SecondaryButton(finishLabel, onFinish, Modifier.fillMaxWidth())
    QuietButton("Calibrate again", { arm.recalibrate() }, Modifier.fillMaxWidth())
    if (!live.headingMeasured) {
        Text(
            "Rest-only calibration: elevation is accurate; the plane check uses an estimated heading.",
            style = MaterialTheme.typography.bodySmall,
            color = Kin.Faint,
        )
    }
}

/**
 * The live MMT in one tile: the estimate, the grade fan with the arm moving through its zones,
 * the test's one-line cue, Record (the one teal action), Again and Stop.
 */
@Composable
private fun MeasurePanel(
    move: Movement,
    live: LiveArmState,
    arm: LiveArm,
    sizes: Anthropometrics,
    practice: Boolean,
    session: AssessSession,
    onRecord: () -> Unit,
) {
    val current = live.current(move)
    val canRecord = live.hasLiveData && current != null && !(move == Movement.ELBOW_FLEXION && live.forearmMissing)
    val attempt = live.attempt(move, sizes)
    val estimate = remember(attempt) { gradeAttempt(attempt) }
    val zones = remember(move, sizes) { liveGradeZones(move, sizes) }
    val peak = live.peak(move)
    val shoulder = move == Movement.SHOULDER_ABDUCTION
    KCard {
        LiveGrade(estimate, session.showWhy) { session.showWhy = !session.showWhy }
        if (shoulder) {
            for (warning in postureWarnings(live.pose)) {
                Spacer(Modifier.height(6.dp))
                Banner(warning, tone = Tone.WARN)
            }
        }
        Spacer(Modifier.height(12.dp))
        GradeFan(
            zones = zones,
            joint = if (shoulder) FanJoint.SHOULDER else FanJoint.ELBOW,
            side = live.side,
            angleDeg = current?.takeIf { live.hasLiveData },
            peakDeg = peak,
            description = fanDescription(move, zones, current?.takeIf { live.hasLiveData }, peak),
            physioGrades = if (shoulder) "4–5" else null,
        )
        Spacer(Modifier.height(8.dp))
        Text(movementCue(move), style = MaterialTheme.typography.bodyMedium, color = Kin.Muted)
        Spacer(Modifier.height(12.dp))
        PrimaryButton("Record", onRecord, enabled = canRecord, icon = KinIcons.Record)
        if (!live.hasLiveData) {
            Text("No live sensor data", style = MaterialTheme.typography.bodyMedium, color = Kin.Warn)
        }
        if (practice) {
            Text("Simulator: practice only, not saved", style = MaterialTheme.typography.bodyMedium, color = Kin.Warn)
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SecondaryButton("Again", { arm.resetPeaks() }, Modifier.weight(1f), icon = KinIcons.Again)
            StopButton(Modifier.weight(1f)) {
                session.discomfort = true
                arm.resetPeaks()
            }
        }
    }
}

/** Stop the test because it hurts or feels wrong: the stop colour on its tint, with the stop icon. */
@Composable
private fun StopButton(
    modifier: Modifier,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = 52.dp).semantics { contentDescription = "Stop: it hurts or feels uncomfortable" },
        shape = RoundedCornerShape(50),
        colors = ButtonDefaults.buttonColors(containerColor = Kin.palette.tinted(Kin.Error), contentColor = Kin.Error),
    ) {
        Icon(KinIcons.Stop, contentDescription = null, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text("Stop", style = MaterialTheme.typography.labelLarge)
    }
}

/**
 * The live MMT estimate (desktop "Step 5 · Live measurement", its MMT suggestion): the grade a
 * recorded attempt would get now, judged at the attempt's peak, so lowering the arm never lowers
 * it. In pencil, as every estimate; a screen reader hears it each time the grade changes. The
 * info button unfolds why: the grading rationale and what only the physiotherapist can decide.
 */
@Composable
private fun LiveGrade(
    result: MmtResult,
    showWhy: Boolean,
    onToggleWhy: () -> Unit,
) {
    val grade = result.grade
    val spoken = "Live MMT estimate: grade $grade of 5, ${gradeMeaning(grade)}. An estimate: your physiotherapist checks it."
    Row(verticalAlignment = Alignment.Top) {
        Column(
            Modifier.weight(1f).clearAndSetSemantics {
                contentDescription = spoken
                liveRegion = LiveRegionMode.Polite
            },
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                TileHeader("Live MMT", KinIcons.Strength, Kin.Pencil)
                Pill("Estimate", tone = Tone.PENCIL)
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Reading("$grade", "/5", KinType.hero, Kin.Pencil, unitColor = Kin.Muted)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(result.title, style = MaterialTheme.typography.titleLarge)
                    Text(gradeMeaning(grade), style = MaterialTheme.typography.bodyMedium, color = Kin.Muted)
                }
            }
            Spacer(Modifier.height(10.dp))
            GradeBar(grade, provisional = true)
        }
        IconButton(onClick = onToggleWhy) {
            Icon(KinIcons.Info, contentDescription = if (showWhy) "Hide why" else "Why this grade", tint = if (showWhy) Kin.Accent else Kin.Muted)
        }
    }
    if (showWhy) {
        Spacer(Modifier.height(8.dp))
        Text(result.rationale, style = MaterialTheme.typography.bodySmall, color = Kin.Muted)
        physioNote(result)?.let {
            Spacer(Modifier.height(8.dp))
            Banner(it, tone = Tone.INFO)
        }
    }
}

/** The degrees behind the estimate, folded away by default: the live angle, the attempt's peak, the load and the trace. */
@Composable
private fun AngleDetails(
    move: Movement,
    live: LiveArmState,
    sizes: Anthropometrics,
    open: Boolean,
    onToggle: () -> Unit,
) {
    KCard {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onToggle),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TileHeader("Angle details", KinIcons.Angle, Kin.Accent, Modifier.weight(1f))
            Text(if (open) "Hide" else "Show", style = MaterialTheme.typography.labelLarge, color = Kin.Accent, modifier = Modifier.padding(start = 8.dp))
        }
        if (open) {
            val current = live.current(move)
            Spacer(Modifier.height(8.dp))
            TileRow(
                first = { StatTile("Now", current?.let { fmt1(it) } ?: "--", it, unit = "°", accent = Kin.Accent) },
                second = { StatTile("Attempt peak", fmt1(live.peak(move)), it, unit = "°") },
            )
            Spacer(Modifier.height(6.dp))
            Text("Typical range 0–${move.normalRangeDeg.toInt()}°", style = MaterialTheme.typography.bodySmall, color = Kin.Faint)
            Spacer(Modifier.height(8.dp))
            val angle = current ?: 0.0
            if (move == Movement.SHOULDER_ABDUCTION) {
                KeyValue("Arm load (estimate)", String.format(Locale.ROOT, "%.1f N", sizes.shoulderLoadNewtons(angle)))
                KeyValue("Shoulder torque (estimate)", String.format(Locale.ROOT, "%.1f N·m", sizes.shoulderTorqueNm(angle)))
            } else {
                KeyValue(
                    "Force, phone model (estimate)",
                    String.format(Locale.ROOT, "%.1f N", sizes.elbowForceNewtons(angle, PHONE_APP_DEFAULT_ACCEL_G)),
                )
            }
            Spacer(Modifier.height(12.dp))
            AngleTrace(move, live)
        }
    }
}

/** Two stat tiles side by side, stacked when large text would not fit. */
@Composable
private fun TileRow(
    first: @Composable (Modifier) -> Unit,
    second: @Composable (Modifier) -> Unit,
) {
    if (LocalDensity.current.fontScale > 1.3f) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            first(Modifier.fillMaxWidth())
            second(Modifier.fillMaxWidth())
        }
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            first(Modifier.weight(1f))
            second(Modifier.weight(1f))
        }
    }
}

@Composable
private fun AngleTrace(
    move: Movement,
    live: LiveArmState,
) {
    val points = live.trace(move).map { (t, v) -> ChartPoint(t, v) }
    Text("Last 15 seconds", style = MaterialTheme.typography.labelMedium, color = Kin.Muted)
    Spacer(Modifier.height(4.dp))
    LineChart(
        series = listOf(Series(points, Kin.Accent, move.label, showDots = false)),
        yMin = 0.0,
        yMax = 180.0,
        description = "${move.label} angle over the last 15 seconds",
        xMin = -15.0,
        xMax = 0.0,
        yTicks = listOf(0.0, 45.0, 90.0, 135.0, 180.0),
        yTickLabel = { "${it.toInt()}°" },
        xLabels = listOf(-15.0 to "-15 s", -10.0 to "-10 s", -5.0 to "-5 s", 0.0 to "now"),
        threshold = if (move == Movement.SHOULDER_ABDUCTION) 90.0 else null,
        thresholdLabel = if (move == Movement.SHOULDER_ABDUCTION) "90° test range" else null,
        showLegend = false,
    )
}

@Composable
private fun ResultCard(
    attempt: SessionAttempt,
    outbox: List<OutboxItem>,
    finishLabel: String,
    showDetails: Boolean,
    onToggleDetails: () -> Unit,
    onAgain: () -> Unit,
    onFinish: () -> Unit,
) {
    val result = attempt.result
    val measure = attempt.measure
    KCard(highlight = true) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            GradeBadge(result.grade, provisional = true, size = 64)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Pill("Try ${attempt.number}", tone = Tone.NEUTRAL)
                    Pill("Estimate", tone = Tone.PENCIL)
                }
                Spacer(Modifier.height(4.dp))
                Text("Grade ${result.grade}/5 · ${result.title}", style = MaterialTheme.typography.titleLarge)
            }
        }
        physioNote(result)?.let {
            Spacer(Modifier.height(10.dp))
            Banner(it, tone = Tone.INFO)
        }
        Spacer(Modifier.height(8.dp))
        SaveLine(attempt, outbox)
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onToggleDetails),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TileHeader("Details", KinIcons.Angle, Kin.Accent, Modifier.weight(1f))
            Text(if (showDetails) "Hide" else "Show", style = MaterialTheme.typography.labelLarge, color = Kin.Accent, modifier = Modifier.padding(start = 8.dp))
        }
        if (showDetails) {
            Text(result.rationale, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(8.dp))
            KeyValue("Peak angle", degrees(measure.peakDeg, 1))
            KeyValue("Range of motion", degrees(measure.romDeg))
            measure.torqueNm?.let { KeyValue("Shoulder torque at the peak (estimate)", String.format(Locale.ROOT, "%.1f N·m", it)) }
            if (measure.movement == Movement.ELBOW_FLEXION) {
                KeyValue("Force, phone model (estimate)", String.format(Locale.ROOT, "%.1f N", measure.forceN))
            }
        }
        Spacer(Modifier.height(12.dp))
        PrimaryButton("Record again", onAgain, icon = KinIcons.Again)
        Spacer(Modifier.height(8.dp))
        SecondaryButton(finishLabel, onFinish, Modifier.fillMaxWidth())
    }
}

@Composable
private fun SaveLine(
    attempt: SessionAttempt,
    outbox: List<OutboxItem>,
) {
    val item = outbox.firstOrNull { it.rowKey == attempt.clientId }
    val (text, good) = attemptSaveText(attempt, queued = item != null, refusedBecause = item?.takeIf { it.failed }?.let { it.lastError ?: "no reason given" })
    Text(text, style = MaterialTheme.typography.bodyMedium, color = if (good) Kin.Good else Kin.Warn)
}

/**
 * This test's tries as grade badges, oldest first, each with where it is: a tick once uploaded,
 * an arrow while it waits on the phone, the attention mark if it was not saved, pencil for practice.
 */
@Composable
private fun TriesCard(
    attempts: List<SessionAttempt>,
    outbox: List<OutboxItem>,
) {
    KCard {
        TileHeader("Tries", KinIcons.Test, Kin.Muted)
        Spacer(Modifier.height(10.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            for (attempt in attempts) {
                val item = outbox.firstOrNull { it.rowKey == attempt.clientId }
                val refused = item?.takeIf { it.failed }?.let { it.lastError ?: "no reason given" }
                val (text, good) = attemptSaveText(attempt, queued = item != null, refusedBecause = refused)
                val (icon, tint) =
                    when {
                        attempt.practice -> KinIcons.Pencil to Kin.Pencil
                        good -> KinIcons.Check to Kin.Good
                        attempt.saveError != null || refused != null -> KinIcons.Attention to Kin.Warn
                        else -> KinIcons.Up to Kin.Muted
                    }
                Column(
                    Modifier.clearAndSetSemantics { contentDescription = "Try ${attempt.number}: grade ${attempt.result.grade}, an estimate. $text" },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    GradeBadge(attempt.result.grade, provisional = true, size = 44)
                    Spacer(Modifier.height(4.dp))
                    Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

/**
 * The end of a check: one card per test with its best estimate and any level up (desktop
 * `results.rs`: the confirmed grade, the estimate and the range are never merged), then the
 * plan suggestion.
 */
@Composable
private fun SummaryStage(
    movements: List<Movement>,
    title: String,
    side: Side,
    affected: Side?,
    attempts: List<SessionAttempt>,
    assessments: List<MmtAssessmentRow>,
    plans: PatientPlans,
    repository: KinetismRepository,
    patient: PatientRow,
    onDone: () -> Unit,
    onMeasureAgain: () -> Unit,
) {
    val recorded = attempts.count { !it.practice && it.saveError == null }
    val practice = attempts.count { it.practice }
    SectionHeader(title, eyebrow = "${side.label} arm")
    var anyLevelUp = false
    for (move in movements) {
        val own = attempts.filter { it.measure.movement == move }
        val saved = own.count { !it.practice && it.saveError == null }
        val best = bestProvisional(own)
        val up = levelUp(assessments, move, side)
        anyLevelUp = anyLevelUp || up != null
        KCard(highlight = up != null) {
            SectionHeader(move.label, eyebrow = if (saved == 1) "1 attempt recorded" else "$saved attempts recorded")
            Spacer(Modifier.height(10.dp))
            if (best != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    GradeBadge(best, provisional = true, size = 52)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Best estimate", style = MaterialTheme.typography.labelMedium, color = Kin.Muted)
                        Text("Grade $best / 5 (${mmtTitle(best)})", style = MaterialTheme.typography.titleMedium)
                        Text("Provisional · your physio checks it", style = MaterialTheme.typography.bodySmall, color = Kin.Pencil)
                    }
                }
            } else {
                Text("Not tested this time.", style = MaterialTheme.typography.bodyMedium, color = Kin.Muted)
            }
            if (up != null) {
                Spacer(Modifier.height(10.dp))
                Pill("LEVEL UP!", tone = Tone.GOOD)
                Spacer(Modifier.height(6.dp))
                Text("Confirmed grade rose from ${up.from} to ${up.to}.", style = MaterialTheme.typography.titleMedium)
            }
        }
    }
    if (practice > 0) KeyValue("Simulator practice (not saved)", practice.toString())
    Text(
        "A grade counts once your physiotherapist confirms it. The automatic estimate is provisional.",
        style = MaterialTheme.typography.bodySmall,
        color = Kin.Faint,
    )
    if (!anyLevelUp) {
        Text(
            "No confirmed improvement yet. Keep going; your physiotherapist decides when you level up.",
            style = MaterialTheme.typography.bodyMedium,
            color = Kin.Muted,
        )
    }
    if (canProposePlan(plans)) {
        if (recorded == 0 && practice > 0) {
            Text("Simulator practice does not count towards a plan.", style = MaterialTheme.typography.bodySmall, color = Kin.Faint)
        }
        ProposePlanCard(repository, patient.id, suggestionLevel(assessments, affected ?: side))
    } else if (plans.current == null && plans.pending.isNotEmpty()) {
        Banner("Your plan is waiting for your physiotherapist's approval.", tone = Tone.INFO)
    }
    PrimaryButton("Done", onDone)
    SecondaryButton("Measure again", onMeasureAgain, Modifier.fillMaxWidth())
}

private fun fmt1(value: Double): String = String.format(Locale.ROOT, "%.1f", value)
