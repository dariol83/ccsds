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


package eu.dariolucia.ccsds.tmtc.datalink.security;

import eu.dariolucia.ccsds.tmtc.algorithm.Crc16Algorithm;
import eu.dariolucia.ccsds.tmtc.datalink.channel.VirtualChannelAccessMode;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.AbstractVirtualChannelReceiver;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.AosVirtualChannelReceiver;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.IVirtualChannelReceiverOutput;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.TransferFrameReceiver;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.*;
import eu.dariolucia.ccsds.tmtc.datalink.security.SecurityProcessor.Failure;
import eu.dariolucia.ccsds.tmtc.datalink.security.SecurityProcessor.VerificationException;
import eu.dariolucia.ccsds.tmtc.util.StringUtil;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SdlsBaselineTest {
    private static final int SPI = 0x0123;
    private static final byte[] KEY = hex("000102030405060708090A0B0C0D0E0F101112131415161718191A1B1C1D1E1F");
    private static final byte[] LAST_IV = hex("000102030405060708090A0B");

    // Wire fixtures generated with Python cryptography (AESGCM and CMAC) and
    // binascii.crc_hqx(..., 0xffff), using the Annex E masks on raw header bytes.
    @Test
    void tmProtectsDataAndPreservesSecondaryHeaderAndOcf() throws Exception {
        TmFrameConfiguration config = TmSecurityAssociation.configure(new TmFrameConfiguration(true));
        TmTransferFrame draft = new TmTransferFrame(hex("032BA96A980001A7" + "00".repeat(14)
                + "01020304050607" + "00".repeat(16) + "12345678D0EC"), config);
        byte[] expected = hex("032BA96A980001A70123000102030405060708090A0C"
                + "880992BD46212E7F70E740262CA58F2FADCEDEEB10401912345678BABE");

        TmTransferFrame wire = new TmSecurityAssociation.Sender(SPI, KEY, LAST_IV).protect(draft);
        assertArrayEquals(expected, wire.getFrame());
        assertTrue(wire.isValid());
        wire.setAnnotationValue("source", "tm");
        TmSecurityAssociation.Receiver receiver = new TmSecurityAssociation.Receiver(SPI, KEY, LAST_IV, 4);
        byte[] invalid = expected.clone();
        invalid[invalid.length - 1] ^= 1;
        assertFailure(Failure.INVALID_FRAME, () -> receiver.processSecurityFrame(new TmTransferFrame(invalid, config)));
        TmTransferFrame clear = receiver.processSecurityFrame(wire);
        assertPlaintextFrame(draft, wire, clear, expected);
        assertEquals("tm", clear.getAnnotationValue("source"));
        assertArrayEquals(hex("12345678"), clear.getOcfCopy());
        assertArrayEquals(hex("01A7"), Arrays.copyOfRange(clear.getFrame(), 6, 8));
        assertNotEquals(wire.getFecf(), clear.getFecf());
        assertFailure(Failure.REPLAY_WINDOW, () -> receiver.processSecurityFrame(wire));
    }

    @Test
    void aosRoutesProtectedFrameEvenWhenCiphertextMatchesIdlePointer() throws Exception {
        AosFrameConfiguration layout = AosSecurityAssociation.configure(
                new AosFrameConfiguration(false, 0, AosTransferFrame.UserDataType.M_PDU, false, false));
        byte[] raw = new byte[6 + 14 + 4 + 16];
        raw[0] = 0x40;
        raw[1] = 0x25; // User VC 37.
        raw[21] = 1;   // Plaintext First Header Pointer.
        byte[] key = new byte[32];
        byte[] beforeIv = new byte[12];
        ByteBuffer.wrap(beforeIv).putInt(8, 733);
        AosTransferFrame wire = new AosSecurityAssociation.Sender(1, key, beforeIv)
                .protect(new AosTransferFrame(raw, layout.withDataFieldReadable(true)));
        assertEquals(AosTransferFrame.AOS_M_PDU_FIRST_HEADER_POINTER_IDLE,
                ByteBuffer.wrap(wire.getDataFieldCopy()).getShort() & 0x07FF);

        TransferFrameReceiver<AosTransferFrame> route = new TransferFrameReceiver<>();
        List<AosTransferFrame> delivered = new ArrayList<>();
        route.registerVirtualChannel(wire.getSpacecraftId(), wire.getVirtualChannelId(), delivered::add);
        route.accept(new AosTransferFrame(wire.getFrameCopy(), layout));
        assertEquals(1, delivered.size());
        assertFalse(wire.isDataFieldDecoded());
        assertThrows(IllegalStateException.class, wire::getFirstHeaderPointer);

        AosTransferFrame clear = new AosSecurityAssociation.Receiver(1, key, beforeIv, 1)
                .processSecurityFrame(delivered.get(0));
        assertTrue(clear.isDataFieldDecoded());
        assertEquals(1, clear.getFirstHeaderPointer());
        assertFalse(clear.isIdleFrame());

        AosFrameConfiguration plain = new AosFrameConfiguration(false, 0, AosTransferFrame.UserDataType.M_PDU, false, false);
        byte[] idleBytes = {0x40, 0x25, 0, 0, 0, 0, 7, (byte) 0xFE, 0};
        AosTransferFrame idle = new AosTransferFrame(idleBytes, plain);
        assertTrue(idle.isIdleFrame());
        route.accept(idle);
        assertEquals(1, delivered.size());
    }

    @Test
    void aosParsesPlaintextPointerWithInsertZoneAndOptionalFecf() throws Exception {
        for (boolean fecf : new boolean[]{true, false}) {
            AosFrameConfiguration config = AosSecurityAssociation.configure(
                    new AosFrameConfiguration(false, 2, AosTransferFrame.UserDataType.M_PDU, true, fecf));
            AosTransferFrame draft = new AosTransferFrame(hex("40E512345600ABCD" + "00".repeat(14)
                    + "000501020304050607" + "00".repeat(16) + "89ABCDEF" + (fecf ? "B838" : "")), config);
            byte[] expected = hex("40E512345600ABCD0123000102030405060708090A0C"
                    + "890E90BB40232C1782E4F85396412A7F3392CA24E8827D389889ABCDEF" + (fecf ? "A2BE" : ""));
            AosTransferFrame wire = new AosSecurityAssociation.Sender(SPI, KEY, LAST_IV).protect(draft);
            assertArrayEquals(expected, wire.getFrame());

            AosSecurityAssociation.Receiver receiver = new AosSecurityAssociation.Receiver(SPI, KEY, LAST_IV, 4);
            byte[] bad = expected.clone();
            bad[1] ^= 1; // VCID is authenticated.
            if (fecf) {
                repairFecf(bad);
            }
            assertFailure(Failure.AUTHENTICATION, () -> receiver.processSecurityFrame(new AosTransferFrame(bad, config)));
            AosTransferFrame clear = receiver.processSecurityFrame(wire);
            assertPlaintextFrame(draft, wire, clear, expected);
            assertEquals(5, clear.getFirstHeaderPointer());
            assertEquals(fecf, clear.isFecfPresent());
            assertArrayEquals(hex("ABCD"), clear.getInsertZoneCopy());
            assertArrayEquals(hex("89ABCDEF"), clear.getOcfCopy());
        }
    }

    @Test
    void aosBitstreamStopsBeforeSecurityTrailerOcfAndFecf() throws Exception {
        for (boolean fecf : new boolean[]{true, false}) {
            for (int pointer : new int[]{AosTransferFrame.AOS_B_PDU_FIRST_HEADER_POINTER_ALL_DATA, 9}) {
                AosTransferFrame clear = aosBitstream(pointer, fecf);
                List<byte[]> data = new ArrayList<>();
                List<Integer> bits = new ArrayList<>();
                AosVirtualChannelReceiver receiver = new AosVirtualChannelReceiver(37, VirtualChannelAccessMode.BITSTREAM, true);
                receiver.register(new IVirtualChannelReceiverOutput() {
                    @Override
                    public void bitstreamExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame frame,
                                                   byte[] octets, int numBits) {
                        data.add(octets);
                        bits.add(numBits);
                    }
                });
                receiver.accept(clear);
                assertEquals(List.of(pointer == 9 ? 9 : 16), bits);
                assertArrayEquals(hex("5432"), data.get(0));
                assertArrayEquals(hex("5432"), clear.getBitstreamDataZoneCopy());
            }
        }
        AosVirtualChannelReceiver receiver = new AosVirtualChannelReceiver(37, VirtualChannelAccessMode.BITSTREAM, true);
        AosTransferFrame idle = aosBitstream(AosTransferFrame.AOS_B_PDU_FIRST_HEADER_POINTER_IDLE, true);
        assertTrue(idle.isIdleFrame());
        assertEquals(0, idle.getValidBitstreamBits());
        AosTransferFrame malformed = aosBitstream(17, true);
        assertThrows(IllegalArgumentException.class, () -> receiver.accept(malformed));
    }

    private static AosTransferFrame aosBitstream(int pointer, boolean fecf) throws VerificationException {
        AosFrameConfiguration config = AosSecurityAssociation.configure(
                new AosFrameConfiguration(false, 0, AosTransferFrame.UserDataType.B_PDU, true, fecf));
        byte[] raw = new byte[6 + 14 + 4 + 16 + 4 + (fecf ? 2 : 0)];
        ByteBuffer.wrap(raw).putShort(0, (short) 0x4025)
                .putShort(20, (short) pointer).putShort(22, (short) 0x5432);
        AosTransferFrame wire = new AosSecurityAssociation.Sender(SPI, KEY, LAST_IV)
                .protect(new AosTransferFrame(raw, config));
        return new AosSecurityAssociation.Receiver(SPI, KEY, LAST_IV, 1).processSecurityFrame(wire);
    }

    @Test
    void tcAuthenticatesSegmentHeaderAndLeavesDataInClear() throws Exception {
        TcFrameConfiguration config = TcSecurityAssociation.configure(new TcFrameConfiguration(vc -> vc == 45, true));
        TcTransferFrame draft = new TcTransferFrame(hex("0123B4267ED5" + "00".repeat(6)
                + "010203040506070809" + "00".repeat(16) + "F02A"), config);
        byte[] expected = hex("0123B4267ED50123000000010102030405060708091C5FA2EDA8233DC496624E2671793F01592B");

        TcTransferFrame wire = new TcSecurityAssociation.Sender(SPI, KEY, 0).protect(draft);
        assertArrayEquals(expected, wire.getFrame());
        assertEquals(45, wire.getVirtualChannelId());
        TcSecurityAssociation.Receiver receiver = new TcSecurityAssociation.Receiver(SPI, KEY, 0, 4);
        byte[] bad = expected.clone();
        bad[5] ^= 1; // MAP ID within the Segment Header is authenticated.
        repairFecf(bad);
        assertFailure(Failure.AUTHENTICATION, () -> receiver.processSecurityFrame(new TcTransferFrame(bad, config)));
        assertEquals(0, receiver.getLastSequence());

        TcTransferFrame clear = receiver.processSecurityFrame(wire);
        assertPlaintextFrame(draft, wire, clear, expected);
        assertArrayEquals(wire.getFrame(), clear.getFrame());
        assertEquals(1, receiver.getLastSequence());
        assertFailure(Failure.REPLAY_WINDOW, () -> receiver.processSecurityFrame(wire));
        assertThrows(IllegalStateException.class, () -> new TcSecurityAssociation.Sender(SPI, KEY, 0xFFFF_FFFFL).protect(draft));
    }

    @Test
    void tcAuthenticatesACompleteCmacBlockWithoutSegmentation() throws Exception {
        TcFrameConfiguration config = TcSecurityAssociation.configure(new TcFrameConfiguration(vc -> false, true));
        TcTransferFrame draft = new TcTransferFrame(hex("0123B4217E" + "00".repeat(6)
                + "0102030405" + "00".repeat(16) + "347B"), config);
        byte[] expected = hex("0123B4217E0123000000010102030405C99B9EEC3443FB8A214F266F94743BEBF277");
        TcTransferFrame wire = new TcSecurityAssociation.Sender(SPI, KEY, 0).protect(draft);
        assertArrayEquals(expected, wire.getFrame());
        TcTransferFrame clear = new TcSecurityAssociation.Receiver(SPI, KEY, 0, 1).processSecurityFrame(wire);
        assertPlaintextFrame(draft, wire, clear, expected);
    }

    private static void assertPlaintextFrame(AbstractTransferFrame draft, AbstractTransferFrame wire,
                                             AbstractTransferFrame clear, byte[] expected) {
        assertNotSame(wire, clear);
        assertTrue(clear.isValid());
        assertArrayEquals(draft.getDataFieldCopy(), clear.getDataFieldCopy());
        assertArrayEquals(expected, wire.getFrame());
        if (clear.isFecfPresent()) {
            assertEquals(Crc16Algorithm.getCrc16(clear.getFrame(), 0, clear.getLength() - 2), clear.getFecf());
        }
    }

    private static void assertFailure(Failure expected, org.junit.jupiter.api.function.Executable action) {
        assertEquals(expected, assertThrows(VerificationException.class, action).getReason());
    }

    private static void repairFecf(byte[] wire) {
        int offset = wire.length - 2;
        ByteBuffer.wrap(wire).putShort(offset, Crc16Algorithm.getCrc16(wire, 0, offset));
    }

    private static byte[] hex(String value) {
        return StringUtil.toByteArray(value);
    }
}
