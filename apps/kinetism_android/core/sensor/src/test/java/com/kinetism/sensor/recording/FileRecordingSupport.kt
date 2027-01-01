package com.kinetism.sensor.recording

import com.kinetism.domain.clinical.Movement
import com.kinetism.domain.sensor.Source
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.util.Base64
import java.util.Locale
import java.util.UUID
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/** SYNTHETIC elbow flexion: the upper arm rests, the forearm flexes 5..130 degrees about x, 5 s per repetition. */
internal fun elbowFlexionPayload(
    index: Int,
    periodMillis: Long = 20,
): ByteArray {
    val seconds = index * periodMillis / 1000.0
    val flexion = Math.toRadians(5 + 125 * (1 - cos(2 * PI * seconds / 5)) / 2)
    val sway = Math.toRadians(2 * sin(2 * PI * seconds / 5))

    fun aboutX(angle: Double) = String.format(Locale.US, "%.6f,0.000000,0.000000,%.6f", sin(angle / 2), cos(angle / 2))
    return "${aboutX(sway)},${aboutX(sway + flexion)}".toByteArray()
}

internal fun engineeringMetadata() = syntheticMetadata().copy(sensorSource = Source.SIMULATOR)

/** What the sample generator records: only the facts its trajectory defines. */
internal fun syntheticElbowFlexionMetadata() = engineeringMetadata().copy(
    movement = Movement.ELBOW_FLEXION,
    exerciseId = ref("synthetic-elbow-flexion-v1"),
)

internal data class FileRun(
    val summary: RecordingSummary,
    val directory: File,
    val payloads: List<ByteArray>,
)

/** Records [notifications] synthetic payloads at a steady virtual-time rate, then releases the engine. */
internal suspend fun TestScope.recordSynthetic(
    root: File,
    notifications: Int,
    periodMillis: Long = 20,
    newId: () -> UUID = idGenerator(),
    metadata: RecordingMetadata = engineeringMetadata(),
    events: Boolean = false,
): FileRun {
    val sink = FileRecordingSink(root)
    val config = RecordingEngineConfig(closeTimeoutMillis = FileRecordingSink.CLOSE_TIMEOUT_MILLIS)
    val engine = RecordingEngine(backgroundScope, SchedulerClock(testScheduler), config, newId, laneFactory = { StandardTestDispatcher(testScheduler) })
    assertIs<StartResult.Started>(engine.start(metadata, OWNER, sink))
    if (events) engine.recordEvent(RecordingEventType.EXERCISE_STARTED)
    val payloads = List(notifications) { elbowFlexionPayload(it, periodMillis) }
    val perRepetition = (5_000 / periodMillis).toInt()
    payloads.forEachIndexed { i, payload ->
        if (events && i % perRepetition == 0) {
            engine.recordEvent(RecordingEventType.MOVEMENT_CUE)
            engine.recordEvent(RecordingEventType.REPETITION_STARTED, repetitionIndex = i / perRepetition)
        }
        check(engine.submit(payload) == SubmitResult.ACCEPTED)
        delay(periodMillis)
        if (events && i % perRepetition == perRepetition - 1) {
            engine.recordEvent(RecordingEventType.REPETITION_COMPLETED, repetitionIndex = i / perRepetition)
        }
    }
    if (events) engine.recordEvent(RecordingEventType.EXERCISE_COMPLETED)
    val summary = assertNotNull(engine.stop())
    engine.release()
    return FileRun(summary, assertNotNull(sink.directory), payloads)
}

/** Reads a CSV file whose fields never contain commas or quotes, as column name to value. */
internal fun File.csv(name: String): List<Map<String, String>> {
    val lines = File(this, name).readLines()
    val header = lines.first().split(",")
    return lines.drop(1).map { header.zip(it.split(",")).toMap() }
}

internal fun File.jsonObject(name: String): JsonObject = Json.parseToJsonElement(File(this, name).readText()).jsonObject

internal fun File.decodedPayloads(): List<ByteArray> = csv(RecordingFiles.PACKETS).map { Base64.getDecoder().decode(it.getValue("payload_base64")) }

internal fun File.printSizes(
    label: String,
    notifications: Int,
) {
    println("SIZES $label")
    val all = RecordingFiles.CHECKSUMMED + RecordingFiles.CHECKSUMS
    all.forEach { println("  $it ${File(this, it).length()}") }
    val total = listFiles().orEmpty().sumOf { it.length() }
    println("  total $total, per notification ${total.toDouble() / notifications}")
}
