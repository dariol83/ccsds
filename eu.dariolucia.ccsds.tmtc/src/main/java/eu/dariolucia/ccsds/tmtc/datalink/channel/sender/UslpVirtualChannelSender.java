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

import eu.dariolucia.ccsds.tmtc.cop1.fop.FopEngine;
import eu.dariolucia.ccsds.tmtc.datalink.builder.UslpTransferFrameBuilder;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpFrameConfiguration;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame.ConstructionRule;
import eu.dariolucia.ccsds.tmtc.datalink.security.UslpSecurityAssociation;
import eu.dariolucia.ccsds.tmtc.transport.builder.EncapsulationPacketBuilder;
import eu.dariolucia.ccsds.tmtc.transport.pdu.EncapsulationPacket;
import eu.dariolucia.ccsds.tmtc.transport.pdu.IPacket;
import eu.dariolucia.ccsds.tmtc.transport.pdu.SpacePacket;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * Builds Packet, Access, Octet Stream or Only Idle Data frames for one USLP VC. Use one sender for all
 * MAPs of that VC so they share the two service-class counters. Callers must
 * serialize access to this sender. Each completed batch is published in order to
 * registered {@link IVirtualChannelSenderOutput} listeners and also returned by
 * the explicit VC and MAP batch methods.
 */
public final class UslpVirtualChannelSender extends AbstractVirtualChannelSender<UslpTransferFrame> {

    private static final int IDLE_VC_ID = 63;

    private final UslpFrameConfiguration configuration;
    private final UslpSecurityAssociation.Sender security;
    private final UslpSecurityAssociation.Sender truncatedSecurity;
    private final boolean destination;
    private final byte[] defaultInsertZone;
    private final byte[] defaultOcf;
    private final int defaultDataZoneCapacity;
    private final long[] nextCount = new long[2];
    private int idleShiftRegister = -1;

    /**
     * @param configuration managed frame parameters
     * @param spacecraftId unsigned spacecraft ID
     * @param destination whether the spacecraft is the destination
     * @param virtualChannelId user-data VC ID from 0 to 62, or 63 for fixed-length idle frames
     */
    public UslpVirtualChannelSender(UslpFrameConfiguration configuration, int spacecraftId, boolean destination,
                            int virtualChannelId) {
        this(configuration, spacecraftId, destination, virtualChannelId, new byte[0], null);
    }

    /**
     * Configures the frame fields for default sequence-controlled packet or idle dispatch.
     * Explicit VC and MAP batches can supply their own fields.
     *
     * @param configuration managed frame parameters
     * @param spacecraftId unsigned spacecraft ID
     * @param destination whether the spacecraft is the destination
     * @param virtualChannelId user-data VC ID from 0 to 62, or 63 for fixed-length idle frames
     * @param defaultInsertZone Insert Zone contents for default dispatch, empty when absent
     * @param defaultOcf OCF contents for default dispatch, null when absent
     */
    public UslpVirtualChannelSender(UslpFrameConfiguration configuration, int spacecraftId, boolean destination,
                            int virtualChannelId, byte[] defaultInsertZone, byte[] defaultOcf) {
        this(configuration, spacecraftId, destination, virtualChannelId, defaultInsertZone, defaultOcf, null, null);
    }

    /**
     * Configures sending security associations together with the managed frame formats.
     *
     * @param configuration managed frame parameters
     * @param spacecraftId unsigned spacecraft ID
     * @param destination whether the spacecraft is the destination
     * @param virtualChannelId VC ID, from 0 to 62 for SDLS
     * @param defaultInsertZone Insert Zone contents for default dispatch, empty when absent
     * @param defaultOcf OCF contents for default dispatch, null when absent
     * @param security ordinary sending association, required if SDLS is enabled
     * @param truncatedSecurity truncated sending association, required if SDLS and truncation are enabled
     */
    public UslpVirtualChannelSender(UslpFrameConfiguration configuration, int spacecraftId, boolean destination,
                                    int virtualChannelId, byte[] defaultInsertZone, byte[] defaultOcf,
                                    UslpSecurityAssociation.Sender security,
                                    UslpSecurityAssociation.Sender truncatedSecurity) {
        super(spacecraftId, virtualChannelId, Objects.requireNonNull(configuration, "configuration").isFecfPresent());
        this.configuration = configuration;
        if (spacecraftId < 0 || spacecraftId > 0xFFFF || virtualChannelId < 0 || virtualChannelId > IDLE_VC_ID) {
            throw new IllegalArgumentException("Invalid USLP channel address");
        }
        if (virtualChannelId == IDLE_VC_ID && !configuration.isFixedLength()) {
            throw new IllegalArgumentException("USLP idle VC requires a fixed-length profile");
        }
        boolean truncatedSdls = configuration.isSdlsEnabled() && configuration.getTruncatedFrameLength() != 0;
        if (configuration.isSdlsEnabled() != (security != null)
                || (security != null && (security.isTruncated() || virtualChannelId == IDLE_VC_ID))
                || truncatedSdls != (truncatedSecurity != null)
                || (truncatedSecurity != null && (!truncatedSecurity.isTruncated()
                || truncatedSecurity.getSpi() == security.getSpi()))) {
            throw new IllegalArgumentException("Sending associations disagree with the managed USLP frame formats");
        }
        this.security = security;
        this.truncatedSecurity = truncatedSecurity;
        this.destination = destination;
        this.defaultInsertZone = defaultInsertZone.clone();
        this.defaultOcf = defaultOcf == null ? null : defaultOcf.clone();
        this.defaultDataZoneCapacity = new UslpTransferFrameBuilder(configuration, security)
                .setOcf(this.defaultOcf).getFreeUserDataLength();
    }

    /**
     * Creates the COP-1 FOP for this VC. Pass the frames produced by the VC sender
     * to the FOP in generation order and use the FOP output for channel coding.
     * The FOP assigns the sequence number at first transmission and retains the
     * finalized frame for retransmission. The caller owns the FOP lifecycle.
     *
     * @param output lower-layer function returning true when it accepts the frame
     * @return the FOP for this virtual channel
     * @throws IllegalStateException if the VC configuration has no COP-1
     */
    public FopEngine createFop(Function<? super UslpTransferFrame, Boolean> output) {
        if (!configuration.isCop1Enabled() || getVirtualChannelId() == IDLE_VC_ID) {
            throw new IllegalStateException("USLP COP-1 requires a managed user VC");
        }
        // Check the managed BC fields before handing the control factories to the FOP thread.
        newControlFrameBuilder().buildCop1SetVr(0);
        // BC and BD share the expedited count. Only the FOP thread assigns it.
        int width = configuration.getFrameCountLength(true);
        long mask = (1L << (8 * width)) - 1;
        long[] expeditedCount = {0};
        return FopEngine.forFrames(UslpTransferFrame.class, getVirtualChannelId(), this::matchesCop1Channel,
                () -> newControlFrameBuilder().buildCop1Unlock(),
                sequence -> newControlFrameBuilder().buildCop1SetVr(sequence),
                (frame, sequence) -> {
                    if (frame.getFrameCountLength() == 0) {
                        return frame;
                    }
                    if (sequence >= 0) {
                        return frame.withCop1FrameCount(sequence);
                    }
                    UslpTransferFrame completed = frame.withCop1FrameCount(expeditedCount[0]);
                    expeditedCount[0] = (expeditedCount[0] + 1) & mask;
                    return completed;
                }, output);
    }

    private boolean matchesCop1Channel(UslpTransferFrame frame) {
        return frame.isValid() && frame.isCop1Enabled() && frame.getSpacecraftId() == getSpacecraftId()
                && frame.isDestination() == destination && frame.getVirtualChannelId() == getVirtualChannelId()
                && frame.isSdlsProtected() == configuration.isSdlsEnabled()
                && (frame.isTruncated() ? frame.getLength() == configuration.getTruncatedFrameLength()
                : frame.getFrameCountLength() == configuration.getFrameCountLength(frame.isExpedited()));
    }

    private UslpTransferFrameBuilder newControlFrameBuilder() {
        return new UslpTransferFrameBuilder(configuration)
                .setAddress(getSpacecraftId(), destination, getVirtualChannelId(), 0)
                .setInsertZone(defaultInsertZone)
                .setOcf(defaultOcf);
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
        Batch batch = newDataBatch(mapId, expedited, insertZone, ocf);
        int width = batch.width;
        int capacity = batch.capacity;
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
                    batch.append(ConstructionRule.PACKETS, 0, finalPointer, zone);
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
                        batch.append(ConstructionRule.PACKETS, 0, pointer, zone);
                        used = 0;
                        pointer = UslpTransferFrame.NO_BOUNDARY;
                    }
                }
            } else {
                for (int offset = 0; offset < data.length; ) {
                    int end = offset + Math.min(capacity, data.length - offset);
                    ConstructionRule rule = segmentRule(offset == 0, end == data.length);
                    batch.append(rule, 0, -1, Arrays.copyOfRange(data, offset, end));
                    offset = end;
                }
            }
        }
        if (used != 0) {
            int finalPointer = fill(zone, used, pointer);
            batch.append(ConstructionRule.PACKETS, 0, finalPointer, zone);
        }
        return batch.publish();
    }

    /**
     * Sends one VC Access SDU using MAP ID zero.
     *
     * @param sdu the complete Access SDU
     * @param expedited whether to use the expedited service
     * @param insertZone Insert Zone contents, empty when absent
     * @param ocf OCF contents, null when absent
     * @return frames in transmission order
     */
    public List<UslpTransferFrame> sendVcAccess(byte[] sdu, boolean expedited, byte[] insertZone, byte[] ocf) {
        return sendMapAccess(0, sdu, expedited, insertZone, ocf);
    }

    /**
     * Sends one MAP Access SDU. Fixed-length frames use a Last Valid Octet Pointer
     * and zero fill in the last zone. Variable-length frames use segment rules.
     *
     * @param mapId managed MAP ID
     * @param sdu the complete Access SDU
     * @param expedited whether to use the expedited service
     * @param insertZone Insert Zone contents, empty when absent
     * @param ocf OCF contents, null when absent
     * @return frames in transmission order
     */
    public List<UslpTransferFrame> sendMapAccess(int mapId, byte[] sdu, boolean expedited,
                                                byte[] insertZone, byte[] ocf) {
        Batch batch = newDataBatch(mapId, expedited, insertZone, ocf);
        if (sdu.length == 0 || (sdu.length > batch.capacity && batch.width == 0)) {
            throw new IllegalArgumentException("USLP Access requires a nonempty SDU and a counter for segmentation");
        }
        boolean fixed = configuration.isFixedLength();
        for (int offset = 0; offset < sdu.length; ) {
            int length = Math.min(batch.capacity, sdu.length - offset);
            boolean first = offset == 0;
            boolean last = offset + length == sdu.length;
            ConstructionRule rule;
            int pointer = -1;
            byte[] zone;
            if (fixed) {
                rule = first ? ConstructionRule.ACCESS_START : ConstructionRule.ACCESS_CONTINUATION;
                pointer = last ? length - 1 : UslpTransferFrame.NO_BOUNDARY;
                zone = new byte[batch.capacity];
                System.arraycopy(sdu, offset, zone, 0, length);
            } else {
                rule = segmentRule(first, last);
                zone = Arrays.copyOfRange(sdu, offset, offset + length);
            }
            batch.append(rule, UslpTransferFrame.ACCESS_UPID, pointer, zone);
            offset += length;
        }
        return batch.publish();
    }

    /**
     * Sends octets in order on a variable-length MAP Octet Stream endpoint.
     * Each generated frame carries one chunk, without SDU boundaries.
     *
     * @param mapId managed MAP ID
     * @param octets octets to send
     * @param expedited whether to use the expedited service
     * @param ocf OCF contents, null when absent
     * @return frames in transmission order
     */
    public List<UslpTransferFrame> sendMapOctetStream(int mapId, byte[] octets, boolean expedited, byte[] ocf) {
        if (configuration.isFixedLength()) {
            throw new IllegalStateException("USLP MAP Octet Stream requires variable-length frames");
        }
        Batch batch = newDataBatch(mapId, expedited, new byte[0], ocf);
        for (int offset = 0; offset < octets.length; ) {
            int end = offset + Math.min(batch.capacity, octets.length - offset);
            batch.append(ConstructionRule.OCTET_STREAM, UslpTransferFrame.OCTET_STREAM_UPID, -1,
                    Arrays.copyOfRange(octets, offset, end));
            offset = end;
        }
        return batch.publish();
    }

    /**
     * Sends a single expedited Annex D MAP Access frame without advancing either ordinary frame counter.
     *
     * @param mapId managed MAP ID
     * @param sdu the complete SDU, sized to fill the truncated data zone
     * @return the transmitted frame
     */
    public UslpTransferFrame sendTruncatedMapAccess(int mapId, byte[] sdu) {
        requireUserDataChannel();
        UslpTransferFrame frame = new UslpTransferFrameBuilder(configuration, truncatedSecurity)
                .setAddress(getSpacecraftId(), destination, getVirtualChannelId(), mapId)
                .buildTruncated(sdu);
        notifyTransferFrameGenerated(frame, 0);
        return frame;
    }

    /**
     * Dispatches an Only Idle Data frame using the default Insert Zone and OCF fields.
     *
     * @param idlePattern ignored because USLP requires the continuous Annex H pseudo-noise sequence
     * @throws IllegalStateException if this sender is configured for a user-data VC
     */
    @Override
    public void dispatchIdle(byte[] idlePattern) {
        dispatchIdle(defaultInsertZone, defaultOcf);
    }

    /**
     * Dispatches an Only Idle Data frame with per-frame Insert Zone and OCF values.
     * Each call continues the Annex H pseudo-noise sequence from the previous idle frame.
     *
     * @param insertZone Insert Service bytes, empty when absent
     * @param ocf OCF contents, null when absent
     * @throws IllegalStateException if this sender is configured for a user-data VC
     */
    public void dispatchIdle(byte[] insertZone, byte[] ocf) {
        if (getVirtualChannelId() != IDLE_VC_ID) {
            throw new IllegalStateException("USLP idle frames require VC " + IDLE_VC_ID);
        }
        Batch batch = new Batch(0, false, insertZone, ocf);
        byte[] zone = new byte[batch.capacity];
        int register = idleShiftRegister;
        for (int i = 0; i < zone.length; i++) {
            int value = 0;
            for (int j = 0; j < 8; j++) {
                value = (value << 1) | (register & 1);
                // Annex H Fibonacci form, with D1 in bit 31 and D32 in bit 0.
                int feedback = ((register >>> 31) ^ (register >>> 30) ^ (register >>> 10) ^ register) & 1;
                register = (register >>> 1) | (feedback << 31);
            }
            zone[i] = (byte) value;
        }
        batch.append(ConstructionRule.ACCESS_START, 31, zone.length - 1, zone);
        idleShiftRegister = register;
        batch.publish();
    }

    private Batch newDataBatch(int mapId, boolean expedited, byte[] insertZone, byte[] ocf) {
        requireUserDataChannel();
        return new Batch(mapId, expedited, insertZone, ocf);
    }

    private void requireUserDataChannel() {
        if (getVirtualChannelId() == IDLE_VC_ID) {
            throw new IllegalStateException("USLP VC " + IDLE_VC_ID + " is reserved for idle frames");
        }
    }

    private static ConstructionRule segmentRule(boolean first, boolean last) {
        if (first) {
            return last ? ConstructionRule.UNSEGMENTED : ConstructionRule.START_SEGMENT;
        }
        return last ? ConstructionRule.LAST_SEGMENT : ConstructionRule.CONTINUING_SEGMENT;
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

    private final class Batch {
        private final boolean expedited;
        private final int qos;
        private final int width;
        private final long mask;
        private final UslpTransferFrameBuilder builder;
        private final int capacity;
        private final List<UslpTransferFrame> frames = new ArrayList<>();

        private Batch(int mapId, boolean expedited, byte[] insertZone, byte[] ocf) {
            this.expedited = expedited;
            qos = expedited ? 1 : 0;
            width = configuration.getFrameCountLength(expedited);
            mask = (1L << (8 * width)) - 1;
            builder = new UslpTransferFrameBuilder(configuration, security)
                    .setAddress(getSpacecraftId(), destination, getVirtualChannelId(), mapId)
                    .setSequence(expedited, false, width == 0 ? -1 : nextCount[qos])
                    .setInsertZone(insertZone)
                    .setOcf(ocf);
            capacity = builder.getFreeUserDataLength();
            if (capacity == 0) {
                throw new IllegalArgumentException("USLP frame has no user data capacity");
            }
        }

        private void append(ConstructionRule rule, int upid, int pointer, byte[] data) {
            long count = width == 0 ? -1 : (nextCount[qos] + frames.size()) & mask;
            frames.add(builder.setSequence(expedited, false, count).setDataZone(rule, upid, pointer, data).build());
        }

        private List<UslpTransferFrame> publish() {
            nextCount[qos] = (nextCount[qos] + frames.size()) & mask;
            // Publish only after the entire batch has been encoded successfully.
            for (UslpTransferFrame frame : frames) {
                notifyTransferFrameGenerated(frame, 0);
            }
            return frames;
        }
    }
}
