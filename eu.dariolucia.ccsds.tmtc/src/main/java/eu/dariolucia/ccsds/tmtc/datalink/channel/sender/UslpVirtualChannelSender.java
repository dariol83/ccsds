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
import java.util.function.IntFunction;
import java.util.function.Supplier;

/**
 * Builds Packet, Access, Octet Stream or Only Idle Data frames for one USLP VC. Use one sender for all
 * MAPs of that VC so they share the two service-class counters. Callers must
 * serialize access to this sender. Each completed batch is published in order to
 * registered {@link IVirtualChannelSenderOutput} listeners and also returned by
 * the explicit VC and MAP batch methods. Applications route those frames
 * through any required COP-1 and security processing before channel coding.
 */
public final class UslpVirtualChannelSender extends AbstractVirtualChannelSender<UslpTransferFrame> {

    private static final int IDLE_VC_ID = 63;
    private static final byte[] EMPTY = new byte[0];

    private final UslpFrameConfiguration configuration;
    private final boolean destination;
    private final Supplier<byte[]> insertZoneSupplier;
    private final Supplier<byte[]> ocfSupplier;
    private final IntFunction<byte[]> securityHeaderSupplier;
    private final IntFunction<byte[]> securityTrailerSupplier;
    private final int dataZoneCapacity;
    private final long[] nextCount = new long[2];
    private FixedPackets pendingPackets;
    private int idleShiftRegister = -1;

    /**
     * @param configuration managed frame parameters
     * @param spacecraftId unsigned spacecraft ID
     * @param destination whether the spacecraft is the destination
     * @param virtualChannelId user-data VC ID from 0 to 62, or 63 for fixed-length idle frames
     */
    public UslpVirtualChannelSender(UslpFrameConfiguration configuration, int spacecraftId, boolean destination,
                                    int virtualChannelId) {
        this(configuration, spacecraftId, destination, virtualChannelId, null, null);
    }

    /**
     * @param configuration managed frame parameters
     * @param spacecraftId unsigned spacecraft ID
     * @param destination whether the spacecraft is the destination
     * @param virtualChannelId VC ID
     * @param insertZoneSupplier Insert Zone contents, or null when absent
     * @param ocfSupplier OCF contents, or null when absent
     */
    public UslpVirtualChannelSender(UslpFrameConfiguration configuration, int spacecraftId, boolean destination,
                                    int virtualChannelId, Supplier<byte[]> insertZoneSupplier, Supplier<byte[]> ocfSupplier) {
        this(configuration, spacecraftId, destination, virtualChannelId, insertZoneSupplier, ocfSupplier, null, null);
    }

    /**
     * Configures per-frame suppliers for managed fields. Each security supplier
     * receives the field's managed length for the frame being built. Applications
     * applying security downstream can supply reserved fields of those lengths.
     *
     * @param configuration managed frame parameters
     * @param spacecraftId unsigned spacecraft ID
     * @param destination whether the spacecraft is the destination
     * @param virtualChannelId VC ID
     * @param insertZoneSupplier Insert Zone contents, or null when absent
     * @param ocfSupplier OCF contents, or null when absent
     * @param securityHeaderSupplier opaque security header bytes, or null when absent
     * @param securityTrailerSupplier opaque security trailer bytes, or null when absent
     */
    public UslpVirtualChannelSender(UslpFrameConfiguration configuration, int spacecraftId, boolean destination,
                                    int virtualChannelId, Supplier<byte[]> insertZoneSupplier,
                                    Supplier<byte[]> ocfSupplier,
                                    IntFunction<byte[]> securityHeaderSupplier,
                                    IntFunction<byte[]> securityTrailerSupplier) {
        super(spacecraftId, virtualChannelId, Objects.requireNonNull(configuration, "configuration").isFecfPresent());
        this.configuration = configuration;
        if (spacecraftId < 0 || spacecraftId > 0xFFFF || virtualChannelId < 0 || virtualChannelId > IDLE_VC_ID) {
            throw new IllegalArgumentException("Invalid USLP channel address");
        }
        if (virtualChannelId == IDLE_VC_ID && !configuration.isFixedLength()) {
            throw new IllegalArgumentException("USLP idle VC requires a fixed-length profile");
        }
        boolean securityHeaderPresent = configuration.getSecurityHeaderLength(false) > 0
                || configuration.getSecurityHeaderLength(true) > 0;
        boolean securityTrailerPresent = configuration.getSecurityTrailerLength(false) > 0
                || configuration.getSecurityTrailerLength(true) > 0;
        if ((securityHeaderPresent && securityHeaderSupplier == null)
                || (securityTrailerPresent && securityTrailerSupplier == null)) {
            throw new IllegalArgumentException("USLP security fields require suppliers for their managed lengths");
        }
        if (virtualChannelId == IDLE_VC_ID && (securityHeaderPresent || securityTrailerPresent)) {
            throw new IllegalArgumentException("USLP idle frames cannot carry security fields");
        }
        this.securityHeaderSupplier = securityHeaderSupplier;
        this.securityTrailerSupplier = securityTrailerSupplier;
        this.destination = destination;
        this.insertZoneSupplier = insertZoneSupplier;
        this.ocfSupplier = ocfSupplier;
        this.dataZoneCapacity = dataZoneCapacity(false, ocfSupplier != null);
    }

    private int dataZoneCapacity(boolean expedited, boolean reserveOcf) {
        int countLength = configuration.getFrameCountLength(expedited);
        boolean includeOcf = configuration.getOcfPolicy() == UslpFrameConfiguration.OcfPolicy.REQUIRED
                || (reserveOcf && configuration.getOcfPolicy() == UslpFrameConfiguration.OcfPolicy.OPTIONAL);
        return new UslpTransferFrameBuilder(configuration)
                .setSequence(expedited, false, countLength == 0 ? -1 : 0)
                .setOcf(includeOcf ? new byte[4] : null)
                .getFreeUserDataLength();
    }

    /**
     * Dispatches sequence-controlled packets on MAP zero. A partially filled
     * fixed-length frame is retained across calls. Variable-length frames are
     * released in the same call.
     *
     * @param packets packets in transmission order
     * @return remaining capacity of the pending frame, or the default capacity
     */
    @Override
    public int dispatch(Collection<IPacket> packets) {
        requireUserDataChannel();
        Batch batch = new Batch(0, false, insertZoneSupplier, ocfSupplier);
        if (!configuration.isFixedLength()) {
            sendMapPackets(packets, batch);
            return dataZoneCapacity;
        }
        FixedPackets packing = pendingPackets == null
                ? new FixedPackets(batch.capacity) : new FixedPackets(pendingPackets);
        for (IPacket packet : packets) {
            packing.append(packetBytes(packet), batch);
        }
        pendingPackets = packing.used == 0 ? null : packing;
        batch.publish(packing.used);
        return batch.capacity - packing.used;
    }

    /**
     * Releases a pending fixed-length dispatch frame with an Encapsulation Idle
     * Packet in the unused tail. Calls with no pending frame have no effect.
     * Drain pending packets before using the explicit Packet, Access or Octet
     * Stream send methods on this sender.
     */
    public void flush() {
        if (pendingPackets == null) {
            return;
        }
        Batch batch = new Batch(0, false, insertZoneSupplier, ocfSupplier);
        new FixedPackets(pendingPackets).finish(batch);
        pendingPackets = null;
        batch.publish();
    }

    /** @return data-zone capacity for the default sequence-controlled frame */
    @Override
    public int getMaxUserDataLength() {
        return dataZoneCapacity;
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
        return sendMapPackets(packets, newDataBatch(mapId, expedited, () -> insertZone, ocf == null ? null : () -> ocf));
    }

    /**
     * @param mapId managed MAP ID
     * @param packets data to transmit
     * @param expedited whether to use the expedited service
     * @return frames generated using the configured per-frame suppliers
     */
    public List<UslpTransferFrame> sendMapPackets(int mapId, Collection<? extends IPacket> packets, boolean expedited) {
        return sendMapPackets(packets, newDataBatch(mapId, expedited, insertZoneSupplier, ocfSupplier));
    }

    private List<UslpTransferFrame> sendMapPackets(Collection<? extends IPacket> packets, Batch batch) {
        if (configuration.isFixedLength()) {
            FixedPackets packing = new FixedPackets(batch.capacity);
            for (IPacket packet : packets) {
                packing.append(packetBytes(packet), batch);
            }
            packing.finish(batch);
        } else {
            for (IPacket packet : packets) {
                byte[] data = packetBytes(packet);
                if (batch.width == 0 && data.length > batch.capacity) {
                    throw new IllegalArgumentException("A packet spanning USLP frames requires a frame counter");
                }
                for (int offset = 0; offset < data.length; ) {
                    int end = offset + Math.min(batch.capacity, data.length - offset);
                    batch.append(segmentRule(offset == 0, end == data.length), 0, -1,
                            Arrays.copyOfRange(data, offset, end));
                    offset = end;
                }
            }
        }
        return batch.publish();
    }

    private static byte[] packetBytes(IPacket packet) {
        if (!(packet instanceof SpacePacket) && !(packet instanceof EncapsulationPacket)) {
            throw new IllegalArgumentException("Unsupported USLP packet type");
        }
        return packet.getPacket();
    }

    private static final class FixedPackets {
        private final byte[] zone;
        private int used;
        private int pointer = UslpTransferFrame.NO_BOUNDARY;

        private FixedPackets(int capacity) {
            zone = new byte[capacity];
        }

        private FixedPackets(FixedPackets pending) {
            zone = pending.zone.clone();
            used = pending.used;
            pointer = pending.pointer;
        }

        private void append(byte[] packet, Batch batch) {
            if (batch.width == 0) {
                if (packet.length > zone.length) {
                    throw new IllegalArgumentException("A packet spanning USLP frames requires a frame counter");
                }
                if (packet.length > zone.length - used) {
                    finish(batch);
                }
            }
            if (pointer == UslpTransferFrame.NO_BOUNDARY) {
                pointer = used;
            }
            for (int offset = 0; offset < packet.length; ) {
                int length = Math.min(zone.length - used, packet.length - offset);
                System.arraycopy(packet, offset, zone, used, length);
                used += length;
                offset += length;
                if (used == zone.length) {
                    emit(batch, pointer);
                }
            }
        }

        private void finish(Batch batch) {
            if (used != 0) {
                emit(batch, fill(zone, used, pointer));
            }
        }

        private void emit(Batch batch, int firstHeaderPointer) {
            batch.append(ConstructionRule.PACKETS, 0, firstHeaderPointer, zone);
            used = 0;
            pointer = UslpTransferFrame.NO_BOUNDARY;
        }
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
        return sendMapAccess(sdu, newDataBatch(mapId, expedited, () -> insertZone, ocf == null ? null : () -> ocf));
    }

    /**
     * @param mapId managed MAP ID
     * @param sdu data to transmit
     * @param expedited whether to use the expedited service
     * @return frames generated using the configured per-frame suppliers
     */
    public List<UslpTransferFrame> sendMapAccess(int mapId, byte[] sdu, boolean expedited) {
        return sendMapAccess(sdu, newDataBatch(mapId, expedited, insertZoneSupplier, ocfSupplier));
    }

    private List<UslpTransferFrame> sendMapAccess(byte[] sdu, Batch batch) {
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
        return sendOctets(mapId, octets, expedited, ocf == null ? null : () -> ocf);
    }

    /**
     * @param mapId managed MAP ID
     * @param octets octets to send
     * @param expedited whether to use the expedited service
     * @return frames generated using the configured OCF supplier
     */
    public List<UslpTransferFrame> sendMapOctetStream(int mapId, byte[] octets, boolean expedited) {
        return sendOctets(mapId, octets, expedited, ocfSupplier);
    }

    private List<UslpTransferFrame> sendOctets(int mapId, byte[] octets, boolean expedited, Supplier<byte[]> ocf) {
        if (configuration.isFixedLength()) {
            throw new IllegalStateException("USLP MAP Octet Stream requires variable-length frames");
        }
        Batch batch = newDataBatch(mapId, expedited, null, ocf);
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
        requireNoPendingPackets();
        UslpTransferFrame frame = newDataBuilder(mapId, true).buildTruncated(sdu);
        notifyTransferFrameGenerated(frame, 0);
        return frame;
    }

    /**
     * Dispatches an Only Idle Data frame using the configured Insert Zone and OCF suppliers.
     *
     * @param idlePattern ignored because USLP requires the continuous Annex H pseudo-noise sequence
     * @throws IllegalStateException if this sender is configured for a user-data VC
     */
    @Override
    public void dispatchIdle(byte[] idlePattern) {
        dispatchIdleFrame(insertZoneSupplier, ocfSupplier);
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
        dispatchIdleFrame(() -> insertZone, ocf == null ? null : () -> ocf);
    }

    private void dispatchIdleFrame(Supplier<byte[]> insertZone, Supplier<byte[]> ocf) {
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

    private Batch newDataBatch(int mapId, boolean expedited, Supplier<byte[]> insertZone, Supplier<byte[]> ocf) {
        requireUserDataChannel();
        requireNoPendingPackets();
        return new Batch(mapId, expedited, insertZone, ocf);
    }

    private void requireNoPendingPackets() {
        if (pendingPackets != null) {
            throw new IllegalStateException("Flush pending USLP packet dispatch before sending an explicit batch");
        }
    }

    private UslpTransferFrameBuilder newDataBuilder(int mapId, boolean truncated) {
        int headerLength = configuration.getSecurityHeaderLength(truncated);
        int trailerLength = configuration.getSecurityTrailerLength(truncated);
        return new UslpTransferFrameBuilder(configuration)
                .setAddress(getSpacecraftId(), destination, getVirtualChannelId(), mapId)
                .setSecurity(headerLength == 0 ? EMPTY : securityHeaderSupplier.apply(headerLength),
                        trailerLength == 0 ? EMPTY : securityTrailerSupplier.apply(trailerLength));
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
        private final int mapId;
        private final Supplier<byte[]> insertZone;
        private final Supplier<byte[]> ocf;
        private final int capacity;
        private final List<UslpTransferFrame> frames = new ArrayList<>();

        private Batch(int mapId, boolean expedited, Supplier<byte[]> insertZone, Supplier<byte[]> ocf) {
            if (mapId < 0 || mapId > 15) {
                throw new IllegalArgumentException("Invalid USLP MAP ID: " + mapId);
            }
            this.mapId = mapId;
            this.insertZone = insertZone;
            this.ocf = ocf;
            this.expedited = expedited;
            qos = expedited ? 1 : 0;
            width = configuration.getFrameCountLength(expedited);
            mask = (1L << (8 * width)) - 1;
            capacity = dataZoneCapacity(expedited, ocf != null);
            if (capacity == 0) {
                throw new IllegalArgumentException("USLP frame has no user data capacity");
            }
        }

        private void append(ConstructionRule rule, int upid, int pointer, byte[] data) {
            long count = width == 0 ? -1 : (nextCount[qos] + frames.size()) & mask;
            UslpTransferFrame frame = newDataBuilder(mapId, false)
                    .setSequence(expedited, false, count)
                    .setInsertZone(insertZone == null ? EMPTY : insertZone.get())
                    .setOcf(ocf == null ? null : ocf.get())
                    .setDataZone(rule, upid, pointer, data).build();
            frames.add(frame);
        }

        private List<UslpTransferFrame> publish() {
            return publish(0);
        }

        private List<UslpTransferFrame> publish(int bufferedBytes) {
            nextCount[qos] = (nextCount[qos] + frames.size()) & mask;
            // Publish only after the entire batch has been encoded successfully.
            for (UslpTransferFrame frame : frames) {
                notifyTransferFrameGenerated(frame, bufferedBytes);
            }
            return frames;
        }
    }
}
