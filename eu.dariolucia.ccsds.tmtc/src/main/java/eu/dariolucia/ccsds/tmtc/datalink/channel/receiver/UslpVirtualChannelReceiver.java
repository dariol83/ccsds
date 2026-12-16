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
import eu.dariolucia.ccsds.tmtc.transport.pdu.SpacePacket;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Extracts Space and Encapsulation Packets from a USLP VC and reports interruptions. The receiver
 * keeps separate continuity and assembly state for each service class. Only
 * one packet per class may be pending, and its continuation must use the same MAP.
 * Instances are intended for serial, in-order frame delivery.
 */
public final class UslpVirtualChannelReceiver extends AbstractVirtualChannelReceiver<UslpTransferFrame> {

    private final int spacecraftId;
    private final boolean destination;
    private final int maxPacketLength;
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
        super(virtualChannelId);
        if (spacecraftId < 0 || spacecraftId > 0xFFFF || virtualChannelId < 0 || virtualChannelId > 62
                || maxPacketLength < 1) {
            throw new IllegalArgumentException("Invalid USLP packet receive configuration");
        }
        this.spacecraftId = spacecraftId;
        this.destination = destination;
        this.maxPacketLength = maxPacketLength;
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
     * Processes one frame. Invalid frames and idle packets are ignored. When an
     * incomplete packet has a known length, it is emitted with false quality,
     * a zero-filled unread tail, and a {@link PacketGap} of unknown length.
     * Extraction resumes at a fixed-frame First Header Pointer or at a
     * variable-frame start segment or unsegmented block.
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
        notifyTransferFrameReceived(frame);
        ConstructionRule rule = frame.getConstructionRule();
        boolean fixed = rule == ConstructionRule.PACKETS;
        long expectedCount = width > 0 && state.width == width && state.lastCount >= 0
                ? (state.lastCount + 1) & mask : -1;
        long missingFrames = expectedCount >= 0 ? (count - expectedCount) & mask : -1;
        Reception reception = new Reception(expectedCount, count, missingFrames);
        if (width == 0 || expectedCount < 0 || missingFrames > 0 || frame.getMapId() != state.mapId || fixed != state.fixed) {
            state.interrupt(reception);
        }
        state.width = width;
        state.lastCount = count;
        state.mapId = frame.getMapId();
        state.fixed = fixed;

        if (frame.isProtocolControlCommand() || frame.getProtocolIdentifier() != 0 || !acceptedMaps[state.mapId]) {
            state.interrupt(reception);
        } else {
            byte[] zone = frame.getDataZoneCopy();
            if (fixed) {
                receiveFixed(frame, frame.getPointer().orElseThrow(), state, zone, reception);
            } else {
                receiveVariable(frame, state, zone, reception);
            }
            if (width == 0) {
                state.interrupt(reception);
            }
        }
        reception.publish();
    }

    private void receiveFixed(UslpTransferFrame frame, int pointer, Assembly state, byte[] zone, Reception reception) {
        if (pointer != 0) {
            if (state.used == 0) {
                // A continuation was observed without a usable packet header.
                reception.gap = true;
            } else {
                int end = pointer == UslpTransferFrame.NO_BOUNDARY ? zone.length : pointer;
                appendFixedPrefix(frame, state, zone, end, reception);
            }
        }
        if (pointer != UslpTransferFrame.NO_BOUNDARY) {
            // The pointer is authoritative even when the previous packet was missing or malformed.
            state.interrupt(reception);
            scan(frame, state, zone, pointer, reception);
        }
    }

    private void receiveVariable(UslpTransferFrame frame, Assembly state, byte[] zone, Reception reception) {
        switch (frame.getConstructionRule()) {
            case UNSEGMENTED:
                state.interrupt(reception);
                scan(frame, state, zone, 0, reception);
                state.interrupt(reception);
                break;
            case START_SEGMENT:
                state.interrupt(reception);
                continuePacket(frame, state, zone, false, reception);
                break;
            case CONTINUING_SEGMENT:
            case LAST_SEGMENT:
                if (state.used == 0) {
                    reception.gap = true;
                } else {
                    continuePacket(frame, state, zone, frame.getConstructionRule() == ConstructionRule.LAST_SEGMENT,
                            reception);
                }
                break;
            default:
                state.interrupt(reception);
        }
    }

    private void appendFixedPrefix(UslpTransferFrame frame, Assembly state, byte[] zone, int end, Reception reception) {
        int trustedLength = state.used;
        int trustedExpected = state.expected;
        try {
            int consumed = state.append(frame, zone, 0, end);
            if (consumed != end) {
                state.interruptAt(reception, trustedLength, trustedExpected);
            } else if (state.complete()) {
                state.finish(reception, true);
            }
        } catch (IllegalArgumentException ex) {
            state.interruptAt(reception, trustedLength, trustedExpected);
        }
    }

    private void continuePacket(UslpTransferFrame frame, Assembly state, byte[] zone, boolean last, Reception reception) {
        int trustedLength = state.used;
        int trustedExpected = state.expected;
        try {
            int consumed = state.append(frame, zone, 0, zone.length);
            if (consumed != zone.length || (!last && state.complete())) {
                state.interruptAt(reception, trustedLength, trustedExpected);
            } else if (last) {
                if (state.complete()) {
                    state.finish(reception, true);
                } else {
                    // The segment ended early, but the bytes before its end are still in order.
                    state.interrupt(reception);
                }
            }
        } catch (IllegalArgumentException ex) {
            state.interruptAt(reception, trustedLength, trustedExpected);
        }
    }

    private void scan(UslpTransferFrame frame, Assembly state, byte[] zone, int offset, Reception reception) {
        try {
            while (offset < zone.length) {
                offset = state.append(frame, zone, offset, zone.length);
                if (state.complete()) {
                    state.finish(reception, true);
                }
            }
        } catch (IllegalArgumentException ex) {
            state.interrupt(reception);
        }
    }

    private final class Reception {
        private final long expectedCount;
        private final long receivedCount;
        private final long missingFrames;
        private boolean gap;
        private final List<PacketReception> packets = new ArrayList<>();

        private Reception(long expectedCount, long receivedCount, long missingFrames) {
            this.expectedCount = expectedCount;
            this.receivedCount = receivedCount;
            this.missingFrames = missingFrames;
            this.gap = missingFrames > 0;
        }

        private void publish() {
            if (gap) {
                notifyListeners(o -> o.gapDetected(UslpVirtualChannelReceiver.this, expectedCount, receivedCount,
                        missingFrames > 0 ? missingFrames : -1));
            }
            for (PacketReception packet : packets) {
                boolean complete = packet.gaps.isEmpty();
                if (packet.spacePacket) {
                    notifySpacePacketExtracted(packet.firstFrame, packet.data, complete, packet.gaps);
                } else {
                    notifyEncapsulationPacketExtracted(packet.firstFrame, packet.data, complete, packet.gaps);
                }
            }
        }
    }

    private static final class PacketReception {
        private final UslpTransferFrame firstFrame;
        private final byte[] data;
        private final boolean spacePacket;
        private final List<PacketGap> gaps;

        private PacketReception(UslpTransferFrame firstFrame, byte[] data, boolean spacePacket, List<PacketGap> gaps) {
            this.firstFrame = firstFrame;
            this.data = data;
            this.spacePacket = spacePacket;
            this.gaps = gaps;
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

        private void interruptAt(Reception reception, int trustedLength, int trustedExpected) {
            // A framing contradiction makes the bytes in the current segment unsafe to attach.
            used = trustedLength;
            expected = trustedExpected;
            interrupt(reception);
        }

        private void interrupt(Reception reception) {
            if (firstFrame != null) {
                reception.gap = true;
                if (expected > 0) {
                    finish(reception, false);
                } else {
                    clearPacket();
                }
            }
        }

        private void finish(Reception reception, boolean complete) {
            boolean spacePacket = (bytes[0] & 0xE0) == 0;
            boolean idle = spacePacket
                    ? (((bytes[0] & 7) << 8) | (bytes[1] & 0xFF)) == SpacePacket.SP_IDLE_APID_VALUE
                    : ((bytes[0] >>> 2) & 7) == 0;
            if (!idle) {
                // Preserve the declared packet length for downstream packet decoders.
                byte[] data = new byte[expected];
                System.arraycopy(bytes, 0, data, 0, used);
                List<PacketGap> gaps = complete ? List.of() : List.of(new PacketGap(used, PacketGap.UNKNOWN_LENGTH));
                reception.packets.add(new PacketReception(firstFrame, data, spacePacket, gaps));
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
