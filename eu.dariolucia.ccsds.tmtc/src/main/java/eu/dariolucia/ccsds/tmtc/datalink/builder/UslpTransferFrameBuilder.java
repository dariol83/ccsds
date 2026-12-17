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
import eu.dariolucia.ccsds.tmtc.datalink.security.UslpSecurityAssociation;

import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * Builds a USLP transfer frame from a complete, caller-supplied data zone.
 * Fixed-length frames require the caller to supply any idle fill as part of the data zone.
 * When enabled, SDLS protects the TFDF before FECF generation.
 */
public final class UslpTransferFrameBuilder implements ITransferFrameBuilder<UslpTransferFrame> {

    private final UslpFrameConfiguration configuration;
    private final UslpSecurityAssociation.Sender security;
    private int spacecraftId;
    private boolean destination;
    private int vcId;
    private int mapId;
    private boolean expedited;
    private boolean protocolControlCommand;
    private long frameCount = -1;
    private byte[] insertZone = new byte[0];
    private byte[] ocf;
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
    public UslpTransferFrameBuilder(UslpFrameConfiguration configuration, UslpSecurityAssociation.Sender security) {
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
        if (length == 0 || dataZone.length != length - 5 - securityHeaderLength - configuration.getSecurityTrailerLength()) {
            throw new IllegalArgumentException("SDU size disagrees with managed USLP truncated length");
        }
        if (vcId == 63) {
            throw new IllegalArgumentException("The USLP idle VC cannot use truncated frames");
        }
        checkSecurity(true);
        ByteBuffer output = ByteBuffer.allocate(length);
        output.putInt(address() | 1);
        int securityHeaderStart = output.position();
        output.position(securityHeaderStart + securityHeaderLength);
        output.put((byte) ((ConstructionRule.UNSEGMENTED.getCode() << 5) | UslpTransferFrame.ACCESS_UPID));
        output.put(dataZone);
        protectDataField(output, securityHeaderStart, securityHeaderLength);
        return new UslpTransferFrame(output.array(), configuration);
    }

    private int address() {
        return (UslpTransferFrame.VERSION << 28) | (spacecraftId << 12)
                | (destination ? 0x800 : 0) | (vcId << 5) | (mapId << 1);
    }

    private int overhead() {
        return 7 + configuration.getFrameCountLength(expedited) + configuration.getInsertZoneLength()
                + (configuration.isFixedLength() ? 3 : 1)
                + (ocf != null || configuration.getOcfPolicy() == UslpFrameConfiguration.OcfPolicy.REQUIRED ? 4 : 0)
                + (configuration.isFecfPresent() ? 2 : 0)
                + configuration.getSecurityHeaderLength(false) + configuration.getSecurityTrailerLength();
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
        int countLength = configuration.getFrameCountLength(expedited);
        if (rule == null || (countLength != 0 && frameCount < 0)
                || insertZone.length != configuration.getInsertZoneLength()
                || (ocf == null && configuration.getOcfPolicy() == UslpFrameConfiguration.OcfPolicy.REQUIRED)) {
            throw new IllegalStateException("USLP builder is missing required fields");
        }
        if (rule.hasPointer() != configuration.isFixedLength()) {
            throw new IllegalArgumentException("Construction rule disagrees with frame type");
        }
        if (rule.hasPointer() && pointer != UslpTransferFrame.NO_BOUNDARY && pointer >= dataZone.length) {
            throw new IllegalArgumentException("TFDF pointer is outside the data zone");
        }
        if (ocf != null && configuration.getOcfPolicy() == UslpFrameConfiguration.OcfPolicy.FORBIDDEN) {
            throw new IllegalArgumentException("OCF presence disagrees with managed policy");
        }
        checkSecurity(false);
        int frameLength = overhead() + dataZone.length;
        if (frameLength > configuration.getFrameLengthLimit()
                || (configuration.isFixedLength() && frameLength != configuration.getFrameLengthLimit())) {
            throw new IllegalArgumentException("Frame size disagrees with managed length");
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
        int securityHeaderStart = output.position();
        int securityHeaderLength = configuration.getSecurityHeaderLength(false);
        output.position(securityHeaderStart + securityHeaderLength);
        output.put((byte) ((rule.getCode() << 5) | protocolIdentifier));
        if (rule.hasPointer()) {
            output.putShort((short) pointer);
        }
        output.put(dataZone);
        protectDataField(output, securityHeaderStart, securityHeaderLength);
        if (ocf != null) {
            output.put(ocf);
        }
        if (configuration.isFecfPresent()) {
            output.putShort(Crc16Algorithm.getCrc16(output.array(), 0, output.position()));
        }
        return new UslpTransferFrame(output.array(), configuration);
    }

    private void checkSecurity(boolean truncated) {
        if (configuration.isSdlsEnabled() != (security != null)
                || (security != null && security.isTruncated() != truncated)) {
            throw new IllegalStateException("USLP frame requires a sending association matching its managed format");
        }
        if (security != null && (vcId == 63 || (!truncated && protocolControlCommand))) {
            throw new IllegalArgumentException("SDLS applies to USLP user data frames");
        }
    }

    private void protectDataField(ByteBuffer output, int securityHeaderStart, int securityHeaderLength) {
        if (security != null) {
            int dataLength = output.position() - securityHeaderStart - securityHeaderLength;
            security.applySecurity(output.array(), securityHeaderStart, dataLength);
            output.position(output.position() + configuration.getSecurityTrailerLength());
        }
    }
}
