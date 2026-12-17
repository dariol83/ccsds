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

import eu.dariolucia.ccsds.tmtc.cop1.farm.FarmEngine;
import eu.dariolucia.ccsds.tmtc.cop1.farm.FarmState;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpFrameConfiguration;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame.ConstructionRule;
import eu.dariolucia.ccsds.tmtc.datalink.security.UslpSecurityAssociation;
import eu.dariolucia.ccsds.tmtc.transport.pdu.EncapsulationPacket;
import eu.dariolucia.ccsds.tmtc.transport.pdu.SpacePacket;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Extracts Packet, Access and Octet Stream data from a USLP VC and reports interruptions. The receiver
 * keeps separate continuity and assembly state for each service class. Only
 * one packet per class may be pending, and its continuation must use the same MAP.
 * Instances are intended for serial, in-order frame delivery.
 */
public final class UslpVirtualChannelReceiver extends AbstractVirtualChannelReceiver<UslpTransferFrame> {

    /** Managed service at a MAP endpoint. MAP zero also serves VC Packet or VC Access. */
    public enum Service {
        /** Space and Encapsulation Packets. */ PACKET(0),
        /** VC or MAP Access SDUs. */ ACCESS(UslpTransferFrame.ACCESS_UPID),
        /** MAP Octet Stream chunks. */ OCTET_STREAM(UslpTransferFrame.OCTET_STREAM_UPID);

        private final int upid;

        Service(int upid) {
            this.upid = upid;
        }
    }

    private final int spacecraftId;
    private final boolean destination;
    private final int maxSduLength;
    private final UslpSecurityAssociation.Receiver security;
    private final UslpSecurityAssociation.Receiver truncatedSecurity;
    private final Service[] services = new Service[16];
    private final Assembly[] assemblies = {new Assembly(), new Assembly()};
    private FarmEngine farm;
    private long adSequenceEpoch;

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
        this(spacecraftId, destination, virtualChannelId, maxPacketLength, null, null);
        if (mapIds.length == 0) {
            services[0] = Service.PACKET;
        }
        for (int mapId : mapIds) {
            configure(mapId, Service.PACKET);
        }
    }

    /**
     * Creates a receiver with one managed service per enabled MAP endpoint.
     *
     * @param spacecraftId unsigned spacecraft ID
     * @param destination whether the spacecraft is the destination
     * @param virtualChannelId user-data VC ID, between 0 and 62
     * @param services enabled MAP IDs and their services
     * @param maxSduLength maximum accepted Packet or Access SDU length in octets
     */
    public UslpVirtualChannelReceiver(int spacecraftId, boolean destination, int virtualChannelId,
                                      Map<Integer, Service> services, int maxSduLength) {
        this(spacecraftId, destination, virtualChannelId, services, maxSduLength, null, null);
    }

    /**
     * Creates a receiver that authenticates frames at the VC reception boundary.
     *
     * @param spacecraftId unsigned spacecraft ID
     * @param destination whether the spacecraft is the destination
     * @param virtualChannelId user-data VC ID, between 0 and 62
     * @param services enabled MAP IDs and their services
     * @param maxSduLength maximum accepted Packet or Access SDU length in octets
     * @param security ordinary receiving association, or null for a VC without SDLS
     * @param truncatedSecurity truncated receiving association, or null when unused
     */
    public UslpVirtualChannelReceiver(int spacecraftId, boolean destination, int virtualChannelId,
                                      Map<Integer, Service> services, int maxSduLength,
                                      UslpSecurityAssociation.Receiver security,
                                      UslpSecurityAssociation.Receiver truncatedSecurity) {
        this(spacecraftId, destination, virtualChannelId, maxSduLength, security, truncatedSecurity);
        services.forEach(this::configure);
    }

    private UslpVirtualChannelReceiver(int spacecraftId, boolean destination, int virtualChannelId, int maxSduLength,
                                       UslpSecurityAssociation.Receiver security,
                                       UslpSecurityAssociation.Receiver truncatedSecurity) {
        super(virtualChannelId);
        if (spacecraftId < 0 || spacecraftId > 0xFFFF || virtualChannelId < 0 || virtualChannelId > 62
                || maxSduLength < 1) {
            throw new IllegalArgumentException("Invalid USLP receive configuration");
        }
        this.spacecraftId = spacecraftId;
        this.destination = destination;
        if ((security != null && security.isTruncated())
                || (truncatedSecurity != null && (security == null || !truncatedSecurity.isTruncated()
                || truncatedSecurity.getSpi() == security.getSpi()))) {
            throw new IllegalArgumentException("Receiving associations disagree with the USLP frame formats");
        }
        this.maxSduLength = maxSduLength;
        this.security = security;
        this.truncatedSecurity = truncatedSecurity;
    }

    private void configure(int mapId, Service service) {
        if (mapId < 0 || mapId >= services.length) {
            throw new IllegalArgumentException("Invalid MAP ID: " + mapId);
        }
        services[mapId] = Objects.requireNonNull(service, "service");
    }

    /**
     * Enables COP-1 reception on this VC. Submit decoded wire frames to
     * {@link #processFrame(UslpTransferFrame)} and use the FARM's CLCW for
     * reporting. Accepted user data proceeds through SDLS and normal extraction.
     * Configure this endpoint before delivering any frames and dispose the FARM
     * when the endpoint is retired.
     *
     * @param configuration managed frame configuration with COP-1 enabled
     * @param retransmissionAllowed whether the FARM allows retransmission
     * @param bufferSize capacity of the FARM delivery buffer
     * @param windowWidth width of the FARM sliding window
     * @param initialState initial FARM state, or null for lockout
     * @param initialSequence initial receive sequence number, from 0 to 255
     * @return the configured FARM and CLCW provider
     * @throws IllegalArgumentException if the profile or sequence does not support COP-1
     * @throws IllegalStateException if a FARM is already configured
     */
    public FarmEngine enableCop1(UslpFrameConfiguration configuration, boolean retransmissionAllowed,
                                 int bufferSize, int windowWidth, FarmState initialState, int initialSequence) {
        if (farm != null) {
            throw new IllegalStateException("USLP VC already has a FARM");
        }
        if (!configuration.isCop1Enabled() || initialSequence < 0 || initialSequence > 255) {
            throw new IllegalArgumentException("USLP FARM requires a COP-1 profile and an 8-bit initial sequence");
        }
        boolean truncatedSdls = configuration.isSdlsEnabled() && configuration.getTruncatedFrameLength() != 0;
        if (configuration.isSdlsEnabled() != (security != null) || truncatedSdls != (truncatedSecurity != null)) {
            throw new IllegalArgumentException("Receiving security associations disagree with the COP-1 profile");
        }
        farm = FarmEngine.forFrames(UslpTransferFrame.class, getVirtualChannelId(),
                frame -> matchesChannel(frame) && frame.isCop1Enabled()
                        && (frame.isTruncated() ? frame.getLength() == configuration.getTruncatedFrameLength()
                        : frame.getFrameCountLength() == configuration.getFrameCountLength(frame.isExpedited()))
                        && frame.isSdlsProtected() == (configuration.isSdlsEnabled() && !frame.isProtocolControlCommand()),
                this::processAcceptedFrame, retransmissionAllowed, bufferSize, windowWidth, initialState, initialSequence);
        return farm;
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
        if (!matchesChannel(frame) || frame.isCop1Enabled() != (farm != null)) {
            return;
        }
        if (farm != null) {
            farm.frameArrived(frame);
        } else {
            processAcceptedFrame(frame);
        }
    }

    private boolean matchesChannel(UslpTransferFrame frame) {
        return frame.isValid() && frame.getSpacecraftId() == spacecraftId && frame.isDestination() == destination
                && frame.getVirtualChannelId() == getVirtualChannelId();
    }

    private void processAcceptedFrame(UslpTransferFrame frame) {
        UslpSecurityAssociation.Receiver association = frame.isTruncated() ? truncatedSecurity : security;
        if (frame.isSdlsProtected() != (security != null) || (frame.isSdlsProtected() && association == null)) {
            rejectSecurity(frame, UslpSecurityAssociation.Failure.SECURITY_POLICY);
            return;
        }
        if (association == null) {
            extract(frame, frame);
            return;
        }
        UslpTransferFrame authenticated;
        try {
            authenticated = frame.processSecurity(association);
        } catch (UslpSecurityAssociation.VerificationException e) {
            rejectSecurity(frame, e.getReason());
            return;
        } catch (IllegalArgumentException e) {
            rejectSecurity(frame, UslpSecurityAssociation.Failure.INVALID_DATA_FIELD);
            return;
        }
        extract(authenticated, frame);
    }

    private void rejectSecurity(UslpTransferFrame frame, UslpSecurityAssociation.Failure failure) {
        notifyListeners(o -> o.sdlsFrameRejected(this, frame, failure));
    }

    private void extract(UslpTransferFrame frame, UslpTransferFrame received) {
        Assembly state = assemblies[frame.isExpedited() ? 1 : 0];
        Service service = services[frame.getMapId()];
        if (frame.isTruncated()) {
            receiveTruncated(frame, state, service);
            return;
        }
        int width = frame.getFrameCountLength();
        long count = frame.getVirtualChannelFrameCount();
        long mask = (1L << (8 * width)) - 1;
        boolean cop1Ad = frame.isCop1Enabled() && !frame.isExpedited();
        boolean sequenceReset = false;
        if (cop1Ad) {
            Object value = received.getAnnotationValue(FarmEngine.ANNOTATION_SEQUENCE_EPOCH);
            long epoch = value == null ? 0 : (Long) value;
            sequenceReset = epoch != adSequenceEpoch;
            adSequenceEpoch = epoch;
        } else if (width > 0 && state.width == width && count == state.lastCount) {
            return; // A repeated frame has already been processed.
        }
        notifyTransferFrameReceived(frame);
        ConstructionRule rule = frame.getConstructionRule();
        boolean fixed = rule.hasPointer();
        long expectedCount = !sequenceReset && width > 0 && state.width == width && state.lastCount >= 0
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

        if (frame.isProtocolControlCommand() || service == null || frame.getProtocolIdentifier() != service.upid) {
            state.interrupt(reception);
        } else {
            byte[] zone = frame.getDataZoneCopy();
            switch (service) {
                case ACCESS:
                    receiveAccess(frame, state, zone, reception);
                    break;
                case OCTET_STREAM:
                    if (rule == ConstructionRule.OCTET_STREAM) {
                        reception.serviceOutput = () -> notifyListeners(o -> o.octetStreamDataExtracted(this, frame, zone));
                    } else {
                        reception.gap = true;
                    }
                    break;
                case PACKET:
                    if (rule == ConstructionRule.PACKETS) {
                        receiveFixed(frame, frame.getPointer().orElseThrow(), state, zone, reception);
                    } else {
                        receiveVariable(frame, state, zone, reception);
                    }
                    break;
                default:
                    throw new AssertionError(service);
            }
            if (width == 0) {
                state.interrupt(reception);
            }
        }
        reception.publish();
    }

    private void receiveTruncated(UslpTransferFrame frame, Assembly state, Service service) {
        notifyTransferFrameReceived(frame);
        Reception reception = new Reception(-1, -1, -1);
        // Annex D frames are expedited and do not consume the ordinary VC frame count.
        state.interrupt(reception);
        if (service == Service.ACCESS) {
            if (frame.getDataZoneLength() <= maxSduLength) {
                reception.access(frame, frame.getDataZoneCopy());
            } else {
                reception.gap = true;
            }
        }
        reception.publish();
    }

    private void receiveAccess(UslpTransferFrame frame, Assembly state, byte[] zone, Reception reception) {
        ConstructionRule rule = frame.getConstructionRule();
        boolean first;
        boolean last;
        int length = zone.length;
        switch (rule) {
            case ACCESS_START:
            case ACCESS_CONTINUATION:
                first = rule == ConstructionRule.ACCESS_START;
                int pointer = frame.getPointer().orElseThrow();
                last = pointer != UslpTransferFrame.NO_BOUNDARY;
                if (last) {
                    length = pointer + 1;
                }
                break;
            case UNSEGMENTED:
            case START_SEGMENT:
            case CONTINUING_SEGMENT:
            case LAST_SEGMENT:
                first = rule == ConstructionRule.UNSEGMENTED || rule == ConstructionRule.START_SEGMENT;
                last = rule == ConstructionRule.UNSEGMENTED || rule == ConstructionRule.LAST_SEGMENT;
                break;
            default:
                state.interrupt(reception);
                reception.gap = true;
                return;
        }
        if (first) {
            state.interrupt(reception);
        }
        if ((!first && state.access == null) || (frame.getFrameCountLength() == 0 && !last)
                || length > maxSduLength - (state.access == null ? 0 : state.access.size())) {
            state.interrupt(reception);
            reception.gap = true;
            return;
        }
        if (first && last) {
            reception.access(frame, length == zone.length ? zone : Arrays.copyOf(zone, length));
        } else {
            if (first) {
                state.access = new ByteArrayOutputStream(length);
                state.firstFrame = frame;
            }
            state.access.write(zone, 0, length);
            if (last) {
                reception.access(state.firstFrame, state.access.toByteArray());
                state.clearPacket();
            }
        }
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
        private Runnable serviceOutput;
        private final List<PacketReception> packets = new ArrayList<>();

        private Reception(long expectedCount, long receivedCount, long missingFrames) {
            this.expectedCount = expectedCount;
            this.receivedCount = receivedCount;
            this.missingFrames = missingFrames;
            this.gap = missingFrames > 0;
        }

        private void access(UslpTransferFrame firstFrame, byte[] data) {
            serviceOutput = () -> notifyListeners(o -> o.accessSduExtracted(UslpVirtualChannelReceiver.this, firstFrame, data));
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
            if (serviceOutput != null) {
                serviceOutput.run();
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
        private ByteArrayOutputStream access;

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
                long limit = idle ? Math.max(maxSduLength, UslpTransferFrame.MAX_FRAME_LENGTH) : maxSduLength;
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
            access = null;
        }
    }
}
