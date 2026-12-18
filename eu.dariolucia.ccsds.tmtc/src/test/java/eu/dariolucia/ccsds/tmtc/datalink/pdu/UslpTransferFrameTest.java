/*
 * Copyright 2018-2019 Dario Lucia (https://www.dariolucia.eu)
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */


package eu.dariolucia.ccsds.tmtc.datalink.pdu;

import eu.dariolucia.ccsds.tmtc.coding.ChannelDecoder;
import eu.dariolucia.ccsds.tmtc.datalink.builder.UslpTransferFrameBuilder;
import eu.dariolucia.ccsds.tmtc.util.StringUtil;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpFrameConfiguration.OcfPolicy.*;
import static eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame.ConstructionRule.*;
import static org.junit.jupiter.api.Assertions.*;

class UslpTransferFrameTest {

    // Derived from the CCSDS field layout independently of the Java codec.
    // The fixed vector's CRC was computed with Python binascii.crc_hqx(..., 0xFFFF).
    private static final byte[] FIXED = hex("CFEDCD5200180B123456CAFE00000101020304DEADBEEFBC9A");
    private static final byte[] VARIABLE = hex("C800122A000AC0E18200C3");
    private static final byte[] IDLE = hex("CFFFF7E0000C803F0002FF480E");
    private static final UslpFrameConfiguration FIXED_PROFILE =
            new UslpFrameConfiguration(true, 25, 2, true, REQUIRED, 3, 0);
    private static final UslpFrameConfiguration VARIABLE_PROFILE =
            new UslpFrameConfiguration(false, 128, 0, false, OPTIONAL, 1, 0);

    @Test
    void fixedLengthVectorWithInsertZoneOcfFecfAndFirstHeaderPointer() {
        UslpTransferFrame frame = new UslpTransferFrame(FIXED, FIXED_PROFILE);
        assertEquals(12, frame.getTransferFrameVersionNumber());
        assertEquals(0xFEDC, frame.getSpacecraftId());
        assertTrue(frame.isDestination());
        assertEquals(42, frame.getVirtualChannelId());
        assertEquals(9, frame.getMapId());
        assertFalse(frame.isExpedited());
        assertEquals(0x123456L, frame.getVirtualChannelFrameCount());
        assertEquals(3, frame.getFrameCountLength());
        assertEquals(PACKETS, frame.getConstructionRule());
        assertEquals(0, frame.getProtocolIdentifier());
        assertEquals(1, frame.getPointer().orElseThrow());
        assertEquals(12, frame.getDataFieldStart());
        assertEquals(19, frame.getOcfStart());
        assertArrayEquals(hex("CAFE"), frame.getInsertZoneCopy());
        assertArrayEquals(hex("00000101020304"), frame.getDataFieldCopy());
        assertArrayEquals(hex("01020304"), frame.getDataZoneCopy());
        assertArrayEquals(hex("DEADBEEF"), frame.getOcfCopy());
        assertEquals(0xBC9A, Short.toUnsignedInt(frame.getFecf()));
        assertTrue(frame.isValid());

        UslpTransferFrame built = new UslpTransferFrameBuilder(FIXED_PROFILE)
                .setAddress(0xFEDC, true, 42, 9)
                .setSequence(false, false, 0x123456)
                .setInsertZone(hex("CAFE"))
                .setOcf(hex("DEADBEEF"))
                .setDataZone(PACKETS, 0, 1, hex("01020304"))
                .build();
        assertArrayEquals(FIXED, built.getFrame());
        byte[] damaged = FIXED.clone();
        damaged[17] ^= 1;
        assertFalse(new UslpTransferFrame(damaged, FIXED_PROFILE).isValid());
    }

    @Test
    void variableLengthVectorThroughChannelDecoder() {
        ChannelDecoder<UslpTransferFrame> decoder =
                ChannelDecoder.create(UslpTransferFrame.decodingFunction(VARIABLE_PROFILE)).configure();
        UslpTransferFrame frame = decoder.apply(VARIABLE);
        assertEquals(0x8001, frame.getSpacecraftId());
        assertEquals(17, frame.getVirtualChannelId());
        assertEquals(5, frame.getMapId());
        assertFalse(frame.isDestination());
        assertTrue(frame.isExpedited());
        assertTrue(frame.isProtocolControlCommand());
        assertEquals(0, frame.getFrameCountLength());
        assertEquals(-1L, frame.getVirtualChannelFrameCount());
        assertEquals(UNSEGMENTED, frame.getConstructionRule());
        assertEquals(1, frame.getProtocolIdentifier());
        assertFalse(frame.getPointer().isPresent());
        assertFalse(frame.isOcfPresent());
        assertFalse(frame.isFecfPresent());
        assertTrue(frame.isValid());
        assertArrayEquals(hex("8200C3"), frame.getDataZoneCopy());

        UslpTransferFrameBuilder builder = new UslpTransferFrameBuilder(VARIABLE_PROFILE)
                .setAddress(0x8001, false, 17, 5)
                .setSequence(true, true, -1)
                .setDataZone(UNSEGMENTED, 1, -1, hex("8200C3"));
        assertArrayEquals(VARIABLE, builder.build().getFrame());
        assertArrayEquals(hex("11223344"), builder.setOcf(hex("11223344")).build().getOcfCopy());
    }

    @Test
    void allCounterWidthsAndVariableRules() {
        UslpTransferFrame.ConstructionRule[] rules = {OCTET_STREAM, START_SEGMENT, CONTINUING_SEGMENT,
                LAST_SEGMENT, UNSEGMENTED};
        for (int width = 0; width <= 7; ++width) {
            UslpFrameConfiguration profile = new UslpFrameConfiguration(false, 64, 0, false, FORBIDDEN, width, width);
            long count = width == 0 ? -1 : (1L << (width * 8)) - 1;
            for (UslpTransferFrame.ConstructionRule rule : rules) {
                UslpTransferFrame frame = new UslpTransferFrameBuilder(profile)
                        .setSequence(false, false, count)
                        .setDataZone(rule, 0, -1, hex("AA"))
                        .build();
                assertEquals(count, frame.getVirtualChannelFrameCount());
                assertEquals(width, frame.getFrameCountLength());
                assertEquals(rule, frame.getConstructionRule());
                assertEquals(width, Byte.toUnsignedInt(frame.getFrame()[6]));
                for (int i = 0; i < width; ++i) {
                    assertEquals(255, Byte.toUnsignedInt(frame.getFrame()[7 + i]));
                }
            }
        }
        UslpTransferFrameBuilder builder = new UslpTransferFrameBuilder(
                new UslpFrameConfiguration(false, 64, 0, false, FORBIDDEN, 7, 0));
        assertThrows(IllegalArgumentException.class, () -> builder.setSequence(false, false, 1L << 56));
    }

    @Test
    void largeFixedFrameAndLastValidOctetPointer() {
        UslpFrameConfiguration profile = new UslpFrameConfiguration(true, 65536, 32768, true, REQUIRED, 0, 0);
        byte[] zone = new byte[32752];
        zone[0] = 18;
        UslpTransferFrame frame = new UslpTransferFrameBuilder(profile)
                .setAddress(65535, false, 62, 15)
                .setInsertZone(new byte[32768])
                .setOcf(hex("01020304"))
                .setDataZone(ACCESS_CONTINUATION, 1, UslpTransferFrame.NO_BOUNDARY, zone)
                .build();
        assertEquals(65536, frame.getLength());
        assertEquals(65535, frame.getSpacecraftId());
        assertArrayEquals(hex("FFFF"), Arrays.copyOfRange(frame.getFrame(), 4, 6));
        assertEquals(32775, frame.getDataFieldStart());
        assertEquals(32778, frame.getDataZoneStart());
        assertEquals(65530, frame.getOcfStart());
        assertEquals(65535, frame.getPointer().orElseThrow());
        assertArrayEquals(zone, frame.getDataZoneCopy());
        assertTrue(frame.isValid());
    }

    @Test
    void onlyIdleDataVectorCarriesLastValidOctetPointer() {
        UslpFrameConfiguration profile = new UslpFrameConfiguration(true, 13, 0, false, FORBIDDEN, 0, 0);
        UslpTransferFrame frame = new UslpTransferFrame(IDLE, profile);
        assertTrue(frame.isIdleFrame());
        assertEquals(ACCESS_START, frame.getConstructionRule());
        assertEquals(2, frame.getPointer().orElseThrow());
        assertArrayEquals(IDLE, new UslpTransferFrameBuilder(profile)
                .setAddress(65535, false, 63, 0)
                .setSequence(true, false, -1)
                .setDataZone(ACCESS_START, 31, 2, hex("FF480E"))
                .build().getFrame());
    }

    @Test
    void rejectsMalformedHeadersAndInconsistentProfiles() {
        assertRejected(FIXED, FIXED_PROFILE, 0, 0xBF);    // Version
        assertRejected(FIXED, FIXED_PROFILE, 3, 0x53);    // Truncated
        assertRejected(FIXED, FIXED_PROFILE, 5, 0x17);    // Length
        assertRejected(FIXED, FIXED_PROFILE, 6, 0x1B);    // Reserved bit
        assertRejected(FIXED, FIXED_PROFILE, 6, 0x4B);    // Reserved bypass/control combination
        assertRejected(FIXED, FIXED_PROFILE, 6, 0x03);    // Missing required OCF
        assertRejected(FIXED, FIXED_PROFILE, 6, 0x0C);    // Counter width
        assertRejected(FIXED, FIXED_PROFILE, 12, 0xE0);   // Variable-length rule
        assertRejected(FIXED, FIXED_PROFILE, 14, 4);      // Pointer just beyond the TFDZ
        assertRejected(VARIABLE, VARIABLE_PROFILE, 7, 0); // Fixed-length rule
        assertThrows(IllegalArgumentException.class, () -> new UslpTransferFrame(new byte[6], VARIABLE_PROFILE));
        assertThrows(IllegalArgumentException.class,
                () -> new UslpTransferFrame(hex("C800122A0007C0E1"), VARIABLE_PROFILE)); // No TFDZ
        assertThrows(IllegalArgumentException.class,
                () -> new UslpFrameConfiguration(false, 50, 1, false, FORBIDDEN, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new UslpTransferFrameBuilder(FIXED_PROFILE)
                .setSequence(false, false, 1).setInsertZone(hex("0000")).setOcf(hex("00000000"))
                .setDataZone(PACKETS, 0, 0, hex("AA")).build()); // Fixed frame underfilled
    }

    private static void assertRejected(byte[] source, UslpFrameConfiguration profile, int index, int value) {
        byte[] damaged = source.clone();
        damaged[index] = (byte) value;
        assertThrows(IllegalArgumentException.class, () -> new UslpTransferFrame(damaged, profile));
    }

    private static byte[] hex(String value) {
        return StringUtil.toByteArray(value);
    }
}
