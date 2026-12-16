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


package eu.dariolucia.ccsds.tmtc.datalink.channel.sender;

import eu.dariolucia.ccsds.tmtc.datalink.builder.UslpTransferFrameBuilder;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpFrameConfiguration;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame.ConstructionRule;
import eu.dariolucia.ccsds.tmtc.transport.builder.EncapsulationPacketBuilder;
import eu.dariolucia.ccsds.tmtc.transport.pdu.EncapsulationPacket;
import eu.dariolucia.ccsds.tmtc.transport.pdu.IPacket;
import eu.dariolucia.ccsds.tmtc.transport.pdu.SpacePacket;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * Builds USLP VC Packet and MAP Packet frames for one VC. Use one sender for all
 * MAPs of that VC so they share the two service-class counters. Callers must
 * serialize access to this sender. Each completed batch is published in order to
 * registered {@link IVirtualChannelSenderOutput} listeners and also returned by
 * the explicit VC and MAP batch methods.
 */
public final class UslpPacketSender extends AbstractVirtualChannelSender<UslpTransferFrame> {

    private final UslpFrameConfiguration configuration;
    private final boolean destination;
    private final byte[] defaultInsertZone;
    private final byte[] defaultOcf;
    private final int defaultDataZoneCapacity;
    private final long[] nextCount = new long[2];

    /**
     * @param configuration managed frame parameters
     * @param spacecraftId unsigned spacecraft ID
     * @param destination whether the spacecraft is the destination
     * @param virtualChannelId user-data VC ID, between 0 and 62
     */
    public UslpPacketSender(UslpFrameConfiguration configuration, int spacecraftId, boolean destination,
                            int virtualChannelId) {
        this(configuration, spacecraftId, destination, virtualChannelId, new byte[0], null);
    }

    /**
     * Configures the frame fields for the default, sequence-controlled VC packet dispatch.
     * Explicit VC and MAP batches can supply their own fields.
     *
     * @param configuration managed frame parameters
     * @param spacecraftId unsigned spacecraft ID
     * @param destination whether the spacecraft is the destination
     * @param virtualChannelId user-data VC ID, between 0 and 62
     * @param defaultInsertZone Insert Zone contents for default dispatch, empty when absent
     * @param defaultOcf OCF contents for default dispatch, null when absent
     */
    public UslpPacketSender(UslpFrameConfiguration configuration, int spacecraftId, boolean destination,
                            int virtualChannelId, byte[] defaultInsertZone, byte[] defaultOcf) {
        super(spacecraftId, virtualChannelId, Objects.requireNonNull(configuration, "configuration").isFecfPresent());
        this.configuration = configuration;
        if (spacecraftId < 0 || spacecraftId > 0xFFFF || virtualChannelId < 0 || virtualChannelId > 62) {
            throw new IllegalArgumentException("Invalid USLP packet channel address");
        }
        this.destination = destination;
        this.defaultInsertZone = defaultInsertZone.clone();
        this.defaultOcf = defaultOcf == null ? null : defaultOcf.clone();
        this.defaultDataZoneCapacity = new UslpTransferFrameBuilder(configuration)
                .setOcf(this.defaultOcf).getFreeUserDataLength();
    }

    /**
     * Dispatches a sequence-controlled batch on MAP ID zero via the shared frame output.
     * Supply the managed Insert Zone and OCF fields at construction when required by the profile.
     *
     * @param packets packets in transmission order
     * @return the default data-zone capacity after the batch has been released
     */
    @Override
    public int dispatch(Collection<IPacket> packets) {
        sendVcPackets(packets, false, defaultInsertZone, defaultOcf);
        return defaultDataZoneCapacity;
    }

    /** @return data-zone capacity for the default sequence-controlled frame */
    @Override
    public int getMaxUserDataLength() {
        return defaultDataZoneCapacity;
    }

    /**
     * Encodes a VC Packet service batch using MAP ID zero.
     *
     * @param packets packets in transmission order
     * @param expedited whether to use the expedited counter
     * @param insertZone Insert Zone contents to use in each frame, empty when absent
     * @param ocf OCF contents to use in each frame, null when absent
     * @return frames in transmission order
     */
    public List<UslpTransferFrame> sendVcPackets(Collection<? extends IPacket> packets, boolean expedited,
                                                 byte[] insertZone, byte[] ocf) {
        return sendMapPackets(0, packets, expedited, insertZone, ocf);
    }

    /**
     * Encodes a complete MAP Packet service batch. Fixed frames pack packets across
     * frame boundaries and insert an Encapsulation Idle Packet in the unused tail.
     * Variable frames carry one complete packet or one segment. A batch never
     * leaves a packet pending when the caller switches MAPs.
     *
     * @param mapId managed MAP ID
     * @param packets Space Packets or Encapsulation Packets in transmission order
     * @param expedited whether to use the expedited counter
     * @param insertZone Insert Zone contents to use in each frame, empty when absent
     * @param ocf OCF contents to use in each frame, null when absent
     * @return frames in transmission order
     * @throws IllegalArgumentException if the settings are invalid or a packet spans frames without a counter
     */
    public List<UslpTransferFrame> sendMapPackets(int mapId, Collection<? extends IPacket> packets, boolean expedited,
                                                  byte[] insertZone, byte[] ocf) {
        int qos = expedited ? 1 : 0;
        int width = configuration.getFrameCountLength(expedited);
        long mask = (1L << (8 * width)) - 1;
        UslpTransferFrameBuilder builder = new UslpTransferFrameBuilder(configuration)
                .setAddress(getSpacecraftId(), destination, getVirtualChannelId(), mapId)
                .setSequence(expedited, false, width == 0 ? -1 : nextCount[qos])
                .setInsertZone(insertZone)
                .setOcf(ocf);
        int capacity = builder.getFreeUserDataLength();
        if (capacity == 0) {
            throw new IllegalArgumentException("USLP frame has no packet data capacity");
        }
        List<UslpTransferFrame> frames = new ArrayList<>();
        byte[] zone = configuration.isFixedLength() ? new byte[capacity] : null;
        int used = 0;
        int pointer = UslpTransferFrame.NO_BOUNDARY;
        for (IPacket packet : packets) {
            if (!(packet instanceof SpacePacket) && !(packet instanceof EncapsulationPacket)) {
                throw new IllegalArgumentException("Unsupported USLP packet type");
            }
            byte[] data = packet.getPacket();
            if (width == 0) {
                if (data.length > capacity) {
                    throw new IllegalArgumentException("A packet spanning USLP frames requires a frame counter");
                }
                if (zone != null && data.length > capacity - used) {
                    int finalPointer = fill(zone, used, pointer);
                    append(frames, builder, expedited, qos, width, mask, ConstructionRule.PACKETS, finalPointer, zone);
                    used = 0;
                    pointer = UslpTransferFrame.NO_BOUNDARY;
                }
            }
            if (zone != null) {
                if (pointer == UslpTransferFrame.NO_BOUNDARY) {
                    pointer = used;
                }
                for (int offset = 0; offset < data.length; ) {
                    int length = Math.min(capacity - used, data.length - offset);
                    System.arraycopy(data, offset, zone, used, length);
                    used += length;
                    offset += length;
                    if (used == capacity) {
                        append(frames, builder, expedited, qos, width, mask, ConstructionRule.PACKETS, pointer, zone);
                        used = 0;
                        pointer = UslpTransferFrame.NO_BOUNDARY;
                    }
                }
            } else {
                for (int offset = 0; offset < data.length; ) {
                    int end = offset + Math.min(capacity, data.length - offset);
                    ConstructionRule rule;
                    if (offset == 0) {
                        rule = end == data.length ? ConstructionRule.UNSEGMENTED : ConstructionRule.START_SEGMENT;
                    } else {
                        rule = end == data.length ? ConstructionRule.LAST_SEGMENT : ConstructionRule.CONTINUING_SEGMENT;
                    }
                    append(frames, builder, expedited, qos, width, mask, rule, -1, Arrays.copyOfRange(data, offset, end));
                    offset = end;
                }
            }
        }
        if (used != 0) {
            int finalPointer = fill(zone, used, pointer);
            append(frames, builder, expedited, qos, width, mask, ConstructionRule.PACKETS, finalPointer, zone);
        }
        nextCount[qos] = (nextCount[qos] + frames.size()) & mask;
        // A batch is fully encoded before publication and leaves no pending frame.
        for (UslpTransferFrame frame : frames) {
            notifyTransferFrameGenerated(frame, 0);
        }
        return frames;
    }

    private static int fill(byte[] zone, int used, int pointer) {
        int fill = zone.length - used;
        int lengthCode = fill == 1 ? 0 : fill <= 255 ? 1 : 2;
        int headerLength = 1 << lengthCode;
        byte[] idle = EncapsulationPacketBuilder.create().setIdle().setLengthOfLength(lengthCode)
                .setData(new byte[fill - headerLength]).build().getPacket();
        System.arraycopy(idle, 0, zone, used, fill);
        return pointer == UslpTransferFrame.NO_BOUNDARY ? used : pointer;
    }

    private void append(List<UslpTransferFrame> frames, UslpTransferFrameBuilder builder, boolean expedited,
                        int qos, int width, long mask, ConstructionRule rule, int pointer, byte[] data) {
        long count = width == 0 ? -1 : (nextCount[qos] + frames.size()) & mask;
        frames.add(builder.setSequence(expedited, false, count).setDataZone(rule, 0, pointer, data).build());
    }
}
