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


package eu.dariolucia.ccsds.tmtc.datalink.channel;

import eu.dariolucia.ccsds.tmtc.algorithm.Crc16Algorithm;
import eu.dariolucia.ccsds.tmtc.coding.UslpCltuCodec;
import eu.dariolucia.ccsds.tmtc.coding.UslpFrameBatch;
import eu.dariolucia.ccsds.tmtc.datalink.builder.UslpTransferFrameBuilder;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.AbstractVirtualChannelReceiver;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.IVirtualChannelReceiverOutput;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.PacketGap;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.UslpVirtualChannelReceiver;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.UslpVirtualChannelReceiver.Service;
import eu.dariolucia.ccsds.tmtc.datalink.channel.sender.UslpVirtualChannelSender;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.AbstractTransferFrame;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpFrameConfiguration;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame;
import eu.dariolucia.ccsds.tmtc.datalink.security.UslpSecurityAssociation;
import eu.dariolucia.ccsds.tmtc.datalink.security.SecurityProcessor;
import eu.dariolucia.ccsds.tmtc.datalink.security.SecurityProcessor.Failure;
import eu.dariolucia.ccsds.tmtc.datalink.security.SecurityProcessor.VerificationException;
import eu.dariolucia.ccsds.tmtc.transport.pdu.SpacePacket;
import eu.dariolucia.ccsds.tmtc.util.StringUtil;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpFrameConfiguration.OcfPolicy.*;
import static eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame.ConstructionRule.*;
import static org.junit.jupiter.api.Assertions.*;

class UslpSdlsTest {

    private static final int SCID = 0x8123;
    private static final int VCID = 45;
    private static final int SPI = 0x0123;
    private static final int TRUNCATED_SPI = 0x0124;
    private static final byte[] KEY = hex("000102030405060708090A0B0C0D0E0F101112131415161718191A1B1C1D1E1F");
    private static final byte[] INITIAL_IV = hex("000102030405060708090A0B");
    private static final byte[] INITIAL_TRUNCATED_IV = hex("101112131415161700000000");
    private static final byte[] EMPTY = new byte[0];
    private static final UslpFrameConfiguration FIXED = new UslpFrameConfiguration(true, 54, 2, true, REQUIRED, 1, 1).withSecurityLengths(14, 16);
    private static final UslpFrameConfiguration VARIABLE = new UslpFrameConfiguration(false, 50, 0, true, OPTIONAL, 1, 1).withSecurityLengths(14, 16);
    private static final UslpFrameConfiguration TRUNCATED = new UslpFrameConfiguration(false, 50, 0, true, OPTIONAL, 1, 1, 30).withSecurityLengths(14, 16, 6, 16);

    // Independent wire fixtures. AAD is the primary header and Security Header with only
    // VCID, MAP ID and SPI retained and the Insert Zone zeroed. AESGCM from Python's
    // cryptography package produces ciphertext plus tag, and binascii.crc_hqx supplies FECF.
    private static final byte[] FIXED_VECTOR = hex("C81235A60035097E11220123000102030405060708090A0C"
            + "AC0B93BD4621291102DF4A29820214CAF58784B958518D0B12345678063E");
    private static final byte[] VARIABLE_VECTOR = hex("C81235A6002B017E0123000102030405060708090A0C"
            + "6C0F94BF954B2B2C4B94D50B0C6EE6CEC116474F4189");
    private static final byte[] TRUNCATED_VECTOR = hex("C81235A7012400000001A807FD18F3367860A92D12030C7B69484B8D0AC6");

    @Test
    void fixedVectorProtectsTheTfdfAndPreservesWireFrameServices() throws Exception {
        byte[] insert = hex("1122");
        byte[] ocf = hex("12345678");
        UslpTransferFrame sent = sending().protect(new UslpTransferFrameBuilder(FIXED)
                .setSecurity(new byte[14], new byte[16])
                .setAddress(SCID, false, VCID, 3).setSequence(false, false, 0x7E)
                .setInsertZone(insert).setOcf(ocf)
                .setDataZone(ACCESS_START, 5, 2, hex("0405060000")).build());
        assertArrayEquals(FIXED_VECTOR, sent.getFrame());
        UslpTransferFrame wire = new UslpTransferFrame(FIXED_VECTOR, FIXED);
        assertTrue(wire.isValid());
        assertTrue(wire.isSdlsProtected());
        assertFalse(wire.isDataFieldDecoded());
        assertThrows(IllegalStateException.class, wire::getConstructionRule);
        assertArrayEquals(hex("AC0B93BD46212911"), wire.getDataFieldCopy());
        assertArrayEquals(hex("0123000102030405060708090A0C"), wire.getSecurityHeaderCopy());
        assertArrayEquals(hex("02DF4A29820214CAF58784B958518D0B"), wire.getSecurityTrailerCopy());
        assertThrows(IllegalStateException.class, wire::getDataZoneCopy);

        UslpTransferFrame clear = wire.withPlaintextDataField(receiving(8).processSecurity(wire));
        assertTrue(clear.isDataFieldDecoded());
        assertEquals(ACCESS_START, clear.getConstructionRule());
        assertEquals(2, clear.getPointer().orElseThrow());
        assertArrayEquals(hex("2500020405060000"), clear.getDataFieldCopy());
        assertArrayEquals(FIXED_VECTOR, clear.getFrame());

        // Insert and OCF can be finalized after ApplySecurity. The FECF covers the new bytes.
        byte[] newInsert = hex("AABB");
        byte[] newOcf = hex("CCDD0001");
        UslpTransferFrame completed = UslpTransferFrameBuilder.completeVirtualChannelFrame(FIXED_VECTOR, FIXED, newInsert, newOcf);
        assertTrue(completed.isValid());
        assertArrayEquals(newInsert, completed.getInsertZoneCopy());
        assertArrayEquals(newOcf, completed.getOcfCopy());
        assertArrayEquals(clear.getDataFieldCopy(), completed.withPlaintextDataField(receiving(8).processSecurity(completed)).getDataFieldCopy());
    }

    @Test
    void variableVectorCanBeVerifiedAfterOcfFinalization() throws Exception {
        UslpTransferFrame sent = sending().protect(new UslpTransferFrameBuilder(VARIABLE)
                .setSecurity(new byte[14], new byte[16])
                .setAddress(SCID, false, VCID, 3).setSequence(false, false, 0x7E)
                .setDataZone(UNSEGMENTED, 5, -1, hex("040506")).build());
        assertArrayEquals(VARIABLE_VECTOR, sent.getFrame());
        UslpTransferFrame completed = UslpTransferFrameBuilder.completeVirtualChannelFrame(VARIABLE_VECTOR, VARIABLE, EMPTY,
                hex("12345678"));
        assertTrue(completed.isValid());
        assertEquals(sent.getLength() + 4, completed.getLength());
        assertArrayEquals(hex("040506"), completed.withPlaintextDataField(receiving(8).processSecurity(completed)).getDataZoneCopy());
    }

    @Test
    void truncatedVectorUsesASeparateAssociationAndNoFecf() {
        UslpSecurityAssociation.Sender truncatedSender = new UslpSecurityAssociation.Sender(
                TRUNCATED_SPI, KEY, INITIAL_TRUNCATED_IV, true);
        UslpSecurityAssociation.Sender ordinarySender = sending();
        UslpVirtualChannelSender sender = sender(TRUNCATED);
        UslpTransferFrame sent = truncatedSender.protect(sender.sendTruncatedMapAccess(3, hex("040506")));
        assertArrayEquals(TRUNCATED_VECTOR, sent.getFrame());
        assertFalse(sent.isFecfPresent());
        assertEquals(-1, sent.getVirtualChannelFrameCount());

        Output output = new Output();
        UslpSecurityAssociation.Receiver truncatedReceiver = new UslpSecurityAssociation.Receiver(
                TRUNCATED_SPI, KEY, INITIAL_TRUNCATED_IV, true, 8);
        UslpSecurityAssociation.Receiver ordinaryReceiver = receiving(8);
        Consumer<UslpTransferFrame> receiver = securedReception(
                wire -> (wire.isTruncated() ? truncatedReceiver : ordinaryReceiver).processSecurity(wire),
                output, Map.of(3, Service.ACCESS));
        UslpTransferFrame frame = new UslpTransferFrame(TRUNCATED_VECTOR, TRUNCATED);
        receiver.accept(frame);
        receiver.accept(frame);
        protect(sender.sendMapAccess(3, hex("0708"), true, EMPTY, null), ordinarySender).forEach(receiver);
        assertEquals(2, output.data.size());
        assertArrayEquals(hex("040506"), output.data.get(0));
        assertArrayEquals(hex("0708"), output.data.get(1));
        assertEquals(List.of(Failure.REPLAY_WINDOW), output.failures);
        assertArrayEquals(hex("101112131415161700000001"), truncatedReceiver.getLastIv());
    }

    @Test
    void checksFecfSpiAuthenticationAndReplayBeforeChangingContinuity() {
        UslpSecurityAssociation.Receiver association = receiving(1);
        Output output = new Output();
        Consumer<UslpTransferFrame> receiver = securedReception(association, output, Map.of(3, Service.ACCESS, 2, Service.ACCESS));
        UslpVirtualChannelSender sender = sender(VARIABLE);
        UslpSecurityAssociation.Sender security = sending();
        UslpTransferFrame first = protect(sender.sendMapAccess(3, new byte[]{1}, false, EMPTY, null), security).get(0);
        UslpTransferFrame second = protect(sender.sendMapAccess(3, new byte[]{2}, false, EMPTY, null), security).get(0);

        receiver.accept(changed(first, 22, false)); // Bad FECF: never enters SDLS.
        receiver.accept(changed(first, 9, true));   // SPI changed, FECF valid.
        receiver.accept(changed(first, 3, 2, true)); // MAP changed to another enabled MAP.
        receiver.accept(changed(first, 22, true));  // Encrypted TFDF header.
        receiver.accept(changed(first, 24, true));  // Tag.
        receiver.accept(second); // A correctly authenticated frame beyond the forward window.
        assertArrayEquals(INITIAL_IV, association.getLastIv());
        assertTrue(output.data.isEmpty());
        assertEquals(0, output.frames);
        assertEquals(List.of(Failure.UNKNOWN_SPI, Failure.AUTHENTICATION, Failure.AUTHENTICATION,
                Failure.AUTHENTICATION, Failure.REPLAY_WINDOW), output.failures);

        receiver.accept(first);
        receiver.accept(first);
        receiver.accept(second);
        assertEquals(Failure.REPLAY_WINDOW, output.failures.get(5));
        assertEquals(2, output.frames);
        assertEquals(2, output.data.size());
        assertArrayEquals(new byte[]{1}, output.data.get(0));
        assertArrayEquals(new byte[]{2}, output.data.get(1));
        assertTrue(output.gaps.isEmpty());
    }

    @Test
    void fixedPacketsSurviveCodingAndVariableServicesRecoverFromAnAuthenticationFailure() {
        Output packets = new Output();
        UslpVirtualChannelSender fixed = sender(FIXED);
        byte[] packet = hex("0001C0000005040506070809");
        List<UslpTransferFrame> sent = protect(
                fixed.sendVcPackets(List.of(new SpacePacket(packet, true)), false, hex("1122"), hex("12345678")), sending());
        assertEquals(3, sent.size());
        UslpCltuCodec codec = new UslpCltuCodec(new UslpFrameBatch(8, (scid, vcid) -> FIXED), true);
        List<UslpTransferFrame> decoded = codec.decode(codec.encode(sent));
        decoded.forEach(securedReception(receiving(8), packets, Map.of(0, Service.PACKET)));
        assertEquals(1, packets.data.size());
        assertArrayEquals(packet, packets.data.get(0));

        Output data = new Output();
        Consumer<UslpTransferFrame> receiver = securedReception(receiving(8), data, Map.of(3, Service.ACCESS, 4, Service.OCTET_STREAM));
        UslpVirtualChannelSender variable = sender(VARIABLE);
        byte[] sdu = new byte[23];
        sdu[0] = 15;
        UslpSecurityAssociation.Sender security = sending();
        List<UslpTransferFrame> access = protect(variable.sendMapAccess(3, sdu, false, EMPTY, null), security);
        assertEquals(3, access.size());
        receiver.accept(access.get(0));
        receiver.accept(changed(access.get(1), 22, true));
        receiver.accept(access.get(2));
        protect(variable.sendMapAccess(3, sdu, false, EMPTY, null), security).forEach(receiver);
        byte[] octets = hex("0102030405060708090A0B0C");
        protect(variable.sendMapOctetStream(4, octets, true, null), security).forEach(receiver);
        assertEquals(List.of(Failure.AUTHENTICATION), data.failures);
        assertArrayEquals(new long[]{1, 2, 1}, data.gaps.get(0));
        assertEquals(1, data.data.size());
        assertArrayEquals(sdu, data.data.get(0));
        assertArrayEquals(octets, data.octets.toByteArray());
    }

    @Test
    void rejectsAnAuthenticatedTfdfWithAnInconsistentConstructionRule() throws VerificationException {
        // Valid tag and FECF, but the clear TFDF starts with a fixed-frame rule on a variable VC.
        byte[] malformed = hex("C81235A6002B017E0123000102030405060708090A0C"
                + "890F94BFE196071CA20FCECF4E8759BE08DE35992FF9");
        UslpTransferFrame wire = new UslpTransferFrame(malformed, VARIABLE);
        assertTrue(wire.isValid());
        byte[] plaintext = receiving(8).processSecurity(wire);
        assertThrows(IllegalArgumentException.class, () -> wire.withPlaintextDataField(plaintext));
        VerificationException failure = assertThrows(VerificationException.class,
                () -> receiving(8).processSecurityFrame(wire));
        assertEquals(Failure.INVALID_DATA_FIELD, failure.getReason());
    }

    @Test
    void virtualChannelReceivesOnlyDecodedDataFields() throws VerificationException {
        Output output = new Output();
        UslpVirtualChannelReceiver receiver = receiver(output, Map.of(3, Service.ACCESS));
        UslpTransferFrame wire = new UslpTransferFrame(VARIABLE_VECTOR, VARIABLE);

        receiver.accept(wire);
        assertEquals(0, output.frames);
        assertTrue(output.data.isEmpty());

        wire.setAnnotationValue("source", "test");
        UslpTransferFrame decoded = receiving(8).processSecurityFrame(wire);
        assertTrue(decoded.isValid());
        assertTrue(decoded.isDataFieldDecoded());
        assertEquals("test", decoded.getAnnotationValue("source"));
        assertArrayEquals(hex("E5040506"), decoded.getWireDataFieldCopy());
        assertArrayEquals(VARIABLE_VECTOR, wire.getFrame());
        assertEquals(Crc16Algorithm.getCrc16(decoded.getFrame(), 0, decoded.getLength() - 2), decoded.getFecf());
        receiver.accept(decoded);
        assertEquals(1, output.frames);
        assertEquals(1, output.data.size());
        assertArrayEquals(hex("040506"), output.data.get(0));
        assertTrue(output.gaps.isEmpty());
    }

    @Test
    void requiresManagedSecurityAndStopsAtIvExhaustion() {
        byte[] nearlyExhausted = hex("1011121314151617FFFFFFFE");
        UslpSecurityAssociation.Sender truncated = new UslpSecurityAssociation.Sender(TRUNCATED_SPI, KEY, nearlyExhausted, true);
        UslpTransferFrameBuilder builder = new UslpTransferFrameBuilder(TRUNCATED).setAddress(SCID, false, VCID, 3)
                .setSecurity(new byte[6], new byte[16]);
        UslpTransferFrame draft = builder.buildTruncated(new byte[3]);
        truncated.protect(draft);
        assertArrayEquals(hex("1011121314151617FFFFFFFF"), truncated.getLastIv());
        assertThrows(IllegalStateException.class, () -> truncated.protect(draft));
        assertThrows(IllegalArgumentException.class, () -> new UslpFrameConfiguration(
                false, 50, 0, true, OPTIONAL, 1, 1, 27).withSecurityLengths(14, 16, 6, 16));
        assertThrows(IllegalArgumentException.class, () -> new UslpVirtualChannelSender(VARIABLE, SCID, false, VCID));
    }

    @Test
    void supportsOpaqueFieldsAndSuppliesNewValuesForEachFrame() {
        UslpFrameConfiguration profile = new UslpFrameConfiguration(true, 23, 1, true, REQUIRED, 1, 1)
                .withSecurityLengths(3, 0);
        AtomicInteger insert = new AtomicInteger(10);
        AtomicInteger ocf = new AtomicInteger(20);
        AtomicInteger security = new AtomicInteger(30);
        UslpVirtualChannelSender sender = new UslpVirtualChannelSender(profile, SCID, false, VCID,
                () -> new byte[]{(byte) insert.getAndIncrement()},
                () -> new byte[]{(byte) ocf.getAndIncrement(), 0, 0, 0},
                length -> new byte[]{(byte) security.getAndIncrement(), 3, 0}, null);
        byte[] sdu = hex("01020304050607");
        List<UslpTransferFrame> sent = sender.sendMapAccess(3, sdu, false);
        assertEquals(4, sent.size());
        for (int j = 0; j < sent.size(); ++j) {
            UslpTransferFrame frame = sent.get(j);
            assertArrayEquals(new byte[]{(byte) (10 + j)}, frame.getInsertZoneCopy());
            assertArrayEquals(new byte[]{(byte) (20 + j), 0, 0, 0}, frame.getOcfCopy());
            assertArrayEquals(new byte[]{(byte) (30 + j), 3, 0}, frame.getSecurityHeaderCopy());
        }
        UslpTransferFrame first = UslpTransferFrame.decodingFunction(address -> ((address >>> 1) & 15) == 3
                ? profile : null).apply(sent.get(0).getFrame());
        assertEquals(0, first.getSecurityTrailerLength());
        assertArrayEquals(sent.get(0).getWireDataFieldCopy(), first.getDataFieldCopy());
        UslpTransferFrame rebuilt = new UslpTransferFrameBuilder(profile)
                .setAddress(SCID, false, VCID, 3).setSequence(false, false, 0)
                .setInsertZone(first.getInsertZoneCopy()).setOcf(first.getOcfCopy())
                .setSecurity(first.getSecurityHeaderCopy(), first.getSecurityTrailerCopy())
                .buildWithWireDataField(first.getWireDataFieldCopy());
        assertArrayEquals(first.getFrame(), rebuilt.getFrame());
        Output output = new Output();
        UslpVirtualChannelReceiver receiver = receiver(output, Map.of(3, Service.ACCESS));
        sent.stream().map(wire -> wire.withPlaintextDataField(wire.getWireDataFieldCopy())).forEach(receiver);
        assertArrayEquals(sdu, output.data.get(0));
    }

    private static UslpTransferFrame changed(UslpTransferFrame frame, int offset, boolean repairFecf) {
        return changed(frame, offset, 1, repairFecf);
    }

    private static UslpTransferFrame changed(UslpTransferFrame frame, int offset, int mask, boolean repairFecf) {
        byte[] bytes = frame.getFrameCopy();
        bytes[offset] ^= (byte) mask;
        if (repairFecf) {
            ByteBuffer.wrap(bytes).putShort(bytes.length - 2, Crc16Algorithm.getCrc16(bytes, 0, bytes.length - 2));
        }
        return new UslpTransferFrame(bytes, VARIABLE);
    }

    private static UslpVirtualChannelSender sender(UslpFrameConfiguration profile) {
        return new UslpVirtualChannelSender(profile, SCID, false, VCID,
                profile.isFixedLength() ? () -> hex("1122") : null,
                profile.isFixedLength() ? () -> hex("12345678") : null, byte[]::new, byte[]::new);
    }

    private static List<UslpTransferFrame> protect(List<UslpTransferFrame> frames,
                                                   SecurityProcessor.Sender<UslpTransferFrame> security) {
        return frames.stream().map(security::protect)
                .collect(Collectors.toList());
    }

    private static Consumer<UslpTransferFrame> securedReception(SecurityProcessor.Receiver<UslpTransferFrame> security,
                                                               Output output, Map<Integer, Service> services) {
        UslpVirtualChannelReceiver receiver = receiver(output, services);
        return wire -> {
            if (wire.isValid()) {
                try {
                    receiver.accept(security.processSecurityFrame(wire));
                } catch (VerificationException e) {
                    output.failures.add(e.getReason());
                }
            }
        };
    }

    private static UslpVirtualChannelReceiver receiver(Output output, Map<Integer, Service> services) {
        UslpVirtualChannelReceiver receiver = new UslpVirtualChannelReceiver(SCID, false, VCID, services, 100);
        receiver.register(output);
        return receiver;
    }

    private static UslpSecurityAssociation.Sender sending() {
        return new UslpSecurityAssociation.Sender(SPI, KEY, INITIAL_IV, false);
    }

    private static UslpSecurityAssociation.Receiver receiving(long window) {
        return new UslpSecurityAssociation.Receiver(SPI, KEY, INITIAL_IV, false, window);
    }

    private static byte[] hex(String value) {
        return StringUtil.toByteArray(value);
    }

    private static final class Output implements IVirtualChannelReceiverOutput {
        private final List<Failure> failures = new ArrayList<>();
        private final List<byte[]> data = new ArrayList<>();
        private final List<long[]> gaps = new ArrayList<>();
        private final ByteArrayOutputStream octets = new ByteArrayOutputStream();
        private int frames;

        @Override
        public void transferFrameReceived(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame frame) {
            ++frames;
        }

        @Override
        public void gapDetected(AbstractVirtualChannelReceiver<?> vc, long expected, long received, long missing) {
            gaps.add(new long[]{expected, received, missing});
        }

        @Override
        public void accessSduExtracted(AbstractVirtualChannelReceiver<?> vc, UslpTransferFrame firstFrame, byte[] sdu) {
            data.add(sdu);
        }

        @Override
        public void spacePacketExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame firstFrame,
                                         byte[] packet, boolean quality, List<PacketGap> packetGaps) {
            assertTrue(quality);
            data.add(packet);
        }

        @Override
        public void octetStreamDataExtracted(AbstractVirtualChannelReceiver<?> vc, UslpTransferFrame frame, byte[] data) {
            octets.writeBytes(data);
        }
    }
}
