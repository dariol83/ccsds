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

import eu.dariolucia.ccsds.tmtc.algorithm.BchCltuAlgorithm;
import eu.dariolucia.ccsds.tmtc.coding.UslpCltuCodec;
import eu.dariolucia.ccsds.tmtc.coding.UslpFrameBatch;
import eu.dariolucia.ccsds.tmtc.datalink.builder.UslpTransferFrameBuilder;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.AbstractVirtualChannelReceiver;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.IVirtualChannelReceiverOutput;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.TransferFrameReceiver;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.UslpVirtualChannelReceiver;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.UslpVirtualChannelReceiver.Service;
import eu.dariolucia.ccsds.tmtc.datalink.channel.sender.AbstractVirtualChannelSender;
import eu.dariolucia.ccsds.tmtc.datalink.channel.sender.UslpVirtualChannelSender;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpFrameConfiguration;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame;
import eu.dariolucia.ccsds.tmtc.util.StringUtil;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpFrameConfiguration.OcfPolicy.*;
import static eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame.ConstructionRule.*;
import static org.junit.jupiter.api.Assertions.*;

class UslpPhaseThreeTest {

    private static final byte[] EMPTY = new byte[0];
    private static final int SCID = 0x8123;
    private static final int VCID = 5;
    private static final UslpFrameConfiguration FIXED = new UslpFrameConfiguration(true, 23, 0, true, FORBIDDEN, 1, 1);
    private static final UslpFrameConfiguration VARIABLE = new UslpFrameConfiguration(false, 21, 0, true, FORBIDDEN, 1, 1);
    private static final UslpFrameConfiguration TRUNCATED = new UslpFrameConfiguration(false, 21, 0, true, FORBIDDEN, 1, 1, 8);

    @Test
    void reassemblesVcAndMapAccessAndIgnoresFixedFrameFill() {
        for (UslpFrameConfiguration profile : List.of(FIXED, VARIABLE)) {
            UslpVirtualChannelSender sender = sender(profile);
            Output output = new Output();
            UslpVirtualChannelReceiver receiver = receiver(output, Map.of(0, Service.ACCESS, 3, Service.ACCESS));
            byte[] data = payload(24);
            List<UslpTransferFrame> vc = sender.sendVcAccess(data, false, EMPTY, null);
            List<UslpTransferFrame> map = sender.sendMapAccess(3, data, true, EMPTY, null);
            assertEquals(3, vc.size());
            assertEquals(3, map.size());
            for (int i = 0; i < vc.size(); i++) {
                receiver.accept(vc.get(i));
                receiver.accept(map.get(i));
            }
            assertEquals(2, output.sdus.size());
            assertArrayEquals(data, output.sdus.get(0));
            assertArrayEquals(data, output.sdus.get(1));
            assertEquals(List.of(vc.get(0), map.get(0)), output.starts);
            if (profile.isFixedLength()) {
                assertEquals(ACCESS_START, vc.get(0).getConstructionRule());
                assertEquals(ACCESS_CONTINUATION, vc.get(2).getConstructionRule());
                assertEquals(UslpTransferFrame.NO_BOUNDARY, vc.get(0).getPointer().orElseThrow());
                assertEquals(3, vc.get(2).getPointer().orElseThrow());
                assertArrayEquals(new byte[6], Arrays.copyOfRange(vc.get(2).getDataZoneCopy(), 4, 10));
            } else {
                assertEquals(START_SEGMENT, vc.get(0).getConstructionRule());
                assertEquals(CONTINUING_SEGMENT, vc.get(1).getConstructionRule());
                assertEquals(LAST_SEGMENT, vc.get(2).getConstructionRule());
            }
            assertTrue(output.gaps.isEmpty());
        }
    }

    @Test
    void accessLossDiscardsIncompleteSduAndRecoversAtNextStart() {
        for (UslpFrameConfiguration profile : List.of(FIXED, VARIABLE)) {
            UslpVirtualChannelSender sender = sender(profile);
            Output output = new Output();
            UslpVirtualChannelReceiver receiver = receiver(output, Map.of(3, Service.ACCESS, 4, Service.ACCESS));
            List<UslpTransferFrame> damaged = sender.sendMapAccess(3, payload(24), false, EMPTY, null);
            receiver.accept(damaged.get(0));
            receiver.accept(damaged.get(2));
            byte[] good = {4, 5};
            sender.sendMapAccess(4, good, false, EMPTY, null).forEach(receiver);
            assertEquals(1, output.gaps.size());
            assertArrayEquals(new long[]{1, 2, 1}, output.gaps.get(0));
            assertEquals(1, output.sdus.size());
            assertArrayEquals(good, output.sdus.get(0));
        }
    }

    @Test
    void mapOctetStreamSharesCountersWithAccessAndKeepsChunksAfterLoss() {
        UslpVirtualChannelSender sender = sender(VARIABLE);
        Output output = new Output();
        UslpVirtualChannelReceiver receiver = receiver(output, Map.of(0, Service.ACCESS, 3, Service.OCTET_STREAM));
        sender.sendVcAccess(new byte[]{1}, false, EMPTY, null).forEach(receiver);
        byte[] stream = payload(25);
        List<UslpTransferFrame> frames = sender.sendMapOctetStream(3, stream, false, null);
        assertEquals(3, frames.size());
        for (int i = 0; i < frames.size(); i++) {
            assertEquals(i + 1, frames.get(i).getVirtualChannelFrameCount());
            assertEquals(OCTET_STREAM, frames.get(i).getConstructionRule());
            assertEquals(UslpTransferFrame.OCTET_STREAM_UPID, frames.get(i).getProtocolIdentifier());
        }
        receiver.accept(frames.get(0));
        receiver.accept(frames.get(2));
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        output.chunks.forEach(received::writeBytes);
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        expected.write(stream, 0, 10);
        expected.write(stream, 20, 5);
        assertArrayEquals(expected.toByteArray(), received.toByteArray());
        assertArrayEquals(new long[]{2, 3, 1}, output.gaps.get(0));
        assertThrows(IllegalStateException.class, () -> sender(FIXED).sendMapOctetStream(3, stream, false, null));
    }

    @Test
    void accessRejectsMissingCounterForSegmentationAndBoundsSduReassembly() {
        UslpFrameConfiguration noCounter = new UslpFrameConfiguration(false, 18, 0, false, FORBIDDEN, 0, 0);
        assertThrows(IllegalArgumentException.class, () -> sender(noCounter).sendVcAccess(payload(11), false, EMPTY, null));

        Output output = new Output();
        UslpVirtualChannelReceiver receiver = new UslpVirtualChannelReceiver(SCID, false, VCID, Map.of(0, Service.ACCESS), 11);
        receiver.register(output);
        UslpVirtualChannelSender sender = sender(VARIABLE);
        sender.sendVcAccess(payload(18), false, EMPTY, null).forEach(receiver);
        sender.sendVcAccess(new byte[]{7}, false, EMPTY, null).forEach(receiver);
        assertEquals(1, output.gaps.size());
        assertArrayEquals(new long[]{1, 1, -1}, output.gaps.get(0));
        assertEquals(1, output.sdus.size());
        assertArrayEquals(new byte[]{7}, output.sdus.get(0));
    }

    @Test
    void annexDWireVectorHasImplicitExpeditedServiceAndNoOrdinaryFields() {
        UslpVirtualChannelSender sender = sender(TRUNCATED);
        Output output = new Output();
        UslpVirtualChannelReceiver receiver = receiver(output, Map.of(3, Service.ACCESS));
        sender.sendMapAccess(3, new byte[]{8}, true, EMPTY, null).forEach(receiver);
        UslpTransferFrame truncated = sender.sendTruncatedMapAccess(3, new byte[]{1, 2, 3});
        // Independently laid out 32-bit address, EFPH flag, UPID and SDU.
        assertArrayEquals(StringUtil.toByteArray("C81230A7E5010203"), truncated.getFrame());
        assertTrue(truncated.isTruncated());
        assertTrue(truncated.isExpedited());
        assertTrue(truncated.isValid());
        assertFalse(truncated.isFecfPresent());
        assertFalse(truncated.isOcfPresent());
        assertEquals(-1, truncated.getVirtualChannelFrameCount());
        assertEquals(4, truncated.getDataFieldStart());
        assertArrayEquals(EMPTY, truncated.getInsertZoneCopy());
        receiver.accept(truncated);
        List<UslpTransferFrame> next = sender.sendMapAccess(3, new byte[]{9}, true, EMPTY, null);
        assertEquals(1, next.get(0).getVirtualChannelFrameCount());
        next.forEach(receiver);
        assertEquals(3, output.sdus.size());
        assertArrayEquals(new byte[]{1, 2, 3}, output.sdus.get(1));
        assertTrue(output.gaps.isEmpty());

        assertThrows(IllegalArgumentException.class, () -> new UslpTransferFrame(truncated.getFrame(), VARIABLE));
        byte[] invalid = truncated.getFrameCopy();
        invalid[4] = (byte) 0xE0;
        assertThrows(IllegalArgumentException.class, () -> new UslpTransferFrame(invalid, TRUNCATED));
        assertThrows(IllegalArgumentException.class, () -> sender.sendTruncatedMapAccess(3, new byte[]{1}));
    }

    @Test
    void oidPatternContinuesAcrossFramesAndInsertAndOcfServicesReceiveFields() {
        UslpFrameConfiguration profile = new UslpFrameConfiguration(true, 29, 2, true, REQUIRED, 1, 1);
        byte[] insert = {1, 2};
        byte[] ocf = {3, 4, 5, 6};
        UslpVirtualChannelSender idleSender = new UslpVirtualChannelSender(profile, SCID, false, 63, () -> insert, () -> ocf, null);
        AbstractVirtualChannelSender<UslpTransferFrame> sender = idleSender;
        List<UslpTransferFrame> idleFrames = new ArrayList<>();
        sender.register((vc, frame, bufferedBytes) -> {
            assertSame(sender, vc);
            assertEquals(0, bufferedBytes);
            idleFrames.add(frame);
        });
        sender.dispatchIdle(new byte[]{0x55});
        assertThrows(IllegalArgumentException.class, () -> idleSender.dispatchIdle(new byte[]{9}, ocf));
        byte[] nextInsert = {7, 8};
        idleSender.dispatchIdle(nextInsert, ocf);
        assertEquals(2, sender.getNbOfEmittedFrames());
        UslpTransferFrame first = idleFrames.get(0);
        UslpTransferFrame second = idleFrames.get(1);
        assertEquals(0, first.getVirtualChannelFrameCount());
        assertEquals(1, second.getVirtualChannelFrameCount());
        assertArrayEquals(nextInsert, second.getInsertZoneCopy());
        assertTrue(first.isIdleFrame());
        assertTrue(first.isValid());
        assertEquals(63, first.getVirtualChannelId());
        assertEquals(9, first.getPointer().orElseThrow());
        assertEquals(31, first.getProtocolIdentifier());
        assertArrayEquals(StringUtil.toByteArray("FFFFFFFF6DB6D861451F"), first.getDataZoneCopy());
        assertArrayEquals(StringUtil.toByteArray("11F19716723CBE7E00B1"), second.getDataZoneCopy());

        TransferFrameReceiver<UslpTransferFrame> services = new TransferFrameReceiver<>();
        List<UslpTransferFrame> delivered = new ArrayList<>();
        services.registerMasterChannel(SCID, delivered::add);
        List<byte[]> inserts = new ArrayList<>();
        List<byte[]> ocfs = new ArrayList<>();
        services.setInsertOutput((frame, bytes) -> inserts.add(bytes));
        services.setOcfOutput((frame, bytes) -> ocfs.add(bytes));
        services.accept(first);
        assertArrayEquals(insert, inserts.get(0));
        assertArrayEquals(ocf, ocfs.get(0));
        assertTrue(delivered.isEmpty());

        UslpTransferFrame formatted = new UslpTransferFrameBuilder(profile).setAddress(SCID, false, VCID, 0)
                .setSequence(false, false, 0).setInsertZone(new byte[2]).setOcf(new byte[4]).setDataZone(ACCESS_START, 5, 2, payload(10)).build();
        byte[] draft = formatted.getFrameCopy();
        Arrays.fill(draft, draft.length - 2, draft.length, (byte) 0);
        UslpTransferFrame completed = UslpTransferFrameBuilder.completeVirtualChannelFrame(draft, profile, insert, ocf);
        assertTrue(completed.isValid());
        services.accept(completed);
        services.accept(new UslpTransferFrame(draft, profile));
        assertEquals(List.of(completed), delivered);
        assertArrayEquals(insert, inserts.get(1));
        assertArrayEquals(ocf, ocfs.get(1));
        assertEquals(2, inserts.size());
        assertThrows(IllegalArgumentException.class, () -> services.registerVirtualChannel(SCID, VCID, delivered::add));

        TransferFrameReceiver<UslpTransferFrame> vcServices = new TransferFrameReceiver<>();
        List<UslpTransferFrame> vcFrames = new ArrayList<>();
        vcServices.registerVirtualChannel(SCID, VCID, vcFrames::add);
        UslpTransferFrame mcf = UslpTransferFrameBuilder.completeMasterChannelFrame(completed.getFrame(), profile, new byte[]{8, 9});
        vcServices.accept(mcf);
        assertEquals(List.of(mcf), vcFrames);
        assertArrayEquals(ocf, mcf.getOcfCopy());
    }

    @Test
    void idleDispatchUsesOnlyTheReservedFixedLengthChannel() {
        assertThrows(IllegalStateException.class, () -> sender(FIXED).dispatchIdle(EMPTY));
        assertThrows(IllegalArgumentException.class, () -> new UslpVirtualChannelSender(VARIABLE, SCID, false, 63));
        UslpVirtualChannelSender idle = new UslpVirtualChannelSender(FIXED, SCID, false, 63);
        assertThrows(IllegalStateException.class,
                () -> idle.sendVcAccess(new byte[]{1}, false, EMPTY, null));
        assertThrows(IllegalStateException.class, () -> idle.sendVcPackets(List.of(), false, EMPTY, null));
        assertEquals(0, idle.getNbOfEmittedFrames());
    }

    @Test
    void frameServiceCanAppendOptionalOcfToVariableFrame() {
        UslpFrameConfiguration profile = new UslpFrameConfiguration(false, 30, 0, true, OPTIONAL, 1, 1);
        UslpTransferFrame draft = sender(profile).sendVcAccess(new byte[]{1, 2}, false, EMPTY, null).get(0);
        byte[] ocf = {1, 2, 3, 4};
        UslpTransferFrame completed = UslpTransferFrameBuilder.completeVirtualChannelFrame(draft.getFrame(), profile, EMPTY, ocf);
        assertEquals(draft.getLength() + 4, completed.getLength());
        assertArrayEquals(draft.getDataZoneCopy(), completed.getDataZoneCopy());
        assertArrayEquals(ocf, completed.getOcfCopy());
        assertTrue(completed.isValid());
    }

    @Test
    void cltuBatchesDelimitOrdinaryAndTruncatedFramesAndValidateCoding() {
        UslpFrameBatch batch = new UslpFrameBatch(3, (scid, vcid) -> {
            if (scid != SCID) {
                return null;
            }
            return vcid == VCID ? TRUNCATED : vcid == 6 ? VARIABLE : null;
        });
        UslpVirtualChannelSender sender = sender(TRUNCATED);
        List<UslpTransferFrame> ordinary = List.of(
                sender.sendVcAccess(payload(7), false, EMPTY, null).get(0),
                new UslpVirtualChannelSender(VARIABLE, SCID, false, 6).sendVcAccess(payload(4), true, EMPTY, null).get(0));
        List<UslpTransferFrame> truncated = List.of(sender.sendTruncatedMapAccess(1, payload(3)),
                sender.sendTruncatedMapAccess(2, new byte[]{8, 9, 10}));
        for (boolean randomized : new boolean[]{true, false}) {
            UslpCltuCodec codec = new UslpCltuCodec(batch, randomized);
            for (List<UslpTransferFrame> frames : List.of(ordinary, truncated)) {
                byte[] raw = codec.encode(frames);
                assertFrames(frames, codec.decode(raw));
                raw[9] ^= 2; // The first BCH block's parity octet.
                assertThrows(IllegalArgumentException.class, () -> codec.decode(raw));
            }
            assertThrows(IllegalArgumentException.class, () -> codec.encode(List.of(ordinary.get(0), truncated.get(0))));
        }
        byte[] mixed = new byte[ordinary.get(0).getLength() + truncated.get(0).getLength()];
        System.arraycopy(ordinary.get(0).getFrame(), 0, mixed, 0, ordinary.get(0).getLength());
        System.arraycopy(truncated.get(0).getFrame(), 0, mixed, ordinary.get(0).getLength(), truncated.get(0).getLength());
        assertThrows(IllegalArgumentException.class, () -> batch.unpack(mixed, 0));
        byte[] payload = batch.pack(ordinary);
        payload[payload.length - 1] ^= 1;
        assertThrows(IllegalArgumentException.class, () -> new UslpCltuCodec(batch, false).decode(BchCltuAlgorithm.encode(payload)));
        assertThrows(IllegalArgumentException.class, () -> new UslpFrameBatch(1, (sc, vc) -> TRUNCATED).pack(ordinary));
    }

    @Test
    void randomizedCltuCanExceedOneMaximumLengthFrame() {
        UslpFrameConfiguration large = new UslpFrameConfiguration(false, 65536, 0, false, FORBIDDEN, 1, 1);
        UslpVirtualChannelSender sender = sender(large);
        List<UslpTransferFrame> frames = sender.sendVcAccess(payload(70000), false, EMPTY, null);
        UslpCltuCodec codec = new UslpCltuCodec(new UslpFrameBatch(2, (sc, vc) -> large), true);
        assertFrames(frames, codec.decode(codec.encode(frames)));
    }

    private static void assertFrames(List<UslpTransferFrame> expected, List<UslpTransferFrame> actual) {
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            assertArrayEquals(expected.get(i).getFrame(), actual.get(i).getFrame());
        }
    }

    private static UslpVirtualChannelSender sender(UslpFrameConfiguration profile) {
        return new UslpVirtualChannelSender(profile, SCID, false, VCID);
    }

    private static UslpVirtualChannelReceiver receiver(Output output, Map<Integer, Service> services) {
        UslpVirtualChannelReceiver receiver = new UslpVirtualChannelReceiver(SCID, false, VCID, services, 100);
        receiver.register(output);
        return receiver;
    }

    private static byte[] payload(int size) {
        byte[] data = new byte[size];
        for (int i = 0; i < size; i++) {
            data[i] = (byte) i;
        }
        return data;
    }

    private static final class Output implements IVirtualChannelReceiverOutput {
        private final List<UslpTransferFrame> starts = new ArrayList<>();
        private final List<byte[]> sdus = new ArrayList<>();
        private final List<byte[]> chunks = new ArrayList<>();
        private final List<long[]> gaps = new ArrayList<>();

        @Override
        public void accessSduExtracted(AbstractVirtualChannelReceiver<?> vc, UslpTransferFrame firstFrame, byte[] sdu) {
            starts.add(firstFrame);
            sdus.add(sdu);
        }

        @Override
        public void octetStreamDataExtracted(AbstractVirtualChannelReceiver<?> vc, UslpTransferFrame frame, byte[] data) {
            chunks.add(data);
        }

        @Override
        public void gapDetected(AbstractVirtualChannelReceiver<?> vc, long expected, long received, long missing) {
            gaps.add(new long[]{expected, received, missing});
        }
    }
}
