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
import eu.dariolucia.ccsds.tmtc.datalink.pdu.AbstractTransferFrame;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.demux.VirtualChannelReceiverDemux;
import eu.dariolucia.ccsds.tmtc.datalink.channel.sender.UslpPacketSender;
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

import static eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpFrameConfiguration.OcfPolicy.FORBIDDEN;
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
        List<IPacket> received = new ArrayList<>();
        UslpVirtualChannelReceiver receiver = receiver(received);
        receiver.accept(frames.get(0));
        frames.subList(2, frames.size()).forEach(receiver);
        assertEquals(List.of(recovered), received);
    }

    @Test
    void variableSegmentationLossAndIndependentQos() {
        UslpPacketSender sender = sender(VARIABLE);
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
        List<IPacket> received = new ArrayList<>();
        List<Integer> maps = new ArrayList<>();
        UslpVirtualChannelReceiver receiver = new UslpVirtualChannelReceiver(0x8123, false, 5, 100, 3, 4);
        receiver.register(new IVirtualChannelReceiverOutput() {
            @Override
            public void spacePacketExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame firstFrame,
                                             byte[] data, boolean qualityIndicator) {
                received.add(new SpacePacket(data, qualityIndicator));
                maps.add(((UslpTransferFrame) firstFrame).getMapId());
            }
        });
        receiver.accept(damaged.get(0));
        receiver.accept(damaged.get(2));
        receiver.accept(next.get(0));
        receiver.accept(expeditedFrame);
        next.subList(1, next.size()).forEach(receiver);
        assertEquals(List.of(expedited, good), received);
        assertEquals(List.of(3, 4), maps);
    }

    @Test
    void variableCounterWrapAndCorruptFrames() {
        UslpPacketSender sender = sender(VARIABLE);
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
            UslpPacketSender sender = sender(profile);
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

    private static UslpPacketSender sender(UslpFrameConfiguration profile) {
        return new UslpPacketSender(profile, 0x8123, false, 5);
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
