package com.kinetism.app.ui.demo

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kinetism.app.ui.games.ArmMesh
import com.kinetism.app.ui.games.FIGURE_CAPACITY
import com.kinetism.app.ui.games.GameRenderer
import com.kinetism.app.ui.games.HALF_SHOULDERS
import com.kinetism.app.ui.games.Projector
import com.kinetism.app.ui.games.SCENE_BACKGROUND
import com.kinetism.domain.clinical.Side
import com.kinetism.domain.kinematics.ArmSkeleton
import com.kinetism.domain.kinematics.OrbitCamera
import com.kinetism.domain.math.Vec3
import kotlin.math.PI

private enum class Angle(
    val label: String,
    val yaw: Double,
    val pitch: Double,
) {
    OBLIQUE("Angle", 2.6, 0.2),
    FRONT("Front", PI, 0.05),
    SIDE("Side", PI / 2.0, 0.05),
    BEHIND("Behind", 0.35, 0.25),
}

/**
 * The full body with the arm in [skeleton] (null: no measured arm, so none is drawn). Drag to
 * turn the view. [frame] is read in the draw phase, so a moving arm redraws without
 * recomposing.
 */
@Composable
fun FigureView(
    side: Side,
    skeleton: () -> ArmSkeleton?,
    modifier: Modifier = Modifier,
    height: Dp = 360.dp,
    frame: () -> Long = { 0L },
    overlay: DrawScope.(Projector) -> Unit = {},
) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current.density
    val renderer = remember(measurer, density) { GameRenderer(measurer, density) }
    val projector = remember { Projector() }
    val mesh = remember { ArmMesh(FIGURE_CAPACITY) }
    val camera = remember { OrbitCamera() }
    var angle by remember { mutableIntStateOf(0) }
    var turns by remember { mutableIntStateOf(0) }

    fun apply(a: Angle) {
        camera.yaw = if (a == Angle.FRONT) a.yaw else side.sign * a.yaw
        camera.pitch = a.pitch
        camera.distance = 5.2
        camera.target = Vec3(-side.sign * HALF_SHOULDERS, 0.2, -0.65)
        turns++
    }
    remember(side) {
        apply(Angle.entries[angle])
        side
    }
    Column(modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().height(height).clip(RoundedCornerShape(24.dp)).background(SCENE_BACKGROUND)) {
            Canvas(
                Modifier
                    .fillMaxSize()
                    .semantics { contentDescription = "3D body. Drag to turn the view." }
                    .pointerInput(Unit) {
                        detectDragGestures { change, drag ->
                            change.consume()
                            camera.orbit(-drag.x * 0.008, drag.y * 0.008)
                            turns++
                        }
                    },
            ) {
                turns
                frame()
                projector.setup(camera, size.width, size.height)
                with(renderer) { figure(projector, mesh, skeleton(), side, 1f) }
                overlay(projector)
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Angle.entries.forEachIndexed { i, a ->
                FilterChip(
                    selected = angle == i,
                    onClick = {
                        angle = i
                        apply(a)
                    },
                    label = { Text(a.label) },
                )
            }
        }
    }
}
