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

import eu.dariolucia.ccsds.tmtc.coding.ChannelDecoder;
import eu.dariolucia.ccsds.tmtc.datalink.builder.UslpTransferFrameBuilder;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.AbstractVirtualChannelReceiver;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.UslpVirtualChannelReceiver;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.IVirtualChannelReceiverOutput;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.PacketGap;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.AbstractTransferFrame;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.demux.VirtualChannelReceiverDemux;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.demux.VirtualChannelSpacePacketDemuxMapper;
import eu.dariolucia.ccsds.tmtc.datalink.channel.sender.IVirtualChannelSenderOutput;
import eu.dariolucia.ccsds.tmtc.datalink.channel.sender.UslpVirtualChannelSender;
import eu.dariolucia.ccsds.tmtc.datalink.channel.sender.function.VirtualChannelSenderSpacePacketFlatMapper;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpFrameConfiguration;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame;
import eu.dariolucia.ccsds.tmtc.transport.builder.EncapsulationPacketBuilder;
import eu.dariolucia.ccsds.tmtc.transport.pdu.EncapsulationPacket;
import eu.dariolucia.ccsds.tmtc.transport.pdu.IPacket;
import eu.dariolucia.ccsds.tmtc.transport.pdu.SpacePacket;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpFrameConfiguration.OcfPolicy.FORBIDDEN;
import static eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpFrameConfiguration.OcfPolicy.REQUIRED;
import static eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame.ConstructionRule.*;
import static org.junit.jupiter.api.Assertions.*;

class UslpPacketServiceTest {
    private static final byte[] EMPTY = new byte[0];
    private static final UslpFrameConfiguration FIXED = new UslpFrameConfiguration(true, 23, 0, true, FORBIDDEN, 1, 1);
    private static final UslpFrameConfiguration VARIABLE = new UslpFrameConfiguration(false, 21, 0, true, FORBIDDEN, 1, 1);

    @Test
    void fixedPackingUsesAuthoritativePointersAndDiscardsIdleFill() {
        SpacePacket first = packet(1, 11);
        SpacePacket second = packet(2, 1);
        IPacket third = EncapsulationPacketBuilder.create()
                .setEncapsulationProtocolId(EncapsulationPacket.ProtocolIdType.PROTOCOL_ID_LTP)
                .setData(new byte[]{1, 2}).build();
        List<UslpTransferFrame> frames = sender(FIXED).sendVcPackets(List.of(first, second, third), false, EMPTY, null);
        assertEquals(3, frames.size());
        assertEquals(0, frames.get(0).getPointer().orElseThrow());
        assertEquals(7, frames.get(1).getPointer().orElseThrow());
        assertEquals(4, frames.get(2).getPointer().orElseThrow());
        assertArrayEquals(Arrays.copyOfRange(first.getPacket(), 10, 17),
                Arrays.copyOf(frames.get(1).getDataZoneCopy(), 7));
        List<IPacket> received = new ArrayList<>();
        UslpVirtualChannelReceiver receiver = receiver(received);
        ChannelDecoder<UslpTransferFrame> decoder =
                ChannelDecoder.create(UslpTransferFrame.decodingFunction(FIXED)).configure();
        frames.forEach(frame -> receiver.accept(decoder.apply(frame.getFrame())));
        assertEquals(List.of(first, second, third), received);
    }

    @Test
    void fixedLossSkipsContinuationAndRecoversAtNextPointer() {
        SpacePacket lost = packet(1, 17);
        SpacePacket recovered = packet(2, 1);
        List<UslpTransferFrame> frames = sender(FIXED).sendVcPackets(List.of(lost, recovered), false, EMPTY, null);
        assertEquals(UslpTransferFrame.NO_BOUNDARY, frames.get(1).getPointer().orElseThrow());
        assertEquals(3, frames.get(2).getPointer().orElseThrow());
        ReceptionLog log = new ReceptionLog();
        UslpVirtualChannelReceiver receiver = new UslpVirtualChannelReceiver(0x8123, false, 5, 100);
        receiver.register(log);
        receiver.accept(frames.get(0));
        frames.subList(2, frames.size()).forEach(receiver);
        assertEquals(2, log.packets.size());
        assertPartial(log.packets.get(0), frames.get(0), lost, 10);
        assertArrayEquals(recovered.getPacket(), log.packets.get(1).data);
        assertTrue(log.packets.get(1).quality);
        assertEquals(1, log.gaps.size());
        assertArrayEquals(new long[]{1, 2, 1}, log.gaps.get(0));
    }

    @Test
    void variableSegmentationLossAndIndependentQos() {
        UslpVirtualChannelSender sender = sender(VARIABLE);
        SpacePacket lost = packet(4, 17);
        SpacePacket good = packet(5, 15);
        SpacePacket expedited = packet(6, 1);
        List<UslpTransferFrame> damaged = sender.sendMapPackets(3, List.of(lost), false, EMPTY, null);
        List<UslpTransferFrame> next = sender.sendMapPackets(4, List.of(good), false, EMPTY, null);
        UslpTransferFrame expeditedFrame = sender.sendMapPackets(3, List.of(expedited), true, EMPTY, null).get(0);
        assertEquals(List.of(START_SEGMENT, CONTINUING_SEGMENT, LAST_SEGMENT),
                List.of(damaged.get(0).getConstructionRule(), damaged.get(1).getConstructionRule(),
                        damaged.get(2).getConstructionRule()));
        assertEquals(3, next.get(0).getVirtualChannelFrameCount());
        assertEquals(0, expeditedFrame.getVirtualChannelFrameCount());
        ReceptionLog log = new ReceptionLog();
        UslpVirtualChannelReceiver receiver = new UslpVirtualChannelReceiver(0x8123, false, 5, 100, 3, 4);
        receiver.register(log);
        receiver.accept(damaged.get(0));
        receiver.accept(damaged.get(2));
        receiver.accept(next.get(0));
        receiver.accept(expeditedFrame);
        next.subList(1, next.size()).forEach(receiver);
        assertEquals(3, log.packets.size());
        assertPartial(log.packets.get(0), damaged.get(0), lost, 10);
        assertArrayEquals(expedited.getPacket(), log.packets.get(1).data);
        assertArrayEquals(good.getPacket(), log.packets.get(2).data);
        assertTrue(log.packets.get(1).quality);
        assertTrue(log.packets.get(2).quality);
        assertEquals(3, ((UslpTransferFrame) log.packets.get(1).firstFrame).getMapId());
        assertEquals(4, ((UslpTransferFrame) log.packets.get(2).firstFrame).getMapId());
        assertEquals(1, log.gaps.size());
        assertArrayEquals(new long[]{1, 2, 1}, log.gaps.get(0));
    }

    @Test
    void variableCounterWrapAndCorruptFrames() {
        UslpVirtualChannelSender sender = sender(VARIABLE);
        SpacePacket small = packet(1, 1);
        for (int i = 0; i < 255; ++i) {
            sender.sendVcPackets(List.of(small), false, EMPTY, null);
        }
        SpacePacket large = packet(2, 5);
        List<UslpTransferFrame> frames = sender.sendVcPackets(List.of(large), false, EMPTY, null);
        assertEquals(255, frames.get(0).getVirtualChannelFrameCount());
        assertEquals(0, frames.get(1).getVirtualChannelFrameCount());
        List<IPacket> received = new ArrayList<>();
        UslpVirtualChannelReceiver receiver = receiver(received);
        receiver.accept(frames.get(0));
        byte[] corrupt = frames.get(1).getFrameCopy();
        corrupt[corrupt.length - 1] ^= 1;
        receiver.accept(new UslpTransferFrame(corrupt, VARIABLE));
        assertTrue(received.isEmpty());
        receiver.accept(frames.get(1));
        receiver.accept(frames.get(1));
        assertEquals(List.of(large), received);
    }

    @Test
    void extractsBlockedVariablePacketsAndRejectsImpossibleLength() {
        UslpFrameConfiguration profile = new UslpFrameConfiguration(false, 64, 0, false, FORBIDDEN, 1, 1);
        SpacePacket first = packet(1, 1);
        SpacePacket second = packet(2, 2);
        byte[] block = Arrays.copyOf(first.getPacket(), first.getLength() + second.getLength());
        System.arraycopy(second.getPacket(), 0, block, first.getLength(), second.getLength());
        UslpTransferFrameBuilder builder = new UslpTransferFrameBuilder(profile).setAddress(0x8123, false, 5, 0);
        List<IPacket> received = new ArrayList<>();
        UslpVirtualChannelReceiver receiver = receiver(received);
        receiver.accept(builder.setSequence(false, false, 0)
                .setDataZone(UNSEGMENTED, 0, -1, new byte[]{(byte) 0xE3, 0, 0, 0, -1, -1, -1, -1}).build());
        receiver.accept(builder.setSequence(false, false, 1).setDataZone(UNSEGMENTED, 0, -1, block).build());
        assertEquals(List.of(first, second), received);
    }

    @Test
    void absentCountKeepsPacketsWithinOneFixedFrame() {
        UslpFrameConfiguration profile = new UslpFrameConfiguration(true, 20, 0, false, FORBIDDEN, 0, 0);
        SpacePacket first = packet(1, 1);
        SpacePacket second = packet(2, 1);
        List<UslpTransferFrame> frames = sender(profile).sendVcPackets(List.of(first, second), false, EMPTY, null);
        assertEquals(2, frames.size());
        List<IPacket> received = new ArrayList<>();
        frames.forEach(receiver(received));
        assertEquals(List.of(first, second), received);
        assertThrows(IllegalArgumentException.class,
                () -> sender(profile).sendVcPackets(List.of(packet(3, 5)), false, EMPTY, null));
    }

    @Test
    void commonReceiverReportsTheStartingFrameThroughTheDemux() {
        for (UslpFrameConfiguration profile : List.of(FIXED, VARIABLE)) {
            SpacePacket packet = packet(1, 21);
            UslpVirtualChannelSender sender = sender(profile);
            List<UslpTransferFrame> frames = sender.sendMapPackets(3, List.of(packet), false, EMPTY, null);
            List<UslpTransferFrame> firstFrames = new ArrayList<>();
            List<AbstractTransferFrame> receivedFrames = new ArrayList<>();
            List<IPacket> received = new ArrayList<>();
            AbstractVirtualChannelReceiver<UslpTransferFrame> channel =
                    new UslpVirtualChannelReceiver(0x8123, false, 5, 100, 3);
            IVirtualChannelReceiverOutput listener = new IVirtualChannelReceiverOutput() {
                @Override
                public void transferFrameReceived(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame frame) {
                    assertSame(channel, vc);
                    receivedFrames.add(frame);
                }

                @Override
                public void spacePacketExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame firstFrame,
                                                 byte[] data, boolean qualityIndicator) {
                    assertSame(channel, vc);
                    assertTrue(qualityIndicator);
                    firstFrames.add((UslpTransferFrame) firstFrame);
                    received.add(new SpacePacket(data, qualityIndicator));
                }
            };
            channel.register(listener);
            VirtualChannelReceiverDemux demux = new VirtualChannelReceiverDemux(channel);
            frames.forEach(demux);
            assertEquals(List.of(packet), received);
            assertEquals(1, firstFrames.size());
            assertSame(frames.get(0), firstFrames.get(0));
            assertEquals(frames, receivedFrames);

            channel.deregister(listener);
            sender.sendMapPackets(3, List.of(packet), false, EMPTY, null).forEach(demux);
            assertEquals(1, received.size());
            assertEquals(frames, receivedFrames);
            assertEquals(5, channel.getVirtualChannelId());
        }
    }

    @Test
    void shortLastSegmentReportsPartialEncapsulationPacketAndUnknownFrameGap() {
        EncapsulationPacket lost = EncapsulationPacketBuilder.create()
                .setEncapsulationProtocolId(EncapsulationPacket.ProtocolIdType.PROTOCOL_ID_LTP)
                .setData(new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10}).build();
        UslpTransferFrameBuilder builder = new UslpTransferFrameBuilder(VARIABLE).setAddress(0x8123, false, 5, 0);
        UslpTransferFrame first = builder.setSequence(false, false, 0)
                .setDataZone(START_SEGMENT, 0, -1, Arrays.copyOf(lost.getPacket(), 6)).build();
        UslpTransferFrame last = builder.setSequence(false, false, 1)
                .setDataZone(LAST_SEGMENT, 0, -1, Arrays.copyOfRange(lost.getPacket(), 6, 8)).build();
        ReceptionLog log = new ReceptionLog();
        UslpVirtualChannelReceiver receiver = new UslpVirtualChannelReceiver(0x8123, false, 5, 100);
        receiver.register(log);
        receiver.accept(first);
        receiver.accept(last);

        assertEquals(1, log.packets.size());
        assertTrue(log.packets.get(0).encapsulation);
        assertPartial(log.packets.get(0), first, lost, 8);
        assertEquals(1, log.gaps.size());
        assertArrayEquals(new long[]{1, 1, -1}, log.gaps.get(0));
    }

    @Test
    void interruptionBeforeHeaderIsKnownStillReportsGapAndRecovers() {
        UslpTransferFrameBuilder builder = new UslpTransferFrameBuilder(VARIABLE).setAddress(0x8123, false, 5, 0);
        ReceptionLog log = new ReceptionLog();
        UslpVirtualChannelReceiver receiver = new UslpVirtualChannelReceiver(0x8123, false, 5, 100);
        receiver.register(log);
        receiver.accept(builder.setSequence(false, false, 10)
                .setDataZone(START_SEGMENT, 0, -1, new byte[]{0, 1, 2}).build());
        SpacePacket good = packet(2, 1);
        receiver.accept(builder.setSequence(false, false, 11)
                .setDataZone(UNSEGMENTED, 0, -1, good.getPacket()).build());
        assertEquals(1, log.gaps.size());
        assertArrayEquals(new long[]{11, 11, -1}, log.gaps.get(0));
        assertEquals(1, log.packets.size());
        assertTrue(log.packets.get(0).quality);
        assertArrayEquals(good.getPacket(), log.packets.get(0).data);
    }

    @Test
    void sequenceResetReportsPartialPacketAndAcceptsReusedCount() {
        SpacePacket lost = packet(1, 17);
        SpacePacket good = packet(2, 1);
        UslpTransferFrameBuilder builder = new UslpTransferFrameBuilder(VARIABLE).setAddress(0x8123, false, 5, 0);
        UslpTransferFrame first = builder.setSequence(false, false, 7)
                .setDataZone(START_SEGMENT, 0, -1, Arrays.copyOf(lost.getPacket(), 9)).build();
        UslpTransferFrame next = builder.setSequence(false, false, 7)
                .setDataZone(UNSEGMENTED, 0, -1, good.getPacket()).build();
        ReceptionLog log = new ReceptionLog();
        UslpVirtualChannelReceiver receiver = new UslpVirtualChannelReceiver(0x8123, false, 5, 100);
        receiver.register(log);

        receiver.accept(first);
        receiver.accept(first); // A duplicate is ignored within the same sequence.
        receiver.processFrame(next, true);

        assertEquals(2, log.packets.size());
        assertPartial(log.packets.get(0), first, lost, 9);
        assertTrue(log.packets.get(1).quality);
        assertArrayEquals(good.getPacket(), log.packets.get(1).data);
        assertEquals(1, log.gaps.size());
        assertArrayEquals(new long[]{-1, 7, -1}, log.gaps.get(0));
    }

    @Test
    void fixedPointerEndsPartialPacketAndKeepsNewPacketInSameFrame() {
        SpacePacket lost = packet(1, 17);
        SpacePacket good = packet(2, 1);
        UslpTransferFrameBuilder builder = new UslpTransferFrameBuilder(FIXED).setAddress(0x8123, false, 5, 0);
        UslpTransferFrame first = builder.setSequence(false, false, 0)
                .setDataZone(PACKETS, 0, 0, Arrays.copyOf(lost.getPacket(), 10)).build();
        byte[] zone = Arrays.copyOfRange(lost.getPacket(), 10, 20);
        System.arraycopy(good.getPacket(), 0, zone, 3, good.getLength());
        UslpTransferFrame next = builder.setSequence(false, false, 1).setDataZone(PACKETS, 0, 3, zone).build();
        ReceptionLog log = new ReceptionLog();
        UslpVirtualChannelReceiver receiver = new UslpVirtualChannelReceiver(0x8123, false, 5, 100);
        receiver.register(log);
        receiver.accept(first);
        receiver.accept(next);
        assertEquals(2, log.packets.size());
        assertPartial(log.packets.get(0), first, lost, 13);
        assertTrue(log.packets.get(1).quality);
        assertArrayEquals(good.getPacket(), log.packets.get(1).data);
        assertEquals(1, log.gaps.size());
        assertArrayEquals(new long[]{1, 1, -1}, log.gaps.get(0));
    }

    @Test
    void initialContinuationSignalsGapEvenWithoutCounterOrHeader() {
        UslpFrameConfiguration profile = new UslpFrameConfiguration(false, 20, 0, false, FORBIDDEN, 0, 0);
        UslpTransferFrameBuilder builder = new UslpTransferFrameBuilder(profile).setAddress(0x8123, false, 5, 0);
        ReceptionLog log = new ReceptionLog();
        UslpVirtualChannelReceiver receiver = new UslpVirtualChannelReceiver(0x8123, false, 5, 100);
        receiver.register(log);
        receiver.accept(builder.setDataZone(LAST_SEGMENT, 0, -1, new byte[]{1, 2}).build());
        assertEquals(1, log.gaps.size());
        assertArrayEquals(new long[]{-1, -1, -1}, log.gaps.get(0));
        assertTrue(log.packets.isEmpty());
    }

    @Test
    void wideCounterGapsReachBothOutputSignaturesEvenWithoutPendingPacket() {
        UslpFrameConfiguration profile = new UslpFrameConfiguration(false, 40, 0, false, FORBIDDEN, 7, 7);
        UslpTransferFrameBuilder builder = new UslpTransferFrameBuilder(profile).setAddress(0x8123, false, 5, 0);
        UslpVirtualChannelReceiver receiver = new UslpVirtualChannelReceiver(0x8123, false, 5, 100);
        ReceptionLog log = new ReceptionLog();
        receiver.register(log);
        List<int[]> legacyGaps = new ArrayList<>();
        receiver.register(new IVirtualChannelReceiverOutput() {
            @Override
            public void gapDetected(AbstractVirtualChannelReceiver<?> vc, int expected, int received, int missing) {
                legacyGaps.add(new int[]{expected, received, missing});
            }
        });
        long count = 1L << 40;
        byte[] data = packet(1, 1).getPacket();
        receiver.accept(builder.setSequence(false, false, (1L << 56) - 1).setDataZone(UNSEGMENTED, 0, -1, data).build());
        receiver.accept(builder.setSequence(false, false, count).setDataZone(UNSEGMENTED, 0, -1, data).build());
        assertEquals(1, log.gaps.size());
        assertArrayEquals(new long[]{0, count, count}, log.gaps.get(0));
        assertEquals(1, legacyGaps.size());
        assertArrayEquals(new int[]{0, -1, -1}, legacyGaps.get(0));
        assertEquals(2, log.packets.size());
    }

    private static void assertPartial(PacketEvent event, UslpTransferFrame firstFrame, IPacket packet, int prefixLength) {
        assertSame(firstFrame, event.firstFrame);
        assertFalse(event.quality);
        assertArrayEquals(Arrays.copyOf(Arrays.copyOf(packet.getPacket(), prefixLength), packet.getLength()), event.data);
        assertEquals(1, event.gaps.size());
        assertEquals(prefixLength, event.gaps.get(0).getIndex());
        assertEquals(PacketGap.UNKNOWN_LENGTH, event.gaps.get(0).getLength());
    }

    private static final class ReceptionLog implements IVirtualChannelReceiverOutput {
        private final List<PacketEvent> packets = new ArrayList<>();
        private final List<long[]> gaps = new ArrayList<>();

        @Override
        public void spacePacketExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame firstFrame,
                                         byte[] data, boolean quality, List<PacketGap> packetGaps) {
            packets.add(new PacketEvent(firstFrame, data, quality, packetGaps, false));
        }

        @Override
        public void encapsulationPacketExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame firstFrame,
                                                 byte[] data, boolean quality, List<PacketGap> packetGaps) {
            packets.add(new PacketEvent(firstFrame, data, quality, packetGaps, true));
        }

        @Override
        public void gapDetected(AbstractVirtualChannelReceiver<?> vc, long expected, long received, long missing) {
            gaps.add(new long[]{expected, received, missing});
        }
    }

    private static final class PacketEvent {
        private final AbstractTransferFrame firstFrame;
        private final byte[] data;
        private final boolean quality;
        private final List<PacketGap> gaps;
        private final boolean encapsulation;

        private PacketEvent(AbstractTransferFrame firstFrame, byte[] data, boolean quality, List<PacketGap> gaps,
                            boolean encapsulation) {
            this.firstFrame = firstFrame;
            this.data = data;
            this.quality = quality;
            this.gaps = gaps;
            this.encapsulation = encapsulation;
        }
    }

    @Test
    void fixedDispatchRetainsPartialFrameAcrossCalls() {
        UslpVirtualChannelSender sender = sender(FIXED);
        List<UslpTransferFrame> sent = new ArrayList<>();
        sender.register((vc, frame, bufferedBytes) -> sent.add(frame));
        SpacePacket first = packet(1, 1);
        SpacePacket second = packet(2, 1);
        int capacity = sender.getMaxUserDataLength();

        assertEquals(capacity - first.getLength(), sender.dispatch(first));
        assertTrue(sent.isEmpty());
        assertEquals(2 * capacity - first.getLength() - second.getLength(), sender.dispatch(second));
        assertEquals(1, sent.size());
        assertThrows(IllegalStateException.class, () -> sender.sendVcPackets(List.of(first), false, EMPTY, null));
        sender.flush();
        sender.flush();
        assertEquals(2, sent.size());
        assertEquals(0, sent.get(0).getVirtualChannelFrameCount());
        assertEquals(1, sent.get(1).getVirtualChannelFrameCount());
        assertEquals(0, sent.get(0).getPointer().orElseThrow());
        assertEquals(4, sent.get(1).getPointer().orElseThrow());

        assertEquals(2, sender.sendVcPackets(List.of(first), false, EMPTY, null).get(0).getVirtualChannelFrameCount());
        UslpVirtualChannelReceiver receiver = new UslpVirtualChannelReceiver(0x8123, false, 5, 100);
        List<IPacket> received = new ArrayList<>();
        receiver.register(new IVirtualChannelReceiverOutput() {
            @Override
            public void spacePacketExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame frame,
                                             byte[] data, boolean quality) {
                assertTrue(quality);
                received.add(new SpacePacket(data, quality));
            }
        });
        sent.forEach(receiver);
        assertEquals(List.of(first, second, first), received);
    }

    @Test
    void genericSenderAndReceiverMappersCarryUslpPackets() {
        UslpFrameConfiguration profile = new UslpFrameConfiguration(true, 23, 2, true, REQUIRED, 1, 1);
        byte[] insertZone = {1, 2};
        byte[] ocf = {3, 4, 5, 6};
        UslpVirtualChannelSender sender =
                new UslpVirtualChannelSender(profile, 0x8123, false, 5, () -> insertZone, () -> ocf);
        UslpVirtualChannelReceiver receiver = new UslpVirtualChannelReceiver(0x8123, false, 5, 100);
        VirtualChannelSpacePacketDemuxMapper<UslpTransferFrame> receiveMapper = new VirtualChannelSpacePacketDemuxMapper<>();
        receiveMapper.register(receiver);
        VirtualChannelSenderSpacePacketFlatMapper<UslpTransferFrame> sendMapper =
                new VirtualChannelSenderSpacePacketFlatMapper<>(sender);
        List<UslpTransferFrame> notified = new ArrayList<>();
        IVirtualChannelSenderOutput<UslpTransferFrame> output = (vc, frame, bufferedBytes) -> {
            assertSame(sender, vc);
            notified.add(frame);
        };
        sender.register(output);
        SpacePacket mappedPacket = packet(1, 6);
        // Keep the mapper's stream open while sending unrelated frames through the registered sender.
        try (Stream<UslpTransferFrame> mapped = sendMapper.apply(mappedPacket)) {
            int mappedFrameCount = notified.size();
            int capacity = sender.dispatch(packet(2, 1));
            assertEquals(1, capacity);
            assertTrue(notified.size() > mappedFrameCount);
            sender.flush();
            List<UslpTransferFrame> mappedFrames = mapped.collect(Collectors.toList());
            assertEquals(notified.subList(0, mappedFrameCount), mappedFrames);
            assertEquals(3, mappedFrames.size());
            List<SpacePacket> received = mappedFrames.stream().flatMap(frame -> {
                assertArrayEquals(insertZone, frame.getInsertZoneCopy());
                assertArrayEquals(ocf, frame.getOcfCopy());
                return receiveMapper.apply(frame).stream();
            }).collect(Collectors.toList());
            assertEquals(List.of(mappedPacket), received);
        }
        assertEquals(notified.size(), sender.getNbOfEmittedFrames());

        int frameCount = notified.size();
        sender.deregister(output);
        sendMapper.dispose();
        sender.dispatch(packet(3, 1));
        sender.flush();
        assertEquals(frameCount, notified.size());
        assertTrue(sender.getNbOfEmittedFrames() > frameCount);
    }

    @Test
    void explicitMapBatchEmitsReturnedFramesOnlyAfterSuccessfulEncoding() {
        UslpFrameConfiguration profile = new UslpFrameConfiguration(true, 20, 0, false, FORBIDDEN, 0, 0);
        UslpVirtualChannelSender sender = sender(profile);
        List<UslpTransferFrame> notified = new ArrayList<>();
        sender.register((vc, frame, bufferedBytes) -> notified.add(frame));
        SpacePacket good = packet(1, 1);
        assertThrows(IllegalArgumentException.class,
                () -> sender.sendMapPackets(3, List.of(good, good, packet(2, 5)), true, EMPTY, null));
        assertTrue(notified.isEmpty());
        assertEquals(0, sender.getNbOfEmittedFrames());

        List<UslpTransferFrame> emitted = sender.sendMapPackets(3, List.of(good, good), true, EMPTY, null);
        assertEquals(2, emitted.size());
        assertEquals(emitted, notified);
        assertTrue(emitted.stream().allMatch(frame -> frame.getMapId() == 3 && frame.isExpedited()));
    }

    private static UslpVirtualChannelSender sender(UslpFrameConfiguration profile) {
        return new UslpVirtualChannelSender(profile, 0x8123, false, 5);
    }

    private static UslpVirtualChannelReceiver receiver(List<IPacket> received) {
        UslpVirtualChannelReceiver receiver = new UslpVirtualChannelReceiver(0x8123, false, 5, 100);
        receiver.register(new IVirtualChannelReceiverOutput() {
            @Override
            public void spacePacketExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame firstFrame,
                                             byte[] data, boolean qualityIndicator) {
                received.add(new SpacePacket(data, qualityIndicator));
            }

            @Override
            public void encapsulationPacketExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame firstFrame,
                                                     byte[] data, boolean qualityIndicator) {
                received.add(new EncapsulationPacket(data, qualityIndicator));
            }
        });
        return receiver;
    }

    private static SpacePacket packet(int apid, int dataLength) {
        byte[] bytes = new byte[6 + dataLength];
        bytes[1] = (byte) apid;
        bytes[2] = (byte) 0xC0;
        bytes[4] = (byte) ((dataLength - 1) >>> 8);
        bytes[5] = (byte) (dataLength - 1);
        Arrays.fill(bytes, 6, bytes.length, (byte) apid);
        return new SpacePacket(bytes, true);
    }
}
