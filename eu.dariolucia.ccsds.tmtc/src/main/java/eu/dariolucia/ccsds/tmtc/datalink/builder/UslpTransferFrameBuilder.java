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


package eu.dariolucia.ccsds.tmtc.datalink.builder;

import eu.dariolucia.ccsds.tmtc.algorithm.Crc16Algorithm;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpFrameConfiguration;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame.ConstructionRule;
import eu.dariolucia.ccsds.tmtc.datalink.security.UslpSecurityProcessor;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;

/**
 * Builds a USLP transfer frame from a complete, caller-supplied data zone.
 * Fixed-length frames require the caller to supply any idle fill as part of the data zone.
 * When enabled, SDLS protects the TFDF before FECF generation.
 */
public final class UslpTransferFrameBuilder implements ITransferFrameBuilder<UslpTransferFrame> {

    private final UslpFrameConfiguration configuration;
    private final UslpSecurityProcessor.Sender security;
    private int spacecraftId;
    private boolean destination;
    private int vcId;
    private int mapId;
    private boolean expedited;
    private boolean protocolControlCommand;
    private long frameCount = -1;
    private byte[] insertZone = new byte[0];
    private byte[] ocf;
    private byte[] securityHeader = new byte[0];
    private byte[] securityTrailer = new byte[0];
    private ConstructionRule rule;
    private int protocolIdentifier;
    private int pointer = -1;
    private byte[] dataZone = new byte[0];

    /**
     * @param configuration managed wire parameters for the VC
     */
    public UslpTransferFrameBuilder(UslpFrameConfiguration configuration) {
        this(configuration, null);
    }

    /**
     * @param configuration managed wire parameters for the VC
     * @param security sending association for the frame format being built, or null without SDLS
     */
    public UslpTransferFrameBuilder(UslpFrameConfiguration configuration, UslpSecurityProcessor.Sender security) {
        this.configuration = Objects.requireNonNull(configuration, "configuration");
        this.security = security;
    }

    /**
     * @param spacecraftId unsigned 16-bit spacecraft identifier
     * @param destination whether the spacecraft is the destination
     * @param virtualChannelId unsigned six-bit VC identifier
     * @param mapId unsigned four-bit MAP identifier
     * @return this builder
     */
    public UslpTransferFrameBuilder setAddress(int spacecraftId, boolean destination, int virtualChannelId, int mapId) {
        if (spacecraftId < 0 || spacecraftId > 0xFFFF || virtualChannelId < 0 || virtualChannelId > 63
                || mapId < 0 || mapId > 15) {
            throw new IllegalArgumentException("Invalid USLP address");
        }
        this.spacecraftId = spacecraftId;
        this.destination = destination;
        this.vcId = virtualChannelId;
        this.mapId = mapId;
        return this;
    }

    /**
     * @param expedited bypass flag
     * @param protocolControlCommand whether the data field carries a control command
     * @param frameCount unsigned frame count, or -1 if the configured counter width is zero
     * @return this builder
     */
    public UslpTransferFrameBuilder setSequence(boolean expedited, boolean protocolControlCommand, long frameCount) {
        int countLength = configuration.getFrameCountLength(expedited);
        if (countLength == 0 ? frameCount != -1 : frameCount < 0 || frameCount >= (1L << (8 * countLength))) {
            throw new IllegalArgumentException("Frame count does not fit configured USLP counter");
        }
        if (!expedited && protocolControlCommand) {
            throw new IllegalArgumentException("Reserved bypass/control combination");
        }
        this.expedited = expedited;
        this.protocolControlCommand = protocolControlCommand;
        this.frameCount = frameCount;
        return this;
    }

    /**
     * @param insertZone data matching the configured length, empty when absent
     * @return this builder
     */
    public UslpTransferFrameBuilder setInsertZone(byte[] insertZone) {
        if (insertZone.length != configuration.getInsertZoneLength()) {
            throw new IllegalArgumentException("Insert Zone does not match managed length");
        }
        this.insertZone = insertZone.clone();
        return this;
    }

    /**
     * @param ocf four OCF octets, or null when absent
     * @return this builder
     */
    public UslpTransferFrameBuilder setOcf(byte[] ocf) {
        if (ocf != null && ocf.length != 4) {
            throw new IllegalArgumentException("USLP OCF must contain four octets");
        }
        this.ocf = ocf == null ? null : ocf.clone();
        return this;
    }

    /**
     * Supplies opaque security fields when the caller provides the wire TFDF.
     *
     * @param header security header bytes
     * @param trailer security trailer bytes
     * @return this builder
     */
    public UslpTransferFrameBuilder setSecurity(byte[] header, byte[] trailer) {
        this.securityHeader = header.clone();
        this.securityTrailer = trailer.clone();
        return this;
    }

    /**
     * Builds a frame from a complete wire TFDF and caller-supplied security fields.
     *
     * @param wireDataField complete TFDF bytes, including its on-wire header
     * @return the assembled frame
     */
    public UslpTransferFrame buildWithWireDataField(byte[] wireDataField) {
        return buildOrdinary(wireDataField.clone(), false);
    }

    /**
     * @param rule TFDZ construction rule
     * @param protocolIdentifier five-bit UPID
     * @param pointer unsigned pointer for a fixed-length rule, or -1 for a variable-length rule
     * @param dataZone complete TFDZ contents, including any idle fill
     * @return this builder
     */
    public UslpTransferFrameBuilder setDataZone(ConstructionRule rule, int protocolIdentifier, int pointer, byte[] dataZone) {
        Objects.requireNonNull(rule, "rule");
        if (protocolIdentifier < 0 || protocolIdentifier > 31) {
            throw new IllegalArgumentException("USLP protocol identifier must fit in five bits");
        }
        if (rule.hasPointer() ? pointer < 0 || pointer > 0xFFFF : pointer != -1) {
            throw new IllegalArgumentException("Pointer presence or value does not match construction rule");
        }
        if (dataZone.length == 0 || dataZone.length > UslpTransferFrame.MAX_FRAME_LENGTH) {
            throw new IllegalArgumentException("Invalid USLP data zone length");
        }
        this.rule = rule;
        this.protocolIdentifier = protocolIdentifier;
        this.pointer = pointer;
        this.dataZone = dataZone.clone();
        return this;
    }

    /**
     * Builds an Annex D frame with the configured address and one complete MAP Access SDU.
     * Its expedited QoS is implicit and it carries no Insert Zone, OCF, counter or FECF.
     *
     * @param dataZone the complete Access SDU, sized to fill the managed truncated frame
     * @return the truncated frame
     * @throws IllegalArgumentException if truncation is disabled or the SDU has the wrong length
     * @throws IllegalStateException if the sending SDLS association is missing or inconsistent with the format
     */
    public UslpTransferFrame buildTruncated(byte[] dataZone) {
        int length = configuration.getTruncatedFrameLength();
        int securityHeaderLength = configuration.getSecurityHeaderLength(true);
        int securityTrailerLength = configuration.getSecurityTrailerLength(true);
        if (length == 0 || dataZone.length != length - 5 - securityHeaderLength - securityTrailerLength) {
            throw new IllegalArgumentException("SDU size disagrees with managed USLP truncated length");
        }
        if (vcId == 63) {
            throw new IllegalArgumentException("The USLP idle VC cannot use truncated frames");
        }
        ByteBuffer tfdf = ByteBuffer.allocate(1 + dataZone.length);
        tfdf.put((byte) ((ConstructionRule.UNSEGMENTED.getCode() << 5) | UslpTransferFrame.ACCESS_UPID)).put(dataZone);
        return buildTruncatedWithWireDataField(tfdf.array());
    }

    /**
     * Builds a truncated frame from a complete, caller-supplied wire TFDF.
     *
     * @param wireDataField complete truncated TFDF
     * @return the assembled truncated frame
     */
    public UslpTransferFrame buildTruncatedWithWireDataField(byte[] wireDataField) {
        int length = configuration.getTruncatedFrameLength();
        int header = configuration.getSecurityHeaderLength(true);
        int trailer = configuration.getSecurityTrailerLength(true);
        if (vcId == 63 || length == 0 || wireDataField.length != length - 4 - header - trailer) {
            throw new IllegalArgumentException("Invalid USLP truncated frame size or address");
        }
        ByteBuffer output = ByteBuffer.allocate(length);
        output.putInt(address() | 1);
        putSecurityField(output, header, securityHeader);
        output.put(wireDataField);
        putSecurityField(output, trailer, securityTrailer);
        return finish(output.array(), false);
    }

    /**
     * Builds a USLP Type-BC Unlock command using the address and managed fields of this builder.
     *
     * @return the COP-1 control frame
     */
    public UslpTransferFrame buildCop1Unlock() {
        return buildCop1Command(new byte[]{0});
    }

    /**
     * Builds a USLP Type-BC Set V(R) command using the address and managed fields of this builder.
     *
     * @param sequence next expected sequence number, from 0 to 255
     * @return the COP-1 control frame
     */
    public UslpTransferFrame buildCop1SetVr(int sequence) {
        if (sequence < 0 || sequence > 255) {
            throw new IllegalArgumentException("COP-1 V(R) must fit one octet");
        }
        return buildCop1Command(new byte[]{(byte) 0x82, 0, (byte) sequence});
    }

    private UslpTransferFrame buildCop1Command(byte[] command) {
        if (!configuration.isCop1Enabled() || vcId == 63) {
            throw new IllegalStateException("COP-1 commands require a managed USLP user VC");
        }
        setSequence(true, true, configuration.getFrameCountLength(true) == 0 ? -1 : 0);
        if (configuration.isFixedLength()) {
            int zoneLength = configuration.getFrameLengthLimit() - overhead();
            return setDataZone(ConstructionRule.ACCESS_START, UslpTransferFrame.COP1_CONTROL_UPID,
                    command.length - 1, Arrays.copyOf(command, zoneLength)).build();
        }
        return setDataZone(ConstructionRule.UNSEGMENTED, UslpTransferFrame.COP1_CONTROL_UPID, -1, command).build();
    }

    /**
     * Completes an externally formatted Master Channel Frame Service SDU.
     * The submitted frame's own OCF is preserved.
     *
     * @param frameData the formatted frame with managed fields reserved
     * @param profile the managed wire configuration
     * @param insertZone Insert Service bytes, empty when absent
     * @return the completed frame
     */
    public static UslpTransferFrame completeMasterChannelFrame(byte[] frameData, UslpFrameConfiguration profile,
                                                              byte[] insertZone) {
        return completeSubmittedFrame(frameData, profile, insertZone, null);
    }

    /**
     * Completes an externally formatted Virtual Channel Frame Service SDU.
     * Fixed-length submissions reserve any required OCF in the frame. An optional
     * OCF can be appended to a variable-length submission if it fits.
     *
     * @param frameData the formatted frame with managed fields reserved
     * @param profile the managed wire configuration
     * @param insertZone Insert Service bytes, empty when absent
     * @param ocf OCF Service bytes to insert, or null to retain the submitted OCF
     * @return the completed frame
     */
    public static UslpTransferFrame completeVirtualChannelFrame(byte[] frameData, UslpFrameConfiguration profile,
                                                               byte[] insertZone, byte[] ocf) {
        return completeSubmittedFrame(frameData, profile, insertZone, ocf);
    }

    private static UslpTransferFrame completeSubmittedFrame(byte[] frameData, UslpFrameConfiguration profile,
                                                            byte[] insertZone, byte[] ocf) {
        UslpTransferFrame submitted = new UslpTransferFrame(frameData, profile);
        int insertLength = submitted.getInsertZoneLength();
        if (insertZone.length != insertLength
                || (ocf != null && (ocf.length != 4 || profile.getOcfPolicy() == UslpFrameConfiguration.OcfPolicy.FORBIDDEN
                || submitted.isTruncated()))) {
            throw new IllegalArgumentException("USLP frame service fields disagree with the managed format");
        }
        boolean appendOcf = ocf != null && !submitted.isOcfPresent();
        int length = frameData.length + (appendOcf ? 4 : 0);
        if (length > profile.getFrameLengthLimit()) {
            throw new IllegalArgumentException("USLP frame service output exceeds the managed length");
        }
        byte[] completed = Arrays.copyOf(frameData, length);
        int securityHeaderLength = submitted.getSecurityHeaderLength();
        int insertStart = submitted.getDataFieldStart() - securityHeaderLength - insertZone.length;
        System.arraycopy(insertZone, 0, completed, insertStart, insertZone.length);
        if (appendOcf) {
            completed[4] = (byte) ((length - 1) >>> 8);
            completed[5] = (byte) (length - 1);
            completed[6] |= 8;
        }
        if (ocf != null) {
            System.arraycopy(ocf, 0, completed, length - 4 - (submitted.isFecfPresent() ? 2 : 0), 4);
        }
        if (submitted.isFecfPresent()) {
            short crc = Crc16Algorithm.getCrc16(completed, 0, length - 2);
            completed[length - 2] = (byte) (crc >>> 8);
            completed[length - 1] = (byte) crc;
        }
        return new UslpTransferFrame(completed, profile);
    }

    private int address() {
        return (UslpTransferFrame.VERSION << 28) | (spacecraftId << 12)
                | (destination ? 0x800 : 0) | (vcId << 5) | (mapId << 1);
    }

    private int overhead() {
        return wireOverhead() + (configuration.isFixedLength() ? 3 : 1);
    }

    private int wireOverhead() {
        return 7 + configuration.getFrameCountLength(expedited) + configuration.getInsertZoneLength()
                + (ocf != null || configuration.getOcfPolicy() == UslpFrameConfiguration.OcfPolicy.REQUIRED ? 4 : 0)
                + (configuration.isFecfPresent() ? 2 : 0)
                + (protocolControlCommand ? 0 : configuration.getSecurityHeaderLength(false) + configuration.getSecurityTrailerLength(false));
    }

    /** @return data-zone capacity remaining after the supplied contents */
    @Override
    public int getFreeUserDataLength() {
        return Math.max(0, configuration.getFrameLengthLimit() - overhead() - dataZone.length);
    }

    /**
     * @return the assembled USLP frame
     * @throws IllegalStateException if mandatory fields or the required sending SDLS association are missing
     * @throws IllegalArgumentException if the assembled frame conflicts with its managed settings
     */
    @Override
    public UslpTransferFrame build() {
        if (rule == null) {
            throw new IllegalStateException("USLP builder is missing a construction rule");
        }
        if (rule.hasPointer() != configuration.isFixedLength()) {
            throw new IllegalArgumentException("Construction rule disagrees with frame type");
        }
        if (rule.hasPointer() && pointer != UslpTransferFrame.NO_BOUNDARY && pointer >= dataZone.length) {
            throw new IllegalArgumentException("TFDF pointer is outside the data zone");
        }
        ByteBuffer tfdf = ByteBuffer.allocate((rule.hasPointer() ? 3 : 1) + dataZone.length);
        tfdf.put((byte) ((rule.getCode() << 5) | protocolIdentifier));
        if (rule.hasPointer()) {
            tfdf.putShort((short) pointer);
        }
        tfdf.put(dataZone);
        return buildOrdinary(tfdf.array(), true);
    }

    private UslpTransferFrame buildOrdinary(byte[] tfdf, boolean allowProcessor) {
        int countLength = configuration.getFrameCountLength(expedited);
        if ((countLength != 0 && frameCount < 0) || insertZone.length != configuration.getInsertZoneLength()
                || (ocf == null && configuration.getOcfPolicy() == UslpFrameConfiguration.OcfPolicy.REQUIRED)) {
            throw new IllegalStateException("USLP builder is missing required fields");
        }
        if (ocf != null && configuration.getOcfPolicy() == UslpFrameConfiguration.OcfPolicy.FORBIDDEN) {
            throw new IllegalArgumentException("OCF presence disagrees with managed policy");
        }
        int frameLength = wireOverhead() + tfdf.length;
        if (frameLength > configuration.getFrameLengthLimit()
                || (configuration.isFixedLength() && frameLength != configuration.getFrameLengthLimit())) {
            throw new IllegalArgumentException("Frame size disagrees with managed length");
        }
        if (!allowProcessor && security != null) {
            throw new IllegalStateException("Wire TFDF assembly requires caller-supplied security fields");
        }

        ByteBuffer output = ByteBuffer.allocate(frameLength);
        // The least significant bit of the address is zero for an ordinary primary header.
        output.putInt(address());
        output.putShort((short) (frameLength - 1));
        output.put((byte) ((expedited ? 0x80 : 0) | (protocolControlCommand ? 0x40 : 0)
                | (ocf == null ? 0 : 0x08) | countLength));
        for (int i = countLength - 1; i >= 0; --i) {
            output.put((byte) (frameCount >>> (i * 8)));
        }
        output.put(insertZone);
        putSecurityField(output, protocolControlCommand ? 0 : configuration.getSecurityHeaderLength(false), securityHeader);
        output.put(tfdf);
        putSecurityField(output, protocolControlCommand ? 0 : configuration.getSecurityTrailerLength(false), securityTrailer);
        if (ocf != null) {
            output.put(ocf);
        }
        return finish(output.array(), configuration.isFecfPresent());
    }

    private void putSecurityField(ByteBuffer output, int length, byte[] field) {
        if (security != null) {
            if (field.length != 0) {
                throw new IllegalStateException("Supply security fields or a processor");
            }
            output.position(output.position() + length);
            return;
        }
        if (field.length != length) {
            throw new IllegalStateException("Security field length disagrees with the managed frame layout");
        }
        output.put(field);
    }

    private UslpTransferFrame finish(byte[] wire, boolean fecfPresent) {
        writeFecf(wire, fecfPresent);
        UslpTransferFrame frame = new UslpTransferFrame(wire, configuration);
        return frame.isSdlsProtected() && security != null ? applySecurity(frame, security) : frame;
    }

    /**
     * Applies the supplied processor to an initialized frame with reserved security fields
     * and recomputes the FECF. The original frame bytes are preserved.
     *
     * @param frame initialized frame with a clear TFDF and final header fields
     * @param processor sending security processor for this frame
     * @return the processed wire frame
     */
    public static UslpTransferFrame applySecurity(UslpTransferFrame frame, UslpSecurityProcessor.Sender processor) {
        if (!frame.isSdlsProtected()) {
            throw new IllegalArgumentException("Frame has no managed security fields");
        }
        byte[] wire = frame.getFrameCopy();
        processor.applySecurity(frame, wire);
        writeFecf(wire, frame.isFecfPresent());
        return frame.withWireImage(wire);
    }

    private static void writeFecf(byte[] wire, boolean fecfPresent) {
        if (fecfPresent) {
            ByteBuffer.wrap(wire).putShort(wire.length - 2, Crc16Algorithm.getCrc16(wire, 0, wire.length - 2));
        }
    }
}
