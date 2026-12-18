/*
 *   Copyright (c) 2019 Dario Lucia (https://www.dariolucia.eu)
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package eu.dariolucia.ccsds.tmtc.datalink.channel.receiver;

import eu.dariolucia.ccsds.tmtc.algorithm.ReedSolomonAlgorithm;
import eu.dariolucia.ccsds.tmtc.coding.decoder.ReedSolomonDecoder;
import eu.dariolucia.ccsds.tmtc.coding.decoder.TmAsmDecoder;
import eu.dariolucia.ccsds.tmtc.coding.reader.LineHexDumpChannelReader;
import eu.dariolucia.ccsds.tmtc.datalink.channel.VirtualChannelAccessMode;
import eu.dariolucia.ccsds.tmtc.datalink.channel.sender.AbstractVirtualChannelSender;
import eu.dariolucia.ccsds.tmtc.datalink.channel.sender.AosVirtualChannelSender;
import eu.dariolucia.ccsds.tmtc.datalink.channel.sender.IVirtualChannelSenderOutput;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.AbstractTransferFrame;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.AosFrameConfiguration;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.AosTransferFrame;
import eu.dariolucia.ccsds.tmtc.transport.builder.SpacePacketBuilder;
import eu.dariolucia.ccsds.tmtc.util.StreamUtil;
import org.junit.jupiter.api.Test;

import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AosVirtualChannelReceiverTest {

    private static final String FILE_TM1 = "dumpFile_aos_1.hex";
    private static final String FILE_TM1_ENCAPSULATION = "dumpFile_aos_1_encapsulation.hex";
    private static final String FILE_TM1_GAP = "dumpFile_aos_1_gap.hex";
    private static final String FILE_TM1_BITSTREAM = "dumpFile_aos_bitstream.hex";

    @Test
    public void testAosVc0SpacePacketSegmentedBigPacket() {

        AosVirtualChannelSender senderVc = new AosVirtualChannelSender(111, 0, VirtualChannelAccessMode.PACKET, false, 892, null);
        List<AosTransferFrame> aosFrames = new LinkedList<>();
        senderVc.register(new IVirtualChannelSenderOutput() {
            @Override
            public void transferFrameGenerated(AbstractVirtualChannelSender vc, AbstractTransferFrame generatedFrame, int bufferedBytes) {
                aosFrames.add((AosTransferFrame) generatedFrame);
            }
        });
        SpacePacketBuilder builder = SpacePacketBuilder.create().setApid(100).setPacketSequenceCount(30).setTelemetryPacket();
        builder.addData(new byte[874]);
        senderVc.dispatch(builder.build());
        builder = SpacePacketBuilder.create().setApid(100).setPacketSequenceCount(31).setTelemetryPacket();
        builder.addData(new byte[4000]);
        senderVc.dispatch(builder.build());
        int freeSpaceToClose = senderVc.getRemainingFreeSpace();
        builder = SpacePacketBuilder.create().setApid(100).setPacketSequenceCount(32).setTelemetryPacket();
        builder.addData(new byte[freeSpaceToClose - 6]);
        senderVc.dispatch(builder.build());

        // Create a virtual channel for VC0
        AosVirtualChannelReceiver vc0 = new AosVirtualChannelReceiver(0, VirtualChannelAccessMode.PACKET, true);
        // Subscribe a packet collector
        List<byte[]> goodPackets = new CopyOnWriteArrayList<>();
        List<byte[]> badPackets = new CopyOnWriteArrayList<>();
        final AtomicInteger frameCounter = new AtomicInteger(0);
        vc0.register(new IVirtualChannelReceiverOutput() {
            @Override
            public void transferFrameReceived(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame receivedFrame) {
                frameCounter.incrementAndGet();
            }

            @Override
            public void spacePacketExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame firstFrame, byte[] packet, boolean qualityIndicator) {
                if(qualityIndicator) {
                    goodPackets.add(packet);
                } else {
                    badPackets.add(packet);
                }
            }

            @Override
            public void dataExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame frame, byte[] data) {

            }

            @Override
            public void bitstreamExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame frame, byte[] data, int numBits) {

            }

            @Override
            public void gapDetected(AbstractVirtualChannelReceiver<?> vc, int expectedVc, int receivedVc, int missingFrames) {

            }
        });

        // Re-read the data back
        for(AosTransferFrame atf : aosFrames) {
            vc0.accept(atf);
        }
        // Check the list of packets
        assertEquals(3, goodPackets.size());
        assertEquals(0, badPackets.size());
    }

    @Test
    public void testAosVc0SpacePacket() {
        // Create a virtual channel for VC0
        AosVirtualChannelReceiver vc0 = new AosVirtualChannelReceiver(0, VirtualChannelAccessMode.PACKET, true);
        // Subscribe a packet collector
        List<byte[]> goodPackets = new CopyOnWriteArrayList<>();
        List<byte[]> badPackets = new CopyOnWriteArrayList<>();
        final AtomicInteger frameCounter = new AtomicInteger(0);
        vc0.register(new IVirtualChannelReceiverOutput() {
            @Override
            public void transferFrameReceived(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame receivedFrame) {
                frameCounter.incrementAndGet();
            }

            @Override
            public void spacePacketExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame firstFrame, byte[] packet, boolean qualityIndicator) {
                if(qualityIndicator) {
                    goodPackets.add(packet);
                } else {
                    badPackets.add(packet);
                }
            }

            @Override
            public void dataExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame frame, byte[] data) {

            }

            @Override
            public void bitstreamExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame frame, byte[] data, int numBits) {

            }

            @Override
            public void gapDetected(AbstractVirtualChannelReceiver<?> vc, int expectedVc, int receivedVc, int missingFrames) {

            }
        });
        // Build the reader
        LineHexDumpChannelReader reader = new LineHexDumpChannelReader(this.getClass().getClassLoader().getResourceAsStream(FILE_TM1));
        // Use stream approach: no need for decoder
        StreamUtil.from(reader) // Reads the frames, correctly segmented
                .map(new TmAsmDecoder()) // Remove ASM
                .map(new ReedSolomonDecoder(ReedSolomonAlgorithm.TM_255_223)) // Remove R-S codeblock
                .map(AosTransferFrame.decodingFunction(
                        new AosFrameConfiguration(
                                false,
                                0,
                                AosTransferFrame.UserDataType.M_PDU,
                                true,
                                false))) // Convert to AOS frame
                .filter(o -> o.getVirtualChannelId() == 0) // Filter out VCs not equal to 0
                .forEach(vc0);
        // Check the number of VC0 frames
        assertEquals(11, frameCounter.get());
        // Check the list of packets
        assertEquals(23, goodPackets.size());
        assertEquals(0, badPackets.size());
    }

    @Test
    public void testAosVc0Gap() {
        // Create a virtual channel for VC0
        AosVirtualChannelReceiver vc0 = new AosVirtualChannelReceiver(0, VirtualChannelAccessMode.PACKET, true);
        // Subscribe a packet collector
        List<byte[]> goodPackets = new CopyOnWriteArrayList<>();
        List<byte[]> badPackets = new CopyOnWriteArrayList<>();
        final AtomicInteger frameCounter = new AtomicInteger(0);
        AtomicBoolean gapDetected = new AtomicBoolean(false);
        vc0.register(new IVirtualChannelReceiverOutput() {
            @Override
            public void transferFrameReceived(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame receivedFrame) {
                frameCounter.incrementAndGet();
            }

            @Override
            public void spacePacketExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame firstFrame, byte[] packet, boolean qualityIndicator) {
                if(qualityIndicator) {
                    goodPackets.add(packet);
                } else {
                    badPackets.add(packet);
                }
            }

            @Override
            public void dataExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame frame, byte[] data) {

            }

            @Override
            public void bitstreamExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame frame, byte[] data, int numBits) {

            }

            @Override
            public void gapDetected(AbstractVirtualChannelReceiver<?> vc, int expectedVc, int receivedVc, int missingFrames) {
                gapDetected.set(true);
            }
        });
        // Build the reader
        LineHexDumpChannelReader reader = new LineHexDumpChannelReader(this.getClass().getClassLoader().getResourceAsStream(FILE_TM1_GAP));
        // Use stream approach: no need for decoder
        StreamUtil.from(reader) // Reads the frames, correctly segmented
                .map(new TmAsmDecoder()) // Remove ASM
                .map(new ReedSolomonDecoder(ReedSolomonAlgorithm.TM_255_223)) // Remove R-S codeblock
                .map(AosTransferFrame.decodingFunction(
                        new AosFrameConfiguration(
                                false,
                                0,
                                AosTransferFrame.UserDataType.M_PDU,
                                true,
                                false))) // Convert to AOS frame
                .filter(o -> o.getVirtualChannelId() == 0) // Filter out VCs not equal to 0
                .forEach(vc0);
        // Check the number of VC0 frames
        assertEquals(10, frameCounter.get());
        // Check the list of packets
        assertEquals(19, goodPackets.size());
        assertEquals(1, badPackets.size());
        assertTrue(gapDetected.get());
    }

    @Test
    public void testAosBitstream() {
        // Create a virtual channel for VC0
        AosVirtualChannelReceiver vc0 = new AosVirtualChannelReceiver(0, VirtualChannelAccessMode.BITSTREAM, true);
        AosVirtualChannelReceiver vc1 = new AosVirtualChannelReceiver(1, VirtualChannelAccessMode.BITSTREAM, true);
        AosVirtualChannelReceiver vc63 = new AosVirtualChannelReceiver(63, VirtualChannelAccessMode.BITSTREAM, true);
        // Subscribe a collector
        final AtomicInteger frameCounter = new AtomicInteger(0);
        IVirtualChannelReceiverOutput output = new IVirtualChannelReceiverOutput() {
            @Override
            public void transferFrameReceived(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame receivedFrame) {
                frameCounter.incrementAndGet();
            }

            @Override
            public void spacePacketExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame firstFrame, byte[] packet, boolean qualityIndicator) {
                fail("No space packets expected");
            }

            @Override
            public void dataExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame frame, byte[] data) {
                fail("No VCA user data expected");
            }

            @Override
            public void bitstreamExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame frame, byte[] data, int numBits) {
                if(vc.getVirtualChannelId() == 0) {
                    assertEquals(8*300 + 3, numBits);
                } else if(vc.getVirtualChannelId() == 1) {
                    assertEquals(8*621 - 1, numBits);
                }
            }

            @Override
            public void gapDetected(AbstractVirtualChannelReceiver<?> vc, int expectedVc, int receivedVc, int missingFrames) {
                fail("No gaps expected");
            }
        };
        vc0.register(output);
        vc1.register(output);
        vc63.register(output);
        // Build the reader
        LineHexDumpChannelReader reader = new LineHexDumpChannelReader(this.getClass().getClassLoader().getResourceAsStream(FILE_TM1_BITSTREAM));
        // Use stream approach: no need for decoder
        StreamUtil.from(reader) // Reads the frames, correctly segmented
                .map(new TmAsmDecoder()) // Remove ASM
                .map(new ReedSolomonDecoder(ReedSolomonAlgorithm.TM_255_223, 4, false)) // Remove R-S codeblock
                .map(AosTransferFrame.decodingFunction(
                        new AosFrameConfiguration(
                                false,
                                0,
                                AosTransferFrame.UserDataType.B_PDU,
                                true,
                                false))) // Convert to AOS frame
                .filter(t -> t.getVirtualChannelId() == 0)
                .forEach(vc0);
        reader = new LineHexDumpChannelReader(this.getClass().getClassLoader().getResourceAsStream(FILE_TM1_BITSTREAM));
        StreamUtil.from(reader) // Reads the frames, correctly segmented
                .map(new TmAsmDecoder()) // Remove ASM
                .map(new ReedSolomonDecoder(ReedSolomonAlgorithm.TM_255_223, 4, false)) // Remove R-S codeblock
                .map(AosTransferFrame.decodingFunction(
                        new AosFrameConfiguration(
                                false,
                                0,
                                AosTransferFrame.UserDataType.B_PDU,
                                true,
                                false))) // Convert to AOS frame
                .filter(t -> t.getVirtualChannelId() == 63)
                .forEach(vc63);
        reader = new LineHexDumpChannelReader(this.getClass().getClassLoader().getResourceAsStream(FILE_TM1_BITSTREAM));
        StreamUtil.from(reader) // Reads the frames, correctly segmented
                .map(new TmAsmDecoder()) // Remove ASM
                .map(new ReedSolomonDecoder(ReedSolomonAlgorithm.TM_255_223, 4, false)) // Remove R-S codeblock
                .map(AosTransferFrame.decodingFunction(
                        new AosFrameConfiguration(
                                false,
                                0,
                                AosTransferFrame.UserDataType.B_PDU,
                                true,
                                false))) // Convert to AOS frame
                .filter(t -> t.getVirtualChannelId() == 1)
                .forEach(vc1);
        // Check the number of frames
        assertEquals(30, frameCounter.get());
    }


    @Test
    public void testAosVc0EncapsulationPacket() {
        // Create a virtual channel for VC0
        AosVirtualChannelReceiver vc0 = new AosVirtualChannelReceiver(0, VirtualChannelAccessMode.ENCAPSULATION, true);
        // Subscribe a packet collector
        List<byte[]> goodPackets = new CopyOnWriteArrayList<>();
        List<byte[]> badPackets = new CopyOnWriteArrayList<>();
        final AtomicInteger frameCounter = new AtomicInteger(0);
        vc0.register(new IVirtualChannelReceiverOutput() {
            @Override
            public void transferFrameReceived(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame receivedFrame) {
                frameCounter.incrementAndGet();
            }

            @Override
            public void spacePacketExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame firstFrame, byte[] packet, boolean qualityIndicator) {

            }

            @Override
            public void dataExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame frame, byte[] data) {

            }

            @Override
            public void bitstreamExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame frame, byte[] data, int numBits) {

            }

            @Override
            public void gapDetected(AbstractVirtualChannelReceiver<?> vc, int expectedVc, int receivedVc, int missingFrames) {

            }

            @Override
            public void encapsulationPacketExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame firstFrame, byte[] packet, boolean qualityIndicator) {
                if(qualityIndicator) {
                    goodPackets.add(packet);
                } else {
                    badPackets.add(packet);
                }
            }
        });
        // Build the reader
        LineHexDumpChannelReader reader = new LineHexDumpChannelReader(this.getClass().getClassLoader().getResourceAsStream(FILE_TM1_ENCAPSULATION));
        // Use stream approach: no need for decoder
        StreamUtil.from(reader) // Reads the frames, correctly segmented
                .map(AosTransferFrame.decodingFunction(
                        new AosFrameConfiguration(
                                false,
                                0,
                                AosTransferFrame.UserDataType.M_PDU,
                                true,
                                false))) // Convert to AOS frame
                .filter(o -> o.getVirtualChannelId() == 0) // Filter out VCs not equal to 0
                .forEach(vc0);
        // Check the number of VC0 frames
        assertEquals(11, frameCounter.get());
        // Check the list of packets
        assertEquals(13, goodPackets.size());
        assertEquals(0, badPackets.size());
    }


}