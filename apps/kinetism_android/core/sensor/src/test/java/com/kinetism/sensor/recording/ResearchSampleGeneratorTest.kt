@file:OptIn(ExperimentalCoroutinesApi::class)

package com.kinetism.sensor.recording

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertTrue

/** Developer tool, not a check: writes one SYNTHETIC recording to keep. Skipped without `-PresearchSample`. */
class ResearchSampleGeneratorTest {
    @Test
    fun writeSyntheticElbowFlexionSample() = runTest {
        val root = System.getProperty("kinetism.sampleDir")
        assumeTrue("run with -PresearchSample", root != null)
        val run = recordSynthetic(File(root!!), 1_500, newId = UUID::randomUUID, metadata = syntheticElbowFlexionMetadata(), events = true)
        assertTrue(RecordingVerifier.verify(run.directory).isValid)
        run.directory.printSizes("SYNTHETIC sample with exercise events", 1_500)
        println("SYNTHETIC sample: ${run.directory.absolutePath}")
    }
}
