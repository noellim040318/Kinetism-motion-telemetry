package com.kinetism.app.ui.games

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.kinetism.domain.model.GameLevel
import com.kinetism.ui.charts.PlanArc
import com.kinetism.ui.components.Pill
import com.kinetism.ui.components.PrimaryButton
import com.kinetism.ui.components.Reading
import com.kinetism.ui.components.SecondaryButton
import com.kinetism.ui.components.Tone
import com.kinetism.ui.icons.KinIcons
import com.kinetism.ui.theme.BarlowSemiCondensed
import com.kinetism.ui.theme.Kin
import com.kinetism.ui.theme.KinType
import com.kinetism.ui.theme.KinetismTheme
import kotlin.math.ln

private val SCRIM = Color(0xFF0B141A)
private val TEXT_SHADOW = Shadow(Color.Black.copy(alpha = 0.7f), Offset(2f, 2f), 4f)

/**
 * The playing screen: portrait, screen kept on, system bars hidden, the 3D scene full screen
 * with the HUD over it, pause / end round / exit, and the result card at the end, with
 * [planToday]'s arc when the round belongs to the day's plan.
 */
@Composable
internal fun GameStage(
    session: PlaySession,
    isDemo: Boolean,
    onDone: () -> Unit,
    planToday: PlanToday? = null,
) {
    val spec = session.spec ?: return
    val activity = LocalActivity.current
    val view = LocalView.current
    DisposableEffect(activity) {
        if (activity != null) {
            if (session.originalOrientation == null) session.originalOrientation = activity.requestedOrientation
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        onDispose {
            // A configuration change recreates the activity: the new one keeps playing upright.
            if (activity != null && !activity.isChangingConfigurations) {
                activity.requestedOrientation = session.originalOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                session.originalOrientation = null
            }
        }
    }
    DisposableEffect(view, activity) {
        view.keepScreenOn = true
        val controller = activity?.window?.let { WindowCompat.getInsetsController(it, view) }
        controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            view.keepScreenOn = false
            if (activity?.isChangingConfigurations != true) controller?.show(WindowInsetsCompat.Type.systemBars())
        }
    }
    // A real trip to the background pauses the round; recreating the activity for a configuration change does not.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        if (activity?.isChangingConfigurations != true) session.pauseForBackground()
    }
    val result = session.result
    BackHandler {
        when {
            result != null -> onDone()
            session.confirmingExit -> session.cancelExit()
            else -> session.requestExit()
        }
    }
    val hud = session.hud
    // The game is always black, whatever the app's appearance: the 3D scene is drawn for it.
    KinetismTheme(dark = true) {
        Box(Modifier.fillMaxSize().background(SCRIM)) {
            SceneCanvas(session, simulated = hud.simulated, description = sceneDescription(spec.level))
            Hud(session, hud, spec)
            when {
                result != null -> {
                    ResultOverlay(result, isDemo, planToday, onPlayAgain = session::playAgain, onDone = onDone)
                }

                hud.countdown != null && !session.paused -> {
                    CountdownOverlay(hud.countdown)
                }

                session.paused && !session.confirmingExit -> {
                    PauseSheet(session, spec, hud, isDemo)
                }
            }
            if (session.confirmingExit) {
                AlertDialog(
                    onDismissRequest = session::cancelExit,
                    title = { Text("Leave this round?") },
                    text = { Text("This round will not be saved. You can start it again from the exercise page.") },
                    confirmButton = { TextButton(onClick = session::endRound) { Text("Leave round", color = Kin.Warn) } },
                    dismissButton = { TextButton(onClick = session::cancelExit) { Text("Keep playing") } },
                )
            }
        }
    }
}

private fun sceneDescription(level: GameLevel): String = when {
    level == GameLevel.APPLE_TRACE -> "3D game: your arm and an apple outline to trace in the air in front of you."
    level.isReach() -> "3D game: your arm and numbered glowing targets around your shoulder."
    else -> "3D game: your arm with a blade, the dotted diagonal path, the start and target rings and the fruit to slice."
}

@Composable
private fun SceneCanvas(
    session: PlaySession,
    simulated: Boolean,
    description: String,
) {
    val measurer = rememberTextMeasurer(cacheSize = 16)
    val density = LocalDensity.current.density
    val renderer = remember(measurer, density) { GameRenderer(measurer, density) }
    Canvas(
        Modifier
            .fillMaxSize()
            .semantics { contentDescription = description }
            .pointerInput(simulated, density) {
                if (simulated) {
                    // Simulator: the finger moves the virtual hand (desktop: the mouse drives it).
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        session.simTouch(down.position.x, down.position.y)
                        down.consume()
                        do {
                            val event = awaitPointerEvent()
                            for (change in event.changes) {
                                if (change.pressed) {
                                    session.simTouch(change.position.x, change.position.y)
                                    change.consume()
                                }
                            }
                        } while (event.changes.any { it.pressed })
                    }
                } else {
                    detectTransformGestures { _, pan, zoom, _ ->
                        session.orbit(-pan.x / density * 0.01, pan.y / density * 0.01)
                        if (zoom != 1f && zoom > 0f) session.zoom(ln(zoom.toDouble()))
                    }
                }
            },
    ) {
        // Reading the frame counter redraws the scene every frame without recomposing.
        if (session.frame >= 0L) renderer.draw(this, session)
    }
}

private val hudText = TextStyle(shadow = TEXT_SHADOW)

/** Text in the HUD grows with the phone's font size up to this factor, so the bands never cover the scene. */
private const val MAX_HUD_FONT_SCALE = 1.5f

/** Test tags of the HUD's top band (reps and pause) and bottom band (dial, simulator, instruction). */
internal const val HUD_TOP_TAG = "hud-top"
internal const val HUD_BOTTOM_TAG = "hud-bottom"

/**
 * The phone's density with the font scale capped at [MAX_HUD_FONT_SCALE]. It is built from a
 * configuration context, so Android's non-linear font scaling still applies: body text grows,
 * big numbers barely do.
 */
@Composable
private fun hudDensity(): Density {
    val density = LocalDensity.current
    if (density.fontScale <= MAX_HUD_FONT_SCALE) return density
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    return remember(context, configuration) {
        val capped = Configuration(configuration).apply { fontScale = MAX_HUD_FONT_SCALE }
        Density(context.createConfigurationContext(capped))
    }
}

/**
 * The HUD over the scene (DESIGN.md), three watch-style fields readable from arm's length: reps
 * and the running score with its stars at the top, beside the one pause button and End round;
 * the shoulder angle with its best at the bottom, over the instruction. Upright (phones) the
 * bands keep the middle clear for the arm and the fruit; sideways (tablets, where Android ignores
 * the orientation request) the fields sit in the corners. The camera view, exit and the pain stop
 * live in the pause sheet.
 */
@Composable
private fun Hud(
    session: PlaySession,
    hud: HudState,
    spec: RoundSpec,
) {
    val finished = session.result != null
    CompositionLocalProvider(LocalDensity provides hudDensity()) {
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 14.dp, vertical = 10.dp)) {
            if (maxWidth > maxHeight) {
                SidewaysHud(session, hud, spec, finished)
            } else {
                UprightHud(session, hud, spec, finished)
            }
        }
    }
}

@Composable
private fun BoxScope.UprightHud(
    session: PlaySession,
    hud: HudState,
    spec: RoundSpec,
    finished: Boolean,
) {
    Column(Modifier.align(Alignment.TopCenter).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().testTag(HUD_TOP_TAG), verticalAlignment = Alignment.Top) {
            RepsField(spec, hud, Modifier.weight(1f))
            if (!finished) {
                ScoreField(hud)
                Spacer(Modifier.width(14.dp))
                RoundControls(session, spec)
            }
        }
        Notices(session, hud, finished, Modifier.fillMaxWidth())
    }
    Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().testTag(HUD_BOTTOM_TAG), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // The angle and the simulator share one row, so large text still leaves the scene clear.
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
            Box(Modifier.weight(1f)) {
                if (!finished) ShoulderField(hud)
            }
            SimulatorControls(session, hud, finished, Alignment.End)
        }
        Instruction(session, hud, finished, Modifier.fillMaxWidth())
    }
}

@Composable
private fun BoxScope.SidewaysHud(
    session: PlaySession,
    hud: HudState,
    spec: RoundSpec,
    finished: Boolean,
) {
    RepsField(spec, hud, Modifier.align(Alignment.TopStart).widthIn(max = 320.dp).testTag(HUD_TOP_TAG))
    if (!finished) {
        Row(Modifier.align(Alignment.TopEnd), verticalAlignment = Alignment.Top) {
            ScoreField(hud)
            Spacer(Modifier.width(14.dp))
            RoundControls(session, spec)
        }
    }
    Notices(session, hud, finished, Modifier.align(Alignment.Center).padding(bottom = 120.dp).widthIn(max = 520.dp))
    Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().testTag(HUD_BOTTOM_TAG), verticalAlignment = Alignment.Bottom) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.BottomStart) {
            if (!finished) ShoulderField(hud)
        }
        Box(Modifier.weight(2.4f), contentAlignment = Alignment.BottomCenter) {
            Instruction(session, hud, finished)
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.BottomEnd) {
            SimulatorControls(session, hud, finished, Alignment.End)
        }
    }
}

private val hudLabel = KinType.label.copy(fontSize = 15.sp, letterSpacing = 0.08.em)
private val hudBest = TextStyle(fontFamily = BarlowSemiCondensed, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 22.sp)

/** One HUD field: its name in small caps over the big reading, one described node for a screen reader. */
@Composable
private fun HudField(
    label: String,
    description: String,
    modifier: Modifier = Modifier,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    content: @Composable () -> Unit,
) {
    Column(modifier.clearAndSetSemantics { contentDescription = description }, horizontalAlignment = horizontalAlignment) {
        Text(label.uppercase(), style = hudLabel.merge(hudText), color = Kin.Muted)
        content()
    }
}

/** Reps done of the prescribed ("3/8"); the noun names them (reps, rounds, apples). */
@Composable
private fun RepsField(
    spec: RoundSpec,
    hud: HudState,
    modifier: Modifier = Modifier,
) {
    Box(modifier) {
        if (hud.repTotal <= 0) return@Box
        val noun = repNoun(spec.level)
        HudField(noun, "${hud.repDone} of ${hud.repTotal} $noun") {
            Reading(
                "${hud.repDone}",
                "/${hud.repTotal}",
                KinType.metric.merge(hudText),
                Kin.Text,
                unitStyle = KinType.metricSmall.merge(hudText),
                unitColor = Kin.Muted,
            )
        }
    }
}

/** The running score with its stars, from the first rep; a dash until then. */
@Composable
private fun ScoreField(hud: HudState) {
    val score = hud.scorePercent
    HudField(
        "Score",
        if (score == null) "Score: after the first rep" else "Score $score percent, ${hud.stars} of 3 stars",
        horizontalAlignment = Alignment.End,
    ) {
        Reading(
            score?.toString() ?: "–",
            if (score != null) "%" else null,
            KinType.metric.merge(hudText),
            if (score != null) Kin.Text else Kin.Muted,
            unitStyle = KinType.metricSmall.merge(hudText),
            unitColor = Kin.Muted,
        )
        Spacer(Modifier.height(4.dp))
        Stars(hud.stars, 22)
    }
}

/** The pause button, with the round's End round (Skip apple) under it. */
@Composable
private fun RoundControls(
    session: PlaySession,
    spec: RoundSpec,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PauseButton(session)
        Surface(
            onClick = session::skip,
            shape = RoundedCornerShape(20.dp),
            color = Kin.SurfaceHi.copy(alpha = 0.92f),
            contentColor = Kin.Text,
        ) {
            Text(skipLabel(spec.level), Modifier.padding(horizontal = 14.dp, vertical = 8.dp), style = MaterialTheme.typography.labelSmall.copy(fontSize = 15.sp))
        }
    }
}

/** The one button on the scene: 72 dp, pauses (or resumes) and opens the pause sheet. */
@Composable
private fun PauseButton(
    session: PlaySession,
    modifier: Modifier = Modifier,
) {
    val label = if (session.paused) "Resume" else "Pause"
    Surface(
        onClick = session::togglePause,
        modifier = modifier.size(72.dp).semantics { contentDescription = label },
        shape = CircleShape,
        color = Kin.SurfaceHi.copy(alpha = 0.92f),
        contentColor = Kin.Text,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(if (session.paused) KinIcons.Play else KinIcons.Pause, contentDescription = null, modifier = Modifier.size(30.dp))
        }
    }
}

/** The live shoulder angle in teal with the round's best: shown only while the arm is tracked. */
@Composable
private fun ShoulderField(hud: HudState) {
    val live = hud.shoulderDeg ?: return
    val best = hud.bestDeg
    HudField("Shoulder", "Shoulder $live degrees" + (best?.let { ", best $it degrees" } ?: "")) {
        Reading("$live", "°", KinType.metric.merge(hudText), Kin.Accent, unitStyle = KinType.unit.merge(hudText))
        best?.let { Text("best $it°", style = hudBest.merge(hudText), color = Kin.Muted) }
    }
}

@Composable
private fun Notices(
    session: PlaySession,
    hud: HudState,
    finished: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (hud.waiting && !hud.finished) {
            Text(
                "Waiting for sensor data… (game paused)",
                style = MaterialTheme.typography.titleMedium.merge(hudText),
                color = Kin.Warn,
                textAlign = TextAlign.Center,
            )
        } else {
            hud.tracking?.let {
                Text(it, style = MaterialTheme.typography.titleMedium.merge(hudText), color = Kin.Warn, textAlign = TextAlign.Center)
            }
        }
        if (!hud.calibrated && !finished) {
            HudButton("Recalibrate", session::endRound)
        }
        hud.hold?.let { Text(it, style = MaterialTheme.typography.headlineSmall.merge(hudText), color = Kin.Accent, textAlign = TextAlign.Center) }
        for (line in hud.feedback) {
            Text(line, style = MaterialTheme.typography.titleLarge.merge(hudText), color = Kin.Text, textAlign = TextAlign.Center)
        }
    }
}

/**
 * The simulator's badge and the Auto-play switch, kept compact so they fit beside the dial;
 * whether simulator rounds are saved is spelt out in the briefing, the pause sheet and the result.
 */
@Composable
private fun SimulatorControls(
    session: PlaySession,
    hud: HudState,
    finished: Boolean,
    alignment: Alignment.Horizontal,
) {
    if (!hud.simulated) return
    Column(horizontalAlignment = alignment, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Pill("Simulator", tone = Tone.WARN)
        if (!finished) {
            FilterChip(
                selected = session.autoPlay,
                onClick = { session.autoPlay = !session.autoPlay },
                label = { Text("Auto-play") },
                colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Kin.AccentDark, selectedLabelColor = Kin.Accent),
            )
        }
    }
}

/** What to do now; with the simulator under the finger, also how to move the virtual hand. */
@Composable
private fun Instruction(
    session: PlaySession,
    hud: HudState,
    finished: Boolean,
    modifier: Modifier = Modifier,
) {
    if (finished) return
    val hint = if (hud.simulated && !session.autoPlay) "Drag on the scene to move the hand" else null
    if (hud.instruction.isEmpty() && hint == null) return
    Surface(modifier, color = SCRIM.copy(alpha = 0.72f), shape = RoundedCornerShape(20.dp)) {
        Column(
            Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (hud.instruction.isNotEmpty()) {
                Text(hud.instruction, style = MaterialTheme.typography.titleMedium, color = Kin.Text, textAlign = TextAlign.Center)
            }
            hint?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Kin.Muted, textAlign = TextAlign.Center) }
        }
    }
}

@Composable
private fun HudButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp),
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(containerColor = SCRIM.copy(alpha = 0.78f), contentColor = Kin.Text),
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
    }
}

/** Three stars, the earned ones gold, the rest on the track. Decorative when [described] is false. */
@Composable
private fun Stars(
    stars: Int,
    size: Int,
    described: Boolean = false,
) {
    val semantics =
        if (described) {
            Modifier.semantics(mergeDescendants = true) { contentDescription = "$stars of 3 stars" }
        } else {
            Modifier.clearAndSetSemantics {}
        }
    Row(semantics, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        repeat(3) { i ->
            Icon(Icons.Filled.Star, contentDescription = null, tint = if (i < stars) Kin.Star else Kin.Track, modifier = Modifier.size(size.dp))
        }
    }
}

@Composable
private fun CountdownOverlay(seconds: Int) {
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("$seconds", style = TextStyle(fontSize = 110.sp, fontWeight = FontWeight.Bold, shadow = TEXT_SHADOW), color = Color.White)
            Text("Get ready", style = MaterialTheme.typography.titleLarge.merge(hudText), color = Kin.Text)
        }
    }
}

/**
 * The pause sheet, within thumb reach: Resume, the round's skip (End round / Skip apple), the
 * camera view, Exit, and "It hurts, stop now", which ends the round unsaved in one tap.
 */
@Composable
private fun PauseSheet(
    session: PlaySession,
    spec: RoundSpec,
    hud: HudState,
    isDemo: Boolean,
) {
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)).safeDrawingPadding(), contentAlignment = Alignment.BottomCenter) {
        Surface(Modifier.widthIn(max = 520.dp).fillMaxWidth().padding(12.dp), shape = RoundedCornerShape(28.dp), color = Kin.Surface, contentColor = Kin.Text) {
            Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Paused", style = MaterialTheme.typography.headlineMedium)
                Text(
                    if (hud.repTotal > 0) "${hud.repDone} of ${hud.repTotal} ${repNoun(spec.level)} · ${spec.title}" else spec.title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Kin.Muted,
                )
                if (hud.simulated) {
                    Text(
                        if (isDemo && !spec.warmup) "Simulator: saved to the demo only." else "Simulator: practice only, not saved.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Kin.Warn,
                    )
                }
                PrimaryButton("Resume", session::togglePause, icon = Icons.Filled.PlayArrow)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    SecondaryButton(skipLabel(spec.level), session::skip, Modifier.weight(1f))
                    SecondaryButton("View: ${CameraView.entries[session.cameraView].label}", session::cycleCamera, Modifier.weight(1f))
                }
                SecondaryButton("Exit round", session::requestExit, Modifier.fillMaxWidth())
                Button(
                    onClick = session::stopForPain,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
                    shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.buttonColors(containerColor = Kin.palette.tinted(Kin.Error), contentColor = Kin.Error),
                ) {
                    Icon(Icons.Filled.Warning, contentDescription = null, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(10.dp))
                    Text("It hurts, stop now", style = MaterialTheme.typography.labelLarge)
                }
                if (!hud.simulated) Text("Drag on the scene to turn the view.", style = MaterialTheme.typography.bodySmall, color = Kin.Muted)
            }
        }
    }
}

/** A saved round is on the phone. The card cannot know that a server has it. */
internal fun savedRoundText(isDemo: Boolean): String = if (isDemo) "Saved in this demo only, not sent" else "Saved on this phone for your physio"

private val resultScore = TextStyle(fontFamily = BarlowSemiCondensed, fontWeight = FontWeight.Bold, fontSize = 84.sp, lineHeight = 80.sp, fontFeatureSettings = "tnum")
private val resultScoreUnit = TextStyle(fontFamily = BarlowSemiCondensed, fontWeight = FontWeight.SemiBold, fontSize = 42.sp, lineHeight = 44.sp)
private val resultFacts = TextStyle(fontFamily = BarlowSemiCondensed, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 22.sp)
private val arcCount = TextStyle(fontFamily = BarlowSemiCondensed, fontWeight = FontWeight.Bold, fontSize = 46.sp, lineHeight = 44.sp, fontFeatureSettings = "tnum")
private val arcCountUnit = TextStyle(fontFamily = BarlowSemiCondensed, fontWeight = FontWeight.SemiBold, fontSize = 23.sp, lineHeight = 26.sp)

/**
 * The result card (DESIGN.md): the score with its stars, the round's facts, whether it was kept
 * for the physiotherapist, then today's plan arc with this exercise's segment filling in. Done is
 * the one teal action.
 */
@Composable
private fun ResultOverlay(
    result: RoundResult,
    isDemo: Boolean,
    planToday: PlanToday?,
    onPlayAgain: () -> Unit,
    onDone: () -> Unit,
) {
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)).safeDrawingPadding(), contentAlignment = Alignment.Center) {
        Surface(Modifier.widthIn(max = 560.dp).padding(12.dp), shape = RoundedCornerShape(28.dp), color = Kin.Surface, contentColor = Kin.Text) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(result.title, style = MaterialTheme.typography.titleSmall, color = Kin.Muted, textAlign = TextAlign.Center)
                Reading(percentText(result.scorePercent).removeSuffix("%"), "%", resultScore, Kin.Text, unitStyle = resultScoreUnit, unitColor = Kin.Muted)
                Stars(result.stars, 30, described = true)
                Text(
                    resultSummary(result.level, result.reps, result.cleanReps, result.maxElevationDeg),
                    style = resultFacts,
                    color = Kin.Muted,
                    textAlign = TextAlign.Center,
                )
                val (saveText, saveTone) =
                    when (val save = result.save) {
                        is SaveState.NotSaved -> save.reason to Tone.PENCIL
                        SaveState.Saving -> "Saving…" to Tone.NEUTRAL
                        SaveState.Saved -> savedRoundText(isDemo) to Tone.GOOD
                        is SaveState.Failed -> "Not saved: ${save.message}" to Tone.ERROR
                    }
                Pill(saveText, tone = saveTone)
                result.unlockLine?.let {
                    Text(it, style = MaterialTheme.typography.titleSmall, color = if (result.unlocked) Kin.Good else Kin.Muted, textAlign = TextAlign.Center)
                }
                if (planToday != null) {
                    Spacer(Modifier.height(4.dp))
                    PlanArc(
                        planToday.total,
                        planToday.done,
                        diameter = 132.dp,
                        stroke = 13.dp,
                        gapDegrees = 10f,
                        fresh = planToday.fresh,
                    ) {
                        Reading("${planToday.done}", "/${planToday.total}", arcCount, Kin.Good, unitStyle = arcCountUnit, unitColor = Kin.Muted)
                    }
                    Text(leftTodayText(planToday.left), style = MaterialTheme.typography.labelSmall.copy(fontSize = 15.sp), color = Kin.Muted)
                }
                Spacer(Modifier.height(6.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    SecondaryButton("Play again", onPlayAgain, Modifier.weight(1f))
                    PrimaryButton("Done", onDone, Modifier.weight(1f))
                }
            }
        }
    }
}
