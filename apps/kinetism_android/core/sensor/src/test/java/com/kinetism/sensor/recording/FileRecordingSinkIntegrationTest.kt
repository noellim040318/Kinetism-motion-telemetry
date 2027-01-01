@file:OptIn(ExperimentalCoroutinesApi::class)

package com.kinetism.sensor.recording

import com.kinetism.domain.clinical.Side
import com.kinetism.domain.game.pnf3d.Assistance
import com.kinetism.domain.math.Quat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Real files on the JVM's filesystem, written by the real engine and sink. They say nothing about
 * an Android device's storage speed, filesystem or Bluetooth.
 */
class FileRecordingSinkIntegrationTest {
    @get:Rule val folder = TemporaryFolder()

    private suspend fun kotlinx.coroutines.test.TestScope.check(
        notifications: Int,
        label: String,
    ) {
        val run = recordSynthetic(folder.root, notifications)
        val dir = run.directory
        val stats = run.summary.stats
        val n = notifications.toLong()

        assertEquals(RecordingState.COMPLETED, run.summary.state)
        assertEquals(n, stats.received)
        assertEquals(n, stats.decoded)
        assertEquals(n, stats.bothSensorFrames)
        assertEquals(0, stats.bufferDrops + stats.malformed + stats.inconsistent + stats.outputErrors + stats.unprocessed)
        assertTrue(stats.fullyAccounted)

        val report = RecordingVerifier.verify(dir)
        assertTrue(report.isValid, report.problems.toString())
        assertEquals(n, report.rows[RecordingFiles.PACKETS])
        assertEquals(n, report.rows[RecordingFiles.SAMPLES])
        assertEquals((RecordingFiles.CHECKSUMMED + RecordingFiles.CHECKSUMS).toSet(), dir.list()!!.toSet())

        val payloads = dir.decodedPayloads()
        assertEquals(notifications, payloads.size)
        run.payloads.zip(payloads).forEach { (sent, stored) -> assertContentEquals(sent, stored) }
        val persisted = dir.jsonObject(RecordingFiles.QUALITY).getValue("persisted").jsonObject
        assertEquals("$n", persisted.getValue("packets").jsonPrimitive.content)
        assertEquals("$n", persisted.getValue("samples").jsonPrimitive.content)
        dir.printSizes(label, notifications)
    }

    @Test
    fun thirtySecondsOfElbowFlexionAt50Hz() = runTest { check(1_500, "30 s at 50 Hz") }

    @Test
    fun tenMinutesAt50Hz() = runTest { check(30_000, "10 min at 50 Hz") }

    @Test
    fun realDispatcherRecordingIsReadableAfterRelease() = runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(coroutineContext)
        val engine = RecordingEngine(scope, config = RecordingEngineConfig(closeTimeoutMillis = FileRecordingSink.CLOSE_TIMEOUT_MILLIS))
        val sink = FileRecordingSink(folder.root)
        engine.start(engineeringMetadata(), OWNER, sink)
        repeat(300) {
            assertEquals(SubmitResult.ACCEPTED, engine.submit(elbowFlexionPayload(it)))
            if (it % 50 == 49) delay(20)
        }
        val summary = assertNotNull(engine.stop())
        engine.release()
        assertEquals(RecordingState.COMPLETED, summary.state)
        assertTrue(RecordingVerifier.verify(sink.directory!!).isValid)
        assertEquals(300, sink.directory!!.csv(RecordingFiles.SAMPLES).size)
    }

    @Test
    fun consecutiveRecordingsStayIndependent() = runTest {
        val ids = idGenerator()
        val first = recordSynthetic(folder.root, 60, newId = ids)
        val before = first.directory.listFiles()!!.associate { it.name to RecordingVerifier.sha256(it) }
        val second = recordSynthetic(folder.root, 90, newId = ids)
        assertNotEquals(first.directory, second.directory)
        assertEquals(before, first.directory.listFiles()!!.associate { it.name to RecordingVerifier.sha256(it) })
        assertEquals(90, second.directory.csv(RecordingFiles.PACKETS).size)
        assertTrue(RecordingVerifier.verify(first.directory).isValid && RecordingVerifier.verify(second.directory).isValid)
    }

    @Test
    fun manifestKeepsSyntheticOriginAndNoOwnerIdentity() = runTest {
        val run = recordSynthetic(folder.root, 10)
        val manifest = run.directory.jsonObject(RecordingFiles.MANIFEST)
        assertEquals("true", manifest.getValue("synthetic").jsonPrimitive.content)
        assertEquals("SYNTHETIC", manifest.getValue("dataOrigin").jsonPrimitive.content)
        assertEquals("SIMULATOR", manifest.getValue("sensorSource").jsonPrimitive.content)
        assertEquals("null", manifest.getValue("firmwareVersion").toString())
        assertEquals("null", manifest.getValue("participantRef").toString())
        val owner = run.directory.parentFile!!.name
        assertTrue(owner.matches(Regex("[0-9a-f]{32}")))
        run.directory.listFiles()!!.forEach {
            val text = it.readText()
            assertFalse(OWNER.ownerAccountRef in text || owner in text || "consent" in text, it.name)
        }
    }

    @Test
    fun syntheticSampleManifestIdentifiesElbowFlexion() = runTest {
        val run = recordSynthetic(folder.root, 10, metadata = syntheticElbowFlexionMetadata())
        val manifest = run.directory.jsonObject(RecordingFiles.MANIFEST)
        fun text(key: String) = manifest.getValue(key).jsonPrimitive.content

        assertEquals("ELBOW_FLEXION", text("movement"))
        assertEquals("synthetic-elbow-flexion-v1", text("exerciseId"))
        assertEquals("SYNTHETIC", text("dataOrigin"))
        assertEquals("SIMULATOR", text("sensorSource"))
        listOf("side", "movementType", "gravity", "assistance", "participantRef", "calibration").forEach {
            assertEquals("null", manifest.getValue(it).toString(), it)
        }
    }

    @Test
    fun callerMetadataReachesTheManifestUnchanged() = runTest {
        val parent = UUID.fromString("20000000-0000-4000-8000-000000000002")
        val metadata = syntheticElbowFlexionMetadata().copy(
            parentSessionId = parent,
            side = Side.LEFT,
            movementType = MovementType.PASSIVE,
            gravity = GravityCondition.GRAVITY_ELIMINATED,
            assistance = Assistance.GUIDE,
            calibrationRef = ref("cal-1"),
            calibration = CalibrationSnapshot(ref("cal-1"), Quat(1.0, 0.0, 0.0, 0.0), null, 1_699_000_000_000),
            firmwareVersion = ref("fw-2.1"),
        )
        val manifest = recordSynthetic(folder.root, 10, metadata = metadata).directory.jsonObject(RecordingFiles.MANIFEST)
        val expected = mapOf(
            "parentSessionId" to "$parent",
            "trigger" to "MANUAL_RESEARCH",
            "purpose" to "ENGINEERING",
            "movement" to "ELBOW_FLEXION",
            "exerciseId" to "synthetic-elbow-flexion-v1",
            "side" to "LEFT",
            "movementType" to "PASSIVE",
            "gravity" to "GRAVITY_ELIMINATED",
            "assistance" to "GUIDE",
            "calibrationRef" to "cal-1",
            "protocolVersion" to metadata.protocolVersion,
            "appVersion" to "0.6.0.0",
            "firmwareVersion" to "fw-2.1",
        )
        expected.forEach { (key, value) -> assertEquals(value, manifest.getValue(key).jsonPrimitive.content, key) }
        val calibration = manifest.getValue("calibration").jsonObject
        assertEquals("cal-1", calibration.getValue("reference").jsonPrimitive.content)
        assertEquals("1699000000000", calibration.getValue("capturedAtUtcMillis").jsonPrimitive.content)
        assertEquals("1.0", calibration.getValue("upperOffset").jsonObject.getValue("w").jsonPrimitive.content)
        assertEquals("null", calibration.getValue("forearmOffset").toString())
    }

    @Test
    fun numbersDoNotFollowTheDefaultLocale() = runTest {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            val run = recordSyntheticWithLocaleIndependentPayloads()
            val row = run.directory.csv(RecordingFiles.SAMPLES).first()
            assertEquals("1.0", row["upper_wire_w"])
            assertEquals("0.5", row["upper_wire_x"])
            assertEquals(SAMPLE_HEADER.size, File(run.directory, RecordingFiles.SAMPLES).readLines()[1].split(",").size)
            assertTrue(RecordingVerifier.verify(run.directory).isValid)
        } finally {
            Locale.setDefault(previous)
        }
    }

    private suspend fun kotlinx.coroutines.test.TestScope.recordSyntheticWithLocaleIndependentPayloads(): FileRun {
        val sink = FileRecordingSink(folder.root)
        val engine = RecordingEngine(backgroundScope, SchedulerClock(testScheduler), newRecordingId = idGenerator(), laneFactory = { kotlinx.coroutines.test.StandardTestDispatcher(testScheduler) })
        engine.start(engineeringMetadata(), OWNER, sink)
        engine.submit("0.5,0,0,1,0,0,0,1".toByteArray())
        return FileRun(assertNotNull(engine.stop()), sink.directory!!, emptyList())
    }
}
