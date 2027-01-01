@file:OptIn(ExperimentalCoroutinesApi::class)

package com.kinetism.sensor.recording

import com.kinetism.domain.math.Quat
import com.kinetism.domain.sensor.FrameResult
import com.kinetism.domain.sensor.SensorFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FileRecordingSinkFailureTest {
    @get:Rule val folder = TemporaryFolder()

    private val ids = idGenerator()

    private enum class Fault { WRITE, SYNC, CLOSE }

    /** Fails [fault] on the file [name] once armed. */
    private class FaultyFiles(
        private val name: String,
        private val fault: Fault,
    ) : SinkFiles {
        @Volatile var armed = false

        override fun append(file: File): SinkFile {
            val real = SinkFiles.DEFAULT.append(file)
            fun hit(f: Fault) = armed && fault == f && file.name.startsWith(name)
            return object : SinkFile {
                override fun write(bytes: ByteArray) {
                    if (hit(Fault.WRITE)) throw IOException("No space left on device")
                    real.write(bytes)
                }

                override fun sync() {
                    if (hit(Fault.SYNC)) throw IOException("sync failed")
                    real.sync()
                }

                override fun close() {
                    real.close()
                    if (hit(Fault.CLOSE)) throw IOException("close failed")
                }
            }
        }
    }

    private fun sink(
        files: SinkFiles = SinkFiles.DEFAULT,
        free: Long = Long.MAX_VALUE,
    ) = FileRecordingSink(folder.root, files) { free }

    private fun TestScope.engine(decoderFor: (UUID) -> RecordingPacketDecoder = { RecordingPacketDecoder(it) }) = RecordingEngine(backgroundScope, SchedulerClock(testScheduler), newRecordingId = ids, decoderFor = decoderFor, laneFactory = { StandardTestDispatcher(testScheduler) })

    private val FileRecordingSink.marker get() = File(directory!!, RecordingFiles.INCOMPLETE)

    private fun File.lifecycle(field: String) = jsonObject(RecordingFiles.MANIFEST).getValue("lifecycle").jsonObject.getValue(field).jsonPrimitive.content

    private fun VerificationReport.kinds() = problems.map { it.kind }.toSet()

    private suspend fun TestScope.completed(payload: ByteArray = PAIR): File {
        val sink = sink()
        val e = engine()
        assertIs<StartResult.Started>(e.start(engineeringMetadata(), OWNER, sink))
        e.submit(payload)
        assertEquals(RecordingState.COMPLETED, assertNotNull(e.stop()).state)
        return sink.directory!!
    }

    @Test
    fun markerExistsWhileRecordingAndIsRemovedOnSuccess() = runTest {
        val sink = sink()
        val e = engine()
        e.start(engineeringMetadata(), OWNER, sink)
        assertTrue(sink.marker.isFile)
        assertEquals(setOf(VerificationProblemKind.INCOMPLETE, VerificationProblemKind.MISSING_FILE), RecordingVerifier.verify(sink.directory!!).kinds())
        e.stop()
        assertFalse(sink.marker.exists())
    }

    @Test
    fun rowsReachTheFileAfterOneSecondWithoutAnEvent() = runTest {
        val sink = sink()
        val e = engine()
        e.start(engineeringMetadata(), OWNER, sink)
        repeat(60) {
            e.submit(PAIR)
            delay(20)
        }
        assertTrue(sink.directory!!.csv(RecordingFiles.PACKETS).size >= 50)
        e.stop()
    }

    @Test
    fun existingRecordingIsNeverOverwritten() = runTest {
        val directory = completed()
        val before = directory.listFiles()!!.associate { it.name to RecordingVerifier.sha256(it) }
        val same = RecordingEngine(backgroundScope, newRecordingId = { UUID.fromString(directory.name) }, laneFactory = { StandardTestDispatcher(testScheduler) })
        val result = same.start(engineeringMetadata(), OWNER, sink())
        assertEquals(StartRejection.SINK_OPEN_FAILED, assertIs<StartResult.Rejected>(result).reason)
        assertEquals(before, directory.listFiles()!!.associate { it.name to RecordingVerifier.sha256(it) })
    }

    @Test
    fun accountsGetSeparateDirectoriesAndHostileReferencesStayInside() = runTest {
        val directories = listOf("acct-a", "acct-b", "../../etc", "person@example.com").map { account ->
            val sink = sink()
            val e = engine()
            e.start(engineeringMetadata(), RecordingOwnership(account), sink)
            e.stop()
            sink.directory!!
        }
        val owners = directories.map { it.parentFile!! }
        assertEquals(4, owners.toSet().size)
        owners.forEach {
            assertTrue(it.name.matches(Regex("[0-9a-f]{32}")))
            assertEquals(File(folder.root, RecordingFiles.DIRECTORY).canonicalFile, it.canonicalFile.parentFile)
        }
    }

    @Test
    fun startFailuresLeaveNothingBehind() = runTest {
        val blockedRoot = folder.newFile("not-a-directory")
        val writeFailure = FaultyFiles(RecordingFiles.EVENTS, Fault.WRITE).apply { armed = true }
        val closeFailure = FaultyFiles(RecordingFiles.MANIFEST, Fault.CLOSE).apply { armed = true }
        listOf(FileRecordingSink(blockedRoot), sink(free = 0), sink(writeFailure), sink(closeFailure)).forEach { sink ->
            val result = engine().start(engineeringMetadata(), OWNER, sink)
            assertEquals(StartRejection.SINK_OPEN_FAILED, assertIs<StartResult.Rejected>(result).reason)
        }
        assertTrue(File(folder.root, RecordingFiles.DIRECTORY).walk().none { it.isFile })
    }

    private suspend fun TestScope.failingRun(
        name: String,
        fault: Fault,
    ): Pair<RecordingSummary, FileRecordingSink> {
        val files = FaultyFiles(name, fault)
        val sink = sink(files)
        val e = engine()
        assertIs<StartResult.Started>(e.start(engineeringMetadata(), OWNER, sink))
        files.armed = true
        repeat(100) {
            e.submit(PAIR)
            delay(20)
        }
        val summary = e.stop() ?: assertNotNull(e.lastSummary.value)
        return summary to sink
    }

    @Test
    fun writeFailureKeepsTheMarkerAndClaimsOnlyPersistedRows() = runTest {
        val (summary, sink) = failingRun(RecordingFiles.SAMPLES, Fault.WRITE)
        assertEquals(RecordingState.FAILED, summary.state)
        assertTrue(sink.marker.isFile)
        val directory = sink.directory!!
        assertEquals("FAILED", directory.lifecycle("state"))
        val persisted = directory.jsonObject(RecordingFiles.QUALITY).getValue("persisted").jsonObject
        assertEquals(directory.csv(RecordingFiles.SAMPLES).size.toString(), persisted.getValue("samples").jsonPrimitive.content)
        assertEquals(directory.csv(RecordingFiles.PACKETS).size.toString(), persisted.getValue("packets").jsonPrimitive.content)
        assertFalse(File(directory, RecordingFiles.CHECKSUMS).exists())
    }

    @Test
    fun flushAndCloseFailuresAreNeverReportedAsSuccess() = runTest {
        for ((name, fault) in listOf(RecordingFiles.PACKETS to Fault.SYNC, RecordingFiles.PACKETS to Fault.CLOSE, RecordingFiles.QUALITY to Fault.CLOSE, RecordingFiles.CHECKSUMS to Fault.WRITE)) {
            val (summary, sink) = failingRun(name, fault)
            assertEquals(RecordingState.FAILED, summary.state, "$name $fault")
            assertTrue(sink.marker.isFile, "$name $fault")
            assertFalse(RecordingVerifier.verify(sink.directory!!).isValid)
        }
    }

    @Test
    fun stuckFinalizationKeepsTheMarkerEvenAfterItReturns() = runBlocking {
        val release = CountDownLatch(1)
        val files = SinkFiles { file ->
            if (file.name.startsWith(RecordingFiles.CHECKSUMS)) release.await()
            SinkFiles.DEFAULT.append(file)
        }
        val sink = sink(files)
        val e = RecordingEngine(CoroutineScope(coroutineContext), config = RecordingEngineConfig(closeTimeoutMillis = 200))
        try {
            e.start(engineeringMetadata(), OWNER, sink)
            e.submit(PAIR)
            assertEquals(RecordingState.FAILED, assertNotNull(e.stop()).state)
        } finally {
            release.countDown()
        }
        withTimeout(5_000) { while (e.abandonedOutputs > 0) delay(10) }
        assertTrue(sink.marker.isFile)
        e.release()
    }

    @Test
    fun interruptionIsPreservedAndStaysIncomplete() = runTest {
        val sink = sink()
        val e = engine()
        e.start(engineeringMetadata(), OWNER, sink)
        repeat(3) { e.submit(PAIR) }
        e.interrupt(EventReason.APP_BACKGROUNDED)
        val directory = sink.directory!!
        assertEquals("INTERRUPTED", directory.lifecycle("state"))
        assertEquals("APP_BACKGROUNDED", directory.lifecycle("interruptionReason"))
        assertEquals(setOf(VerificationProblemKind.INCOMPLETE), RecordingVerifier.verify(directory).kinds())
        assertEquals(3, directory.csv(RecordingFiles.PACKETS).size)
    }

    @Test
    fun withdrawalAndExpiryBlockExport() = runTest {
        val losses = mapOf(
            "AUTHORIZATION_WITHDRAWN" to currentAuth(status = AuthorizationStatus.WITHDRAWN),
            "AUTHORIZATION_EXPIRED" to currentAuth(expires = 1),
        )
        for ((reason, lost) in losses) {
            val sink = sink()
            val e = engine()
            assertIs<StartResult.Started>(e.start(researchMetadata(), OWNER, sink, currentAuth()))
            e.submit(PAIR)
            delay(20)
            e.updateAuthorization(lost)
            delay(20)
            val directory = sink.directory!!
            assertTrue(sink.marker.isFile)
            assertEquals(reason, directory.jsonObject(RecordingFiles.MANIFEST).getValue("exportBlockedReason").jsonPrimitive.content)
            assertEquals(1, directory.csv(RecordingFiles.PACKETS).size)
        }
    }

    @Test
    fun malformedAndMissingValuesAreKeptAsTheyAre() = runTest {
        val sink = sink()
        val e = engine()
        e.start(engineeringMetadata(), OWNER, sink)
        val malformed = byteArrayOf(0, -1, ','.code.toByte(), '\n'.code.toByte(), '"'.code.toByte(), 0x7f)
        e.submit(malformed)
        e.submit("0,0,0,2,0,0,0,0".toByteArray())
        e.submit("0,0,0,0,1,2,3,4".toByteArray())
        e.stop()
        val directory = sink.directory!!
        assertContentEquals(malformed, directory.decodedPayloads()[0])
        assertEquals("INVALID", directory.csv(RecordingFiles.PACKETS)[0]["parse_status"])
        val (upperOnly, forearmOnly) = directory.csv(RecordingFiles.SAMPLES)

        assertEquals("2.0", upperOnly["upper_wire_w"])
        assertEquals("1.0", upperOnly["upper_norm_w"])
        assertEquals("0.0", upperOnly["forearm_wire_w"])
        assertEquals("", upperOnly["forearm_norm_w"])
        assertEquals("false", upperOnly["forearm_orientation_available"])
        assertEquals("", upperOnly["upper_sequence"])
        assertEquals("", upperOnly["forearm_accel_x"])
        assertEquals("UNKNOWN", upperOnly["sync_status"])

        assertEquals(listOf("1.0", "2.0", "3.0", "4.0"), listOf("x", "y", "z", "w").map { forearmOnly["forearm_wire_$it"] })
        val unit = Quat(4.0, 1.0, 2.0, 3.0).normalized()!!
        assertEquals(listOf(unit.x, unit.y, unit.z, unit.w).map { "$it" }, listOf("x", "y", "z", "w").map { forearmOnly["forearm_norm_$it"] })
        assertEquals("", forearmOnly["upper_norm_x"])
    }

    @Test
    fun inconsistencyReasonIsStored() = runTest {
        val disagreeing = { id: UUID -> RecordingPacketDecoder(id) { FrameResult.Ok(SensorFrame(Quat(1.0, 0.0, 0.0, 0.0), null)) } }
        val sink = sink()
        val e = engine(disagreeing)
        e.start(engineeringMetadata(), OWNER, sink)
        e.submit(PAIR)
        e.stop()
        assertEquals("ORIENTATION_PRESENCE_MISMATCH", sink.directory!!.csv(RecordingFiles.PACKETS).single()["inconsistency"])
    }

    @Test
    fun eventsKeepTheirOrder() = runTest {
        val run = recordSynthetic(folder.root, 500, events = true)
        val events = run.directory.csv(RecordingFiles.EVENTS)
        assertEquals(events.indices.map { "$it" }, events.map { it["event_index"] })
        assertEquals("RECORDING_STARTED", events.first()["event_type"])
        assertEquals("RECORDING_STOPPED", events.last()["event_type"])
        val times = events.map { it.getValue("time_ns").toLong() }
        assertEquals(times.sorted(), times)
    }

    @Test
    fun verificationDetectsChanges() = runTest {
        fun damaged(change: (File) -> Unit): Set<VerificationProblemKind> = RecordingVerifier.verify(copyOfSource().also(change)).kinds()
        source = completed()
        assertTrue(RecordingVerifier.verify(source).isValid)
        assertEquals(setOf(VerificationProblemKind.MODIFIED_FILE), damaged { File(it, RecordingFiles.QUALITY).appendText(" ") })
        assertEquals(setOf(VerificationProblemKind.MISSING_FILE), damaged { File(it, RecordingFiles.SAMPLES).delete() })
        assertTrue(VerificationProblemKind.UNEXPECTED_PATH in damaged { File(it, RecordingFiles.CHECKSUMS).appendText("${"0".repeat(64)}  ../secret\n") })
        assertTrue(VerificationProblemKind.INVALID_CHECKSUM_ENTRY in damaged { File(it, RecordingFiles.CHECKSUMS).writeText("nonsense\n") })
        assertTrue(VerificationProblemKind.ID_MISMATCH in damaged { File(it, RecordingFiles.PACKETS).appendText("other,row\n") })
        assertTrue(VerificationProblemKind.PARTIAL_ROW in damaged { File(it, RecordingFiles.PACKETS).appendText(it.name) })
        assertEquals(setOf(VerificationProblemKind.UNEXPECTED_FILE), damaged { File(it, "extra").writeText("") })
    }

    private lateinit var source: File
    private var copies = 0

    private fun copyOfSource(): File = File(folder.newFolder("copy${copies++}"), source.name).also { source.copyRecursively(it) }

    @Test
    fun sinkRefusesReuse() = runTest {
        val sink = sink()
        val e = engine()
        e.start(engineeringMetadata(), OWNER, sink)
        val summary = assertNotNull(e.stop())
        assertFailsWith<IllegalStateException> { sink.close(summary) }
        assertFailsWith<IllegalStateException> { sink.open(summary.record) }
    }
}
