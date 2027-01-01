package com.kinetism.sensor.recording

import com.kinetism.domain.math.Quat
import com.kinetism.domain.sensor.FrameError
import com.kinetism.domain.sensor.FrameParser
import com.kinetism.domain.sensor.FrameResult
import com.kinetism.domain.sensor.SensorFrame
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecordingPacketDecoderTest {
    private val decoder = RecordingPacketDecoder(REC_ID)

    private fun decode(
        text: String,
        id: Long = 3,
        at: Long = 77,
    ) = decoder.decode(id, at, text.toByteArray())

    private fun decoded(text: String) = assertIs<DecodeResult.Decoded>(decode(text))

    @Test
    fun validPairKeepsWireAndNormalizedValues() {
        val result = decode("0,0,0,2,0,3,0,4", id = 9, at = 123)
        val d = assertIs<DecodeResult.Decoded>(result)
        assertEquals(REC_ID, d.sample.recordingId)
        assertEquals(9, d.sample.packetId)
        assertEquals(9, d.packet.packetId)
        assertEquals(0, d.sample.sampleIndex)
        assertEquals(123, d.sample.receivedAtNanos)
        assertEquals(ParseStatus.VALID, d.packet.parse.status)
        assertContentEquals("0,0,0,2,0,3,0,4".toByteArray(), d.packet.payload)
        assertEquals(WireQuaternion(0.0, 0.0, 0.0, 2.0), d.sample.wire.upper)
        assertEquals(WireQuaternion(0.0, 3.0, 0.0, 4.0), d.sample.wire.forearm)
    }

    @Test
    fun rawAndNormalizedValuesDiffer() {
        val d = decoded("0,0,0,2,0,3,0,4")
        assertEquals(2.0, d.sample.wire.upper!!.w)
        assertEquals(1.0, d.sample.normalized.upper!!.w, 1e-12)
        assertEquals(4.0, d.sample.wire.forearm!!.w)
        assertEquals(0.8, d.sample.normalized.forearm!!.w, 1e-12)
        assertEquals(0.6, d.sample.normalized.forearm.y, 1e-12)
    }

    @Test
    fun xyzwOnTheWireBecomesWxyzInTheDomain() {
        val d = decoded("0.1,0.2,0.3,0.9,1,0,0,0")
        val wire = d.sample.wire.upper!!
        assertEquals(listOf(0.1, 0.2, 0.3, 0.9), listOf(wire.x, wire.y, wire.z, wire.w))
        val q = d.sample.normalized.upper!!
        val n = Quat(0.9, 0.1, 0.2, 0.3).normalized()!!
        assertEquals(n, q)
        assertEquals(Quat(0.0, 1.0, 0.0, 0.0), d.sample.normalized.forearm)
    }

    @Test
    fun zeroQuaternionKeepsItsNumbersAndHasNoOrientation() {
        val forearmZero = decoded("0,0,0,1,0,0,0,0")
        assertEquals(WireQuaternion(0.0, 0.0, 0.0, 0.0), forearmZero.sample.wire.forearm)
        assertNull(forearmZero.sample.normalized.forearm)
        assertNotNull(forearmZero.sample.normalized.upper)
        val upperZero = decoded("0,0,0,0,0,0,0,1")
        assertEquals(WireQuaternion(0.0, 0.0, 0.0, 0.0), upperZero.sample.wire.upper)
        assertNull(upperZero.sample.normalized.upper)
        assertNotNull(upperZero.sample.normalized.forearm)
    }

    @Test
    fun partialAvailabilityNeverInventsData() {
        val d = decoded("0,0,0,1,0,0,0,0")
        assertTrue(d.sample.acquisition.isEmpty)
        assertTrue(d.sample.sensorSequence.isEmpty)
        assertTrue(d.packet.acquisition.isEmpty)
        assertTrue(d.packet.sensorSequence.isEmpty)
        assertEquals(SensorSynchronization.UNKNOWN, d.sample.synchronization)
        assertTrue(d.sample.accuracy.isEmpty)
        assertTrue(d.sample.inertial.isEmpty)
    }

    @Test
    fun malformedUtf8IsKeptAndNotDecoded() {
        val bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x2C)
        val m = assertIs<DecodeResult.Malformed>(decoder.decode(1, 5, bytes))
        assertContentEquals(bytes, m.packet.payload)
        assertEquals(PacketParseError(PacketErrorKind.NOT_UTF8), m.packet.parse.error)
    }

    @Test
    fun nonFiniteAndNonNumericValuesAreMalformed() {
        for (text in listOf("nan,0,0,1,0,0,0,1", "0,0,0,inf,0,0,0,1", "0,0,0,1,0,0,0,-Infinity", "0,0,x,1,0,0,0,1", "0,0,0,1d,0,0,0,1", "0x1,0,0,1,0,0,0,1", "0,0,0,1,,0,0,1")) {
            val m = assertIs<DecodeResult.Malformed>(decode(text), text)
            assertEquals(PacketErrorKind.NOT_A_NUMBER, m.packet.parse.error!!.kind, text)
            assertContentEquals(text.toByteArray(), m.packet.payload)
        }
    }

    @Test
    fun wrongFieldCountsAreMalformed() {
        for ((text, count) in listOf("" to 1, "1,2,3" to 3, "0,0,0,1,0,0,0,1,0" to 9)) {
            val m = assertIs<DecodeResult.Malformed>(decode(text), text)
            assertEquals(PacketParseError(PacketErrorKind.WRONG_FIELD_COUNT, count), m.packet.parse.error)
        }
    }

    @Test
    fun bothSensorsAbsentIsMalformedAndPreserved() {
        val m = assertIs<DecodeResult.Malformed>(decode("0,0,0,0,0,0,0,0"))
        assertEquals(PacketParseError(PacketErrorKind.NO_ORIENTATION), m.packet.parse.error)
        assertEquals("0,0,0,0,0,0,0,0", String(m.packet.payload))
    }

    @Test
    fun whitespaceAndTrailingNulBytesAreHandledLikeTheParser() {
        val text = " \r\n 0, 0 ,0,2,\t0,3,0,4\u0000\u0000\n"
        val d = decoded(text)
        assertContentEquals(text.toByteArray(), d.packet.payload)
        assertEquals(WireQuaternion(0.0, 0.0, 0.0, 2.0), d.sample.wire.upper)
        assertEquals(WireQuaternion(0.0, 3.0, 0.0, 4.0), d.sample.wire.forearm)
        assertEquals((FrameParser.parse(text) as FrameResult.Ok).frame.forearm, d.sample.normalized.forearm)
    }

    @Test
    fun decoderAgreesWithFrameParserOnValidityAndOrientations() {
        val texts =
            listOf(
                "0,0,0,1,0,0,0,1", "1,2,3,4,5,6,7,8", "0,0,0,0,1,0,0,0", "1e-7,0,0,0,0,0,0,1", "-0.5,0.5,-0.5,0.5,0.1,0.2,0.3,0.4",
                "1,2", "a,b,c,d,e,f,g,h", "0,0,0,0,0,0,0,0", "1e400,0,0,1,0,0,0,1", "+1,.5,5.,1e2,0,0,0,1",
            )
        for (text in texts) {
            val parsed = FrameParser.parse(text)
            when (val r = decode(text)) {
                is DecodeResult.Decoded -> {
                    val frame = (parsed as FrameResult.Ok).frame
                    assertEquals(frame, SensorFrame(r.sample.normalized.upper, r.sample.normalized.forearm), text)
                }
                is DecodeResult.Malformed -> assertIs<FrameResult.Err>(parsed, text)
                is DecodeResult.Inconsistent -> error("unexpected inconsistency for $text")
            }
        }
    }

    @Test
    fun disagreementWithTheParserIsReportedNotHidden() {
        val text = "0,0,0,1,0,0,0,1"
        val parserSaysForearmAbsent = RecordingPacketDecoder(REC_ID) { FrameResult.Ok(SensorFrame(Quat(1.0, 0.0, 0.0, 0.0), null)) }
        val presence = assertIs<DecodeResult.Inconsistent>(parserSaysForearmAbsent.decode(0, 1, text.toByteArray()))
        assertEquals(DecoderInconsistency.ORIENTATION_PRESENCE_MISMATCH, presence.problem)
        assertContentEquals(text.toByteArray(), presence.packet.payload)

        val differentValue = RecordingPacketDecoder(REC_ID) { FrameResult.Ok(SensorFrame(Quat(0.0, 1.0, 0.0, 0.0), Quat(1.0, 0.0, 0.0, 0.0))) }
        assertEquals(DecoderInconsistency.NORMALIZED_VALUE_MISMATCH, assertIs<DecodeResult.Inconsistent>(differentValue.decode(0, 1, text.toByteArray())).problem)

        val unreadable = RecordingPacketDecoder(REC_ID) { FrameResult.Ok(SensorFrame(Quat(1.0, 0.0, 0.0, 0.0), null)) }
        assertEquals(DecoderInconsistency.RAW_VALUES_UNREADABLE, assertIs<DecodeResult.Inconsistent>(unreadable.decode(0, 1, "1,2,3".toByteArray())).problem)
    }

    @Test
    fun parserRejectionIsAuthoritative() {
        val rejecting = RecordingPacketDecoder(REC_ID) { FrameResult.Err(FrameError.NoOrientation) }
        assertIs<DecodeResult.Malformed>(rejecting.decode(0, 1, "0,0,0,1,0,0,0,1".toByteArray()))
    }

    @Test
    fun decoderKeepsNoStateSoItCanRunOffTheCallbackThread() {
        val bytes = "0,0,0,1,0,0,0,1".toByteArray()
        val results = (0L until 4).map { decoder.decode(it, it * 10, bytes) }
        assertEquals(listOf(0L, 1L, 2L, 3L), results.map { it.packet.packetId })
        bytes.fill(0)
        assertEquals("0,0,0,1,0,0,0,1", String(results[0].packet.payload))
    }
}
