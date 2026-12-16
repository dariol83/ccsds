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


package eu.dariolucia.ccsds.tmtc.datalink.channel.receiver;

import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame.ConstructionRule;
import eu.dariolucia.ccsds.tmtc.transport.pdu.EncapsulationPacket;
import eu.dariolucia.ccsds.tmtc.transport.pdu.IPacket;
import eu.dariolucia.ccsds.tmtc.transport.pdu.SpacePacket;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;

/**
 * Extracts complete Space and Encapsulation Packets from a USLP VC. The receiver
 * keeps separate continuity and assembly state for each service class. Only
 * one packet per class may be pending, and its continuation must use the same MAP.
 * Instances are intended for serial, in-order frame delivery.
 */
public final class UslpVirtualChannelReceiver extends AbstractVirtualChannelReceiver<UslpTransferFrame> {

    private final int spacecraftId;
    private final boolean destination;
    private final int maxPacketLength;
    private final BiConsumer<UslpTransferFrame, IPacket> output;
    private final boolean[] acceptedMaps = new boolean[16];
    private final Assembly[] assemblies = {new Assembly(), new Assembly()};

    /**
     * Creates a receiver for use with the common packet listeners.
     *
     * @param spacecraftId unsigned spacecraft ID
     * @param destination whether the spacecraft is the destination
     * @param virtualChannelId user-data VC ID, between 0 and 62
     * @param maxPacketLength maximum accepted packet length in octets, including its header
     * @param mapIds accepted MAP Packet endpoints, empty for VC Packet service using MAP ID zero
     */
    public UslpVirtualChannelReceiver(int spacecraftId, boolean destination, int virtualChannelId, int maxPacketLength,
                                      int... mapIds) {
        this(spacecraftId, destination, virtualChannelId, maxPacketLength, (frame, packet) -> { }, mapIds);
    }

    /**
     * @param spacecraftId unsigned spacecraft ID
     * @param destination whether the spacecraft is the destination
     * @param virtualChannelId user-data VC ID, between 0 and 62
     * @param maxPacketLength maximum accepted packet length in octets, including its header
     * @param output callback receiving the completing frame and packet
     * @param mapIds accepted MAP Packet endpoints, empty for VC Packet service using MAP ID zero
     */
    public UslpVirtualChannelReceiver(int spacecraftId, boolean destination, int virtualChannelId, int maxPacketLength,
                                      BiConsumer<UslpTransferFrame, IPacket> output, int... mapIds) {
        super(virtualChannelId);
        if (spacecraftId < 0 || spacecraftId > 0xFFFF || virtualChannelId < 0 || virtualChannelId > 62
                || maxPacketLength < 1) {
            throw new IllegalArgumentException("Invalid USLP packet receive configuration");
        }
        this.spacecraftId = spacecraftId;
        this.destination = destination;
        this.maxPacketLength = maxPacketLength;
        this.output = Objects.requireNonNull(output, "output");
        if (mapIds.length == 0) {
            acceptedMaps[0] = true;
        }
        for (int mapId : mapIds) {
            if (mapId < 0 || mapId >= acceptedMaps.length) {
                throw new IllegalArgumentException("Invalid MAP ID: " + mapId);
            }
            acceptedMaps[mapId] = true;
        }
    }

    /**
     * Processes one frame. Invalid frames, idle packets and incomplete packets are
     * discarded. After a gap, extraction resumes at a fixed-frame First Header
     * Pointer or at a variable-frame start segment or unsegmented block.
     *
     * @param frame decoded USLP frame
     */
    @Override
    public void processFrame(UslpTransferFrame frame) {
        if (!frame.isValid() || frame.getSpacecraftId() != spacecraftId || frame.isDestination() != destination
                || frame.getVirtualChannelId() != getVirtualChannelId()) {
            return;
        }
        Assembly state = assemblies[frame.isExpedited() ? 1 : 0];
        int width = frame.getFrameCountLength();
        long count = frame.getVirtualChannelFrameCount();
        long mask = (1L << (8 * width)) - 1;
        if (width > 0 && state.width == width && count == state.lastCount) {
            return; // A repeated frame has already been processed.
        }
        ConstructionRule rule = frame.getConstructionRule();
        boolean fixed = rule == ConstructionRule.PACKETS;
        if (width == 0 || state.width != width || count != ((state.lastCount + 1) & mask)
                || frame.getMapId() != state.mapId || fixed != state.fixed) {
            state.clearPacket();
        }
        state.width = width;
        state.lastCount = count;
        state.mapId = frame.getMapId();
        state.fixed = fixed;
        if (frame.isProtocolControlCommand() || frame.getProtocolIdentifier() != 0 || !acceptedMaps[state.mapId]) {
            state.clearPacket();
            return;
        }

        byte[] zone = frame.getDataZoneCopy();
        List<PacketReception> packets = new ArrayList<>();
        if (state.fixed) {
            receiveFixed(frame, frame.getPointer().orElseThrow(), state, zone, packets);
        } else {
            switch (rule) {
                case UNSEGMENTED:
                    state.clearPacket();
                    scan(frame, state, zone, 0, packets);
                    state.clearPacket();
                    break;
                case START_SEGMENT:
                    state.clearPacket();
                    if (width > 0) {
                        continuePacket(frame, state, zone, false, packets);
                    }
                    break;
                case CONTINUING_SEGMENT:
                case LAST_SEGMENT:
                    if (state.used != 0) {
                        continuePacket(frame, state, zone,
                                rule == ConstructionRule.LAST_SEGMENT, packets);
                    }
                    break;
                default:
                    state.clearPacket();
            }
        }
        if (width == 0) {
            state.clearPacket();
        }
        for (PacketReception reception : packets) {
            notifyPacketExtracted(reception.firstFrame, reception.packet);
            output.accept(frame, reception.packet);
        }
    }

    private void receiveFixed(UslpTransferFrame frame, int pointer, Assembly state, byte[] zone, List<PacketReception> packets) {
        if (pointer == UslpTransferFrame.NO_BOUNDARY) {
            if (state.used > 0) {
                // With no new header, an in-progress packet may continue or end at the zone boundary.
                appendFixedPrefix(frame, state, zone, zone.length, packets);
            }
        } else {
            if (state.used > 0 && pointer > 0) {
                appendFixedPrefix(frame, state, zone, pointer, packets);
            }
            // The pointer is authoritative even when the previous packet was missing or malformed.
            state.clearPacket();
            scan(frame, state, zone, pointer, packets);
        }
    }

    private void appendFixedPrefix(UslpTransferFrame frame, Assembly state, byte[] zone, int end, List<PacketReception> packets) {
        try {
            int consumed = state.append(frame, zone, 0, end);
            if (state.complete() && consumed == end) {
                state.finish(packets);
            } else if (consumed != end) {
                state.clearPacket();
            }
        } catch (IllegalArgumentException ex) {
            state.clearPacket();
        }
    }

    private void continuePacket(UslpTransferFrame frame, Assembly state, byte[] zone, boolean last, List<PacketReception> packets) {
        try {
            int consumed = state.append(frame, zone, 0, zone.length);
            if (consumed != zone.length || last != state.complete()) {
                state.clearPacket();
            } else if (last) {
                state.finish(packets);
            }
        } catch (IllegalArgumentException ex) {
            state.clearPacket();
        }
    }

    private void scan(UslpTransferFrame frame, Assembly state, byte[] zone, int offset, List<PacketReception> packets) {
        try {
            while (offset < zone.length) {
                offset = state.append(frame, zone, offset, zone.length);
                if (state.complete()) {
                    state.finish(packets);
                }
            }
        } catch (IllegalArgumentException ex) {
            state.clearPacket();
        }
    }

    private static final class PacketReception {
        private final UslpTransferFrame firstFrame;
        private final IPacket packet;

        private PacketReception(UslpTransferFrame firstFrame, IPacket packet) {
            this.firstFrame = firstFrame;
            this.packet = packet;
        }
    }

    private final class Assembly {
        private byte[] bytes = new byte[EncapsulationPacket.EP_PRIMARY_HEADER_MAX_LENGTH];
        private int used;
        private int expected;
        private int width;
        private long lastCount = -1;
        private int mapId = -1;
        private boolean fixed;
        private UslpTransferFrame firstFrame;

        private int append(UslpTransferFrame frame, byte[] source, int offset, int end) {
            if (used == 0) {
                firstFrame = frame;
            }
            if (expected == 0) {
                int first = used == 0 ? Byte.toUnsignedInt(source[offset]) : Byte.toUnsignedInt(bytes[0]);
                int version = first >>> 5;
                int headerLength;
                if (version == SpacePacket.VERSION) {
                    headerLength = SpacePacket.SP_PRIMARY_HEADER_LENGTH;
                } else if (version == EncapsulationPacket.VERSION) {
                    headerLength = EncapsulationPacket.getPrimaryHeaderLength((byte) first);
                    if (headerLength == 1 && first != 0xE0) {
                        throw new IllegalArgumentException("Invalid one-octet Encapsulation Packet");
                    }
                } else {
                    throw new IllegalArgumentException("Unsupported packet version");
                }
                int length = Math.min(end - offset, headerLength - used);
                System.arraycopy(source, offset, bytes, used, length);
                offset += length;
                used += length;
                if (used < headerLength) {
                    return offset;
                }
                long declared = version == SpacePacket.VERSION
                        ? headerLength + 1 + ((bytes[4] & 0xFF) << 8) + (bytes[5] & 0xFF)
                        : EncapsulationPacket.getEncapsulationPacketLength(bytes);
                // Allow fixed-frame idle fill independently of the managed user packet size.
                boolean idle = version == EncapsulationPacket.VERSION && ((first >>> 2) & 7) == 0;
                long limit = idle ? Math.max(maxPacketLength, UslpTransferFrame.MAX_FRAME_LENGTH) : maxPacketLength;
                if (declared < headerLength || declared > limit) {
                    throw new IllegalArgumentException("Invalid packet length");
                }
                expected = (int) declared;
            }
            int length = Math.min(end - offset, expected - used);
            if (used + length > bytes.length) {
                int capacity = (int) Math.min(expected, Math.max((long) bytes.length * 2, used + length));
                bytes = Arrays.copyOf(bytes, capacity);
            }
            System.arraycopy(source, offset, bytes, used, length);
            used += length;
            return offset + length;
        }

        private boolean complete() {
            return expected != 0 && used == expected;
        }

        private void finish(List<PacketReception> packets) {
            if ((bytes[0] & 0xE0) == 0) {
                if ((((bytes[0] & 7) << 8) | (bytes[1] & 0xFF)) != SpacePacket.SP_IDLE_APID_VALUE) {
                    packets.add(new PacketReception(firstFrame, new SpacePacket(Arrays.copyOf(bytes, used), true)));
                }
            } else if (((bytes[0] >>> 2) & 7) != 0) {
                packets.add(new PacketReception(firstFrame, new EncapsulationPacket(Arrays.copyOf(bytes, used), true)));
            }
            clearPacket();
        }

        private void clearPacket() {
            used = 0;
            expected = 0;
            firstFrame = null;
        }
    }
}
