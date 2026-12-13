package com.hyper.podsrx.protocol

import kotlin.test.*

/**
 * Wire format verified against macOS ARM64 bluetoothd: after the ordinary AACP header the
 * envelope is opcode, a zero byte, the payload length as UInt16LE and then the payload.
 */
class AdaptiveVolumeProtocolTest {
    // 1, media 56%, telephony 53%, voice 56%, ramp up 100 ms, ramp down 100 ms.
    private val adaptiveGolden = byteArrayOf(
        4, 0, 4, 0, 0x4c, 0, 8, 0,
        1, 56, 53, 56, 100, 0, 100, 0,
    )
    // 4, mode 2, version 1 (DRC metadata).
    private val drcGolden = byteArrayOf(4, 0, 4, 0, 0x4c, 0, 3, 0, 4, 2, 1)
    // 3, media category 1, current 50%, updated 55%, ramping off.
    private val manualGolden = byteArrayOf(4, 0, 4, 0, 0x4c, 0, 5, 0, 3, 1, 50, 55, 0)

    @Test fun handshakeAdvertisesAdaptiveVolumeWithoutChangingOtherFeatures() {
        assertContentEquals(byteArrayOf(4, 0, 4, 0, 0x4d, 0, 0xdf.toByte(), 0, 0, 0, 0, 0, 0, 0), Aacp.features())
    }

    @Test fun adaptiveVolumeReportDecodesFromExactGoldenBytes() {
        assertEquals(Event.AdaptiveVolume(56, 53, 56, 100, 100), Aacp.decode(adaptiveGolden))
    }

    @Test fun adaptiveVolumeRampTimesAreUInt16LittleEndian() {
        val packet = adaptiveGolden.copyOf().also { it[12] = 2; it[13] = 1; it[14] = 0xcd.toByte(); it[15] = 0xab.toByte() }
        assertEquals(Event.AdaptiveVolume(56, 53, 56, 258, 0xabcd), Aacp.decode(packet))
        assertEquals(0, (Aacp.decode(adaptiveGolden.copyOf().also { it[12] = 0; it[13] = 0 }) as Event.AdaptiveVolume).rampUpMs)
        assertEquals(65535, (Aacp.decode(adaptiveGolden.copyOf().also { it[14] = -1; it[15] = -1 }) as Event.AdaptiveVolume).rampDownMs)
    }

    @Test fun drcMetadataReportDecodesFromExactGoldenBytes() {
        assertEquals(Event.VolumeDrc(2, 1), Aacp.decode(drcGolden))
        assertEquals(Event.VolumeDrc(0, 0), Aacp.decode(drcGolden.copyOf().also { it[9] = 0; it[10] = 0 }))
        assertEquals(Event.VolumeDrc(255, 1), Aacp.decode(drcGolden.copyOf().also { it[9] = -1 }))
    }

    @Test fun manualVolumeMatchesTheGoldenBytesAndValidatesInput() {
        assertContentEquals(manualGolden, Aacp.manualVolume(category = 1, current = 50, updated = 55, ramping = false))
        assertContentEquals(
            byteArrayOf(4, 0, 4, 0, 0x4c, 0, 5, 0, 3, 2, 50, 55, 1),
            Aacp.manualVolume(category = 2, current = 50, updated = 55, ramping = true),
        )
        assertContentEquals(
            byteArrayOf(4, 0, 4, 0, 0x4c, 0, 5, 0, 3, 3, 0, 100, 0),
            Aacp.manualVolume(category = 3, current = 0, updated = 100, ramping = false),
        )
        for (category in listOf(0, 4, -1, 256)) {
            assertFailsWith<IllegalArgumentException>("category=$category") {
                Aacp.manualVolume(category, 50, 55, false)
            }
        }
        for (level in listOf(-1, 101, 1000)) {
            assertFailsWith<IllegalArgumentException>("current=$level") { Aacp.manualVolume(1, level, 55, false) }
            assertFailsWith<IllegalArgumentException>("updated=$level") { Aacp.manualVolume(1, 50, level, false) }
        }
    }

    @Test fun manualVolumeRequestIsInertWhenTheHeadsetEchoesIt() {
        // Subtype 3 is our own request; the decoder keeps it opaque instead of inventing a report.
        assertEquals(Event.Unknown(0x4c, manualGolden.size), Aacp.decode(manualGolden))
    }

    @Test fun invalidPercentagesAndVersionsAreRejected() {
        for (slot in 9..11) {
            for (level in listOf(101, 200, 255)) {
                assertNull(Aacp.decode(adaptiveGolden.copyOf().also { it[slot] = level.toByte() }), "slot=$slot level=$level")
            }
        }
        for (version in 2..255) assertNull(Aacp.decode(drcGolden.copyOf().also { it[10] = version.toByte() }))
    }

    @Test fun malformedLengthsAndWrongOpcodeHighByteAreRejected() {
        // Truncated below the eight-byte envelope, one byte short of the payload and with trailing data.
        for (length in 0 until adaptiveGolden.size) assertNull(Aacp.decode(adaptiveGolden.copyOf(length)), "length=$length")
        assertNull(Aacp.decode(adaptiveGolden + byteArrayOf(0)))
        assertNull(Aacp.decode(drcGolden + byteArrayOf(0)))
        assertNull(Aacp.decode(drcGolden.copyOf(10)))
        // Declared lengths that disagree with the subtype payload size.
        assertNull(Aacp.decode(adaptiveGolden.copyOf().also { it[6] = 7 }))
        assertNull(Aacp.decode(adaptiveGolden.copyOf().also { it[6] = 9 }))
        assertNull(Aacp.decode(drcGolden.copyOf().also { it[6] = 4 }))
        // A non-zero opcode high byte belongs to another opcode.
        assertNull(Aacp.decode(adaptiveGolden.copyOf().also { it[5] = 1 }))
        assertNull(Aacp.decode(drcGolden.copyOf().also { it[5] = 1 }))
        // Payload lengths outside the accepted envelope are refused outright.
        for (payloadLength in listOf(0, 65, 256, 65535)) {
            val packet = Aacp.header + byteArrayOf(0x4c, 0, payloadLength.toByte(), (payloadLength ushr 8).toByte())
            assertNull(Aacp.decode(packet), "payloadLength=$payloadLength")
        }
        assertNull(Aacp.decode(adaptiveGolden.copyOf().also { it[0] = 0 }))
    }

    @Test fun unknownSubtypesAndOtherOpcodeBytesStayInert() {
        val unknownSubtype = byteArrayOf(4, 0, 4, 0, 0x4c, 0, 2, 0, 7, 9)
        assertEquals(Event.Unknown(0x4c, unknownSubtype.size), Aacp.decode(unknownSubtype))
        // An unknown opcode is still reported as opaque, never as adaptive volume.
        val unknownOpcode = byteArrayOf(4, 0, 4, 0, 0x4d, 0, 8, 0, 1, 56, 53, 56, 100, 0, 100, 0)
        assertEquals(Event.Unknown(0x4d, unknownOpcode.size), Aacp.decode(unknownOpcode))
    }

    @Test fun everySplitKeepsTheWholeReport() {
        for (packet in listOf(adaptiveGolden, drcGolden)) {
            for (split in 1 until packet.size) {
                val framer = AacpFramer()
                assertTrue(framer.feed(packet.copyOf(split)).isEmpty(), "split=$split")
                assertContentEquals(packet, framer.feed(packet.copyOfRange(split, packet.size)).single(), "split=$split")
            }
            val byteAtATime = AacpFramer()
            val frames = packet.flatMap { byteAtATime.feed(byteArrayOf(it)) }
            assertContentEquals(packet, frames.single())
        }
    }

    @Test fun reportsCoalesceWithExistingFramesAndPreserveConversation() {
        val conversation = Aacp.header + byteArrayOf(0x4b, 0, 2, 0, 1, 2)
        val control = Aacp.control(0x28, listOf(1))
        val frames = AacpFramer().feed(
            adaptiveGolden + conversation + drcGolden + control + manualGolden + conversation
        )
        assertEquals(6, frames.size)
        assertEquals(Event.AdaptiveVolume(56, 53, 56, 100, 100), Aacp.decode(frames[0]))
        assertEquals(Event.Conversation(1, 2), Aacp.decode(frames[1]))
        assertEquals(Event.VolumeDrc(2, 1), Aacp.decode(frames[2]))
        assertEquals(Event.Control(0x28, listOf(1, 0, 0, 0)), Aacp.decode(frames[3]))
        assertEquals(Event.Unknown(0x4c, manualGolden.size), Aacp.decode(frames[4]))
        assertEquals(Event.Conversation(1, 2), Aacp.decode(frames[5]))
    }

    @Test fun malformedLengthResynchronizesWithoutLosingTheNextReports() {
        for (payloadLength in listOf(0, 65, 65535)) {
            val invalid = Aacp.header + byteArrayOf(0x4c, 0, payloadLength.toByte(), (payloadLength ushr 8).toByte())
            val conversation = Aacp.header + byteArrayOf(0x4b, 0, 2, 0, 1, 3)
            val frames = AacpFramer().feed(invalid + conversation + adaptiveGolden)
            assertEquals(2, frames.size, "payloadLength=$payloadLength")
            assertEquals(Event.Conversation(1, 3), Aacp.decode(frames[0]))
            assertEquals(Event.AdaptiveVolume(56, 53, 56, 100, 100), Aacp.decode(frames[1]))
        }
    }

    @Test fun wrongOpcodeHighByteDoesNotSwallowTheNextReport() {
        val invalid = adaptiveGolden.copyOf().also { it[5] = 1 }
        val conversation = Aacp.header + byteArrayOf(0x4b, 0, 2, 0, 1, 4)
        assertNull(Aacp.decode(invalid))
        val frames = AacpFramer().feed(invalid + conversation)
        assertEquals(1, frames.size)
        assertEquals(Event.Conversation(1, 4), Aacp.decode(frames.single()))
    }

    @Test fun snapshotNeverReplaysAdaptiveVolumeTargets() {
        val reports = AacpReports()
        val battery = Aacp.header + byteArrayOf(4, 0, 1, 4, 0, 80, 2, 0)
        reports.feed(adaptiveGolden + drcGolden + manualGolden)
        assertTrue(reports.snapshot().isEmpty())
        reports.feed(battery + adaptiveGolden)
        val snapshot = reports.snapshot()
        assertEquals(1, snapshot.size)
        assertContentEquals(battery, snapshot.single())
    }

    @Test fun adaptiveVolumeEqualityAndToStringStayReadable() {
        val event = Event.AdaptiveVolume(56, 53, 56, 100, 100)
        assertEquals(event, Aacp.decode(adaptiveGolden))
        assertEquals(
            "AdaptiveVolume(media=56, telephony=53, voice=56, rampUpMs=100, rampDownMs=100)",
            event.toString(),
        )
        assertEquals("VolumeDrc(mode=2, version=1)", Event.VolumeDrc(2, 1).toString())
    }
}
