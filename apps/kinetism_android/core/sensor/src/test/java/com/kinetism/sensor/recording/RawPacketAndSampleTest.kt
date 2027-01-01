package com.kinetism.sensor.recording

import com.kinetism.domain.math.Quat
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RawPacketAndSampleTest {
    private val good = "0,0,0,1,0.5,0,0,0.5".toByteArray()

    @Test
    fun payloadIsCopiedOnTheWayInAndOut() {
        val input = good.copyOf()
        val packet = RawSensorPacket.received(REC_ID, 0, 10, input)
        input.fill(0)
        assertContentEquals(good, packet.payload)
        val out = packet.payload
        out.fill(7)
        assertContentEquals(good, packet.payload)
        assertNotSame(packet.payload, packet.payload)
        assertEquals(ParseStatus.VALID, packet.parse.status)
    }

    @Test
    fun malformedPayloadsArePreservedWithTheirError() {
        val binary = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x41)
        val notUtf8 = RawSensorPacket.received(REC_ID, 1, 20, binary)
        assertContentEquals(binary, notUtf8.payload)
        assertEquals(PacketParseError(PacketErrorKind.NOT_UTF8), notUtf8.parse.error)

        val short = RawSensorPacket.received(REC_ID, 2, 30, "1,2,3".toByteArray())
        assertEquals("1,2,3", String(short.payload))
        assertEquals(PacketParseError(PacketErrorKind.WRONG_FIELD_COUNT, 3), short.parse.error)

        val nan = RawSensorPacket.received(REC_ID, 3, 40, "1,2,x,4,5,6,7,8".toByteArray())
        assertEquals(PacketParseError(PacketErrorKind.NOT_A_NUMBER, 2), nan.parse.error)

        val none = RawSensorPacket.received(REC_ID, 4, 50, "0,0,0,0,0,0,0,0".toByteArray())
        assertEquals(PacketParseError(PacketErrorKind.NO_ORIENTATION), none.parse.error)

        val empty = RawSensorPacket.received(REC_ID, 5, 60, ByteArray(0))
        assertEquals(0, empty.payloadSize)
        assertEquals(ParseStatus.INVALID, empty.parse.status)
    }

    @Test
    fun parseStatusAndErrorMustAgree() {
        assertFailsWith<IllegalArgumentException> { ParseOutcome(ParseStatus.INVALID) }
        assertFailsWith<IllegalArgumentException> { ParseOutcome(ParseStatus.VALID, PacketParseError(PacketErrorKind.NOT_UTF8)) }
    }

    @Test
    fun invalidCountersAndTimestampsAreRejected() {
        assertFailsWith<IllegalArgumentException> { RawSensorPacket.received(REC_ID, -1, 0, good) }
        assertFailsWith<IllegalArgumentException> { RawSensorPacket.received(REC_ID, 0, -1, good) }
        assertFailsWith<IllegalArgumentException> { AcquisitionTimestamp(-1, TimeBase.SENSOR_MILLIS_SINCE_BOOT) }
        assertFailsWith<IllegalArgumentException> {
            RawSensorPacket(REC_ID, 0, 0, good, ParseOutcome(ParseStatus.VALID), sensorSequence = PerSensor(upper = -5L))
        }
    }

    @Test
    fun packetsComparePayloadByContent() {
        assertEquals(RawSensorPacket.received(REC_ID, 0, 1, good), RawSensorPacket.received(REC_ID, 0, 1, good.copyOf()))
    }

    @Test
    fun sensorTimestampsKeepTheirTimeBase() {
        val p =
            RawSensorPacket(
                REC_ID,
                0,
                1,
                good,
                ParseOutcome(ParseStatus.VALID),
                sensorSequence = PerSensor(10L, 11L),
                acquisition = PerSensor(AcquisitionTimestamp(5, TimeBase.SENSOR_MILLIS_SINCE_BOOT), AcquisitionTimestamp(5000, TimeBase.SENSOR_MICROS_SINCE_BOOT)),
            )
        assertEquals(TimeBase.SENSOR_MICROS_SINCE_BOOT, p.acquisition.forearm?.base)
        assertEquals(10L, p.sensorSequence.upper)
    }

    @Test
    fun wireOrderIsXyzwAndDomainOrderIsWxyz() {
        val wire = WireQuaternion(x = 0.0, y = 0.6, z = 0.0, w = 0.8)
        val q = assertNotNull(wire.normalized())
        assertEquals(0.8, q.w, 1e-12)
        assertEquals(0.6, q.y, 1e-12)
        assertEquals(0.0, q.x, 1e-12)
    }

    private fun <T : Any> assertNotNull(v: T?): T = v ?: error("expected a value")

    private fun sample(
        upper: WireQuaternion?,
        forearm: WireQuaternion?,
        nUpper: Quat? = upper?.normalized(),
        nForearm: Quat? = forearm?.normalized(),
    ) = DecodedSensorSample(REC_ID, 0, 0, 10, PerSensor(upper, forearm), PerSensor(nUpper, nForearm))

    @Test
    fun missingForearmIsNullNotIdentity() {
        val s = sample(WireQuaternion(0.0, 0.0, 0.0, 2.0), null)
        assertNull(s.normalized.forearm)
        assertNull(s.wire.forearm)
        assertEquals(1.0, s.normalized.upper?.w)
    }

    @Test
    fun missingUpperIsNullNotIdentity() {
        val s = sample(null, WireQuaternion(1.0, 0.0, 0.0, 0.0))
        assertNull(s.normalized.upper)
        assertEquals(1.0, s.normalized.forearm?.x)
    }

    @Test
    fun sensorSentAZeroVectorKeepsTheWireValueAndNoOrientation() {
        val s = sample(WireQuaternion(0.0, 0.0, 0.0, 1.0), WireQuaternion(0.0, 0.0, 0.0, 0.0))
        assertEquals(WireQuaternion(0.0, 0.0, 0.0, 0.0), s.wire.forearm)
        assertNull(s.normalized.forearm)
    }

    @Test
    fun normalizedValueMustMatchItsWireValueAndAnOrientationIsRequired() {
        assertFailsWith<IllegalArgumentException> { sample(WireQuaternion(0.0, 0.0, 0.0, 2.0), null, nUpper = Quat(2.0, 0.0, 0.0, 0.0)) }
        assertFailsWith<IllegalArgumentException> { sample(null, null, nUpper = Quat(1.0, 0.0, 0.0, 0.0)) }
        assertFailsWith<IllegalArgumentException> { sample(null, null) }
        assertFailsWith<IllegalArgumentException> { WireQuaternion(Double.NaN, 0.0, 0.0, 1.0) }
    }

    @Test
    fun sampleIndexAndPacketIdMustNotBeNegative() {
        val ok = sample(WireQuaternion(0.0, 0.0, 0.0, 1.0), null)
        assertFailsWith<IllegalArgumentException> { ok.copy(sampleIndex = -1) }
        assertFailsWith<IllegalArgumentException> { ok.copy(packetId = -1) }
        assertFailsWith<IllegalArgumentException> { ok.copy(receivedAtNanos = -1) }
    }

    @Test
    fun synchronizationAndAccuracyDefaultToUnknown() {
        val s = sample(WireQuaternion(0.0, 0.0, 0.0, 1.0), WireQuaternion(0.0, 0.0, 0.0, 1.0))
        assertEquals(SyncStatus.UNKNOWN, s.synchronization.status)
        assertNull(s.synchronization.offsetNanos)
        assertTrue(s.accuracy.isEmpty)
        assertTrue(s.inertial.isEmpty)
        assertFailsWith<IllegalArgumentException> { SensorSynchronization(SyncStatus.UNKNOWN, offsetNanos = 0) }
        assertFailsWith<IllegalArgumentException> { SensorSynchronization(SyncStatus.SYNCHRONIZED, errorBoundNanos = -1) }
    }
}
