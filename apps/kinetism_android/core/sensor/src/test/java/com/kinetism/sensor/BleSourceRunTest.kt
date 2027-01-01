@file:OptIn(ExperimentalCoroutinesApi::class)

package com.kinetism.sensor

import com.kinetism.domain.sensor.LinkState
import com.kinetism.domain.sensor.SensorLink
import com.kinetism.domain.sensor.Source
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A Bluetooth run that is replaced while it still executes. The GATT attempt is a test double:
 * the real one restarts the source from the main thread, here the old attempt does it itself,
 * which gives the same order of events every time.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BleSourceRunTest {
    private val link = SensorLink().apply { reset(Source.BLUETOOTH, LinkState.Scanning) }
    private val released = mutableListOf<String>()
    private val reported = mutableListOf<ByteArray>()

    private val links =
        object : BleLinks {
            override fun connected() = 1L

            override fun notification(
                link: Long,
                bytes: ByteArray,
            ) = reported.add(bytes)

            override fun lost(link: Long) = Unit
        }

    private fun TestScope.source() = BleSource(RuntimeEnvironment.getApplication(), link, CoroutineScope(StandardTestDispatcher(testScheduler)))

    /** The first run is replaced mid-attempt and then ends as [end]; the second connects and stays. */
    private fun TestScope.replaceDuringAttempt(end: BleSource.SessionEnd): BleSource {
        val ble = source()
        var runs = 0
        ble.connect = { run, _ ->
            val name = if (runs++ == 0) "old" else "new"
            run.own { released += name }
            if (name == "old") {
                ble.start(links)
                runCurrent()
                end
            } else {
                run.publish(LinkState.Streaming("new"))
                awaitCancellation()
            }
        }
        ble.start(links)
        runCurrent()
        return ble
    }

    @Test
    fun anOldFailureAfterANewSuccessChangesNothing() = runTest {
        val ble = replaceDuringAttempt(BleSource.SessionEnd.Failed("old failure"))
        assertEquals(LinkState.Streaming("new"), link.state())
        // Only the old client was freed, by the restart itself.
        assertEquals(listOf("old"), released)
        ble.stop()
        assertEquals(listOf("old", "new"), released)
    }

    @Test
    fun anOldDropNeitherRetriesNorFreesTheNewClient() = runTest {
        val ble = replaceDuringAttempt(BleSource.SessionEnd.Dropped("old drop"))
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(LinkState.Streaming("new"), link.state())
        assertEquals(listOf("old"), released)
        ble.stop()
    }

    @Test
    fun aReplacedRunCannotPublishTakeAClientOrDeliverData() = runTest {
        val ble = source()
        val seen = mutableListOf<BleSource.Run>()
        ble.connect = { run, _ ->
            seen += run
            awaitCancellation()
        }
        ble.start(links)
        runCurrent()
        ble.start(links)
        runCurrent()
        val (old, new) = seen
        old.publish(LinkState.Error("stale"))
        assertFalse(old.own { released += "orphan" })
        old.deliver("0,0,0,1,0,0,0,1".toByteArray(), "Physio_A", links, 1)
        assertEquals(LinkState.Scanning, link.state())
        assertTrue(link.drain().isEmpty() && reported.isEmpty())
        assertNull(link.lastNotificationAgeNanos(), "a replaced run refreshes no diagnostic")
        new.deliver("0,0,0,1,0,0,0,1".toByteArray(), "Physio_A", links, 1)
        assertEquals(1, link.drain().size)
        assertEquals(1, reported.size)
        ble.stop()
        new.publish(LinkState.Error("after stop"))
        assertEquals(LinkState.Streaming("Physio_A"), link.state())
    }

    @Test
    fun theCurrentRunStillRetriesAFewTimesAndThenGivesUp() = runTest {
        val ble = source()
        var attempts = 0
        ble.connect = { run, _ ->
            attempts++
            run.own { released += "client" }
            BleSource.SessionEnd.Dropped("Sensor disconnected")
        }
        ble.start(links)
        runCurrent()
        assertEquals(LinkState.Reconnecting("Sensor disconnected - retry 1/5"), link.state())
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1 + BleSource.MAX_RECONNECTS, attempts)
        assertEquals(attempts, released.size)
        assertEquals(LinkState.Error("Sensor disconnected"), link.state())
    }
}
