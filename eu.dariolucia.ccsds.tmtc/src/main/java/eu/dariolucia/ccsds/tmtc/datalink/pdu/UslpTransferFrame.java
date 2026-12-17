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


package eu.dariolucia.ccsds.tmtc.datalink.pdu;

import eu.dariolucia.ccsds.tmtc.algorithm.Crc16Algorithm;
import eu.dariolucia.ccsds.tmtc.coding.IDecodingFunction;
import eu.dariolucia.ccsds.tmtc.datalink.security.UslpSecurityAssociation;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.OptionalInt;

/**
 * Unified Space Data Link Protocol transfer frame (CCSDS 732.1-B-3, section 4 and Annex D).
 * The Transfer Frame Data Field (TFDF) includes its header and the Transfer Frame Data Zone (TFDZ).
 * Malformed frames are rejected, while an FECF mismatch is reported through {@link #isValid()}.
 * For SDLS frames, TFDF validation and access require {@link #processSecurity(UslpSecurityAssociation.Receiver)}.
 */
public final class UslpTransferFrame extends AbstractCop1TransferFrame {

    /** USLP four-bit transfer frame version number. */
    public static final int VERSION = 0xC;
    /** Maximum ordinary frame length in octets. */
    public static final int MAX_FRAME_LENGTH = 65536;
    /** Pointer value indicating that no applicable boundary is present. */
    public static final int NO_BOUNDARY = 0xFFFF;

    /** TFDF construction rules in wire-code order (CCSDS 732.1-B-3, table 4-3). */
    public enum ConstructionRule {
        /** Packed CCSDS packets, with First Header Pointer. */ PACKETS,
        /** Start of an access SDU, with Last Valid Octet Pointer. */ ACCESS_START,
        /** Continuation of an access SDU, with Last Valid Octet Pointer. */ ACCESS_CONTINUATION,
        /** Continuous octet stream. */ OCTET_STREAM,
        /** First segment. */ START_SEGMENT,
        /** Intermediate segment. */ CONTINUING_SEGMENT,
        /** Last segment. */ LAST_SEGMENT,
        /** Complete, unsegmented contents. */ UNSEGMENTED;

        private static final ConstructionRule[] BY_CODE = values();

        /** @return whether the rule carries a two-octet pointer */
        public boolean hasPointer() {
            return ordinal() <= ACCESS_CONTINUATION.ordinal();
        }

        /** @return the three-bit wire value */
        public int getCode() {
            return ordinal();
        }
    }

    /** UPID for user-defined MAP Octet Stream data. */
    public static final int OCTET_STREAM_UPID = 4;
    /** UPID for Mission-specific Information-1 MAP or VC Access SDUs. */
    public static final int ACCESS_UPID = 5;

    /** SANA UPID for COP-1 control commands. */
    public static final int COP1_CONTROL_UPID = 1;

    private static final int ADDRESS_LENGTH = 4;
    private static final int BASE_HEADER_LENGTH = 7;
    private static final int IDLE_VCID = 63;
    private static final int IDLE_UPID = 31;
    private static final int UNSEGMENTED_HEADER = 0xE0;

    private final UslpFrameConfiguration configuration;
    private final int securityHeaderStart;
    private final byte[] plaintextDataField;
    private final boolean truncated;
    private final boolean destination;
    private final boolean expedited;
    private final boolean protocolControlCommand;
    private final int mapId;
    private final int countLength;
    private final int insertZoneStart;
    private final ConstructionRule constructionRule;
    private final int protocolIdentifier;
    private final OptionalInt pointer;
    private final int dataZoneStart;

    /**
     * Decodes a USLP frame according to the managed VC configuration. As with other TMTC frames, the caller retains ownership
     * of the input array and must keep it unchanged.
     *
     * @param frame exactly one transfer frame
     * @param configuration managed wire parameters for its VC
     * @throws IllegalArgumentException if the header, lengths or managed fields are inconsistent
     */
    public UslpTransferFrame(byte[] frame, UslpFrameConfiguration configuration) {
        this(frame, configuration, null);
    }

    private UslpTransferFrame(byte[] frame, UslpFrameConfiguration configuration, byte[] plaintextDataField) {
        super(frame, !isTruncatedHeader(frame) && configuration.isFecfPresent());
        this.configuration = configuration;
        this.plaintextDataField = plaintextDataField;
        require(frame.length >= ADDRESS_LENGTH, "Missing USLP address");
        ByteBuffer input = ByteBuffer.wrap(frame);
        int address = input.getInt();
        transferFrameVersionNumber = (short) (address >>> 28);
        require(transferFrameVersionNumber == VERSION, "Unexpected transfer frame version");
        truncated = (address & 1) != 0;
        spacecraftId = (address >>> 12) & 0xFFFF;
        destination = (address & 0x800) != 0;
        virtualChannelId = (short) ((address >>> 5) & 0x3F);
        mapId = (address >>> 1) & 0xF;

        virtualChannelFrameCount = -1;
        if (truncated) {
            require(configuration.getTruncatedFrameLength() == frame.length && !isIdleFrame(),
                    "Truncated frame disagrees with managed length or uses the idle VC");
            expedited = true;
            protocolControlCommand = false;
            countLength = 0;
            insertZoneStart = ADDRESS_LENGTH;
        } else {
            require(frame.length >= BASE_HEADER_LENGTH && frame.length <= configuration.getFrameLengthLimit()
                            && (!configuration.isFixedLength() || frame.length == configuration.getFrameLengthLimit()),
                    "Frame size disagrees with managed length");
            require(Short.toUnsignedInt(input.getShort()) + 1 == frame.length, "Encoded frame length disagrees with input");
            int flags = Byte.toUnsignedInt(input.get());
            expedited = (flags & 0x80) != 0;
            protocolControlCommand = (flags & 0x40) != 0;
            require((flags & 0x30) == 0, "Reserved header bits must be zero");
            require(expedited || !protocolControlCommand, "Reserved bypass/control combination");

            ocfPresent = (flags & 0x08) != 0;
            UslpFrameConfiguration.OcfPolicy ocfPolicy = configuration.getOcfPolicy();
            require(ocfPolicy == UslpFrameConfiguration.OcfPolicy.OPTIONAL
                            || ocfPresent == (ocfPolicy == UslpFrameConfiguration.OcfPolicy.REQUIRED),
                    "OCF presence disagrees with managed policy");
            countLength = flags & 7;
            require(countLength == configuration.getFrameCountLength(expedited),
                    "Counter width disagrees with managed length");
            insertZoneStart = BASE_HEADER_LENGTH + countLength;
        }

        // Resolve the wire boundaries before interpreting the counter or the TFDF.
        int trailerEnd = frame.length - (fecfPresent ? 2 : 0) - (ocfPresent ? 4 : 0);
        ocfStart = ocfPresent ? trailerEnd : -1;
        securityHeaderStart = insertZoneStart + (truncated ? 0 : configuration.getInsertZoneLength());
        dataFieldStart = securityHeaderStart + (isSdlsProtected() ? configuration.getSecurityHeaderLength(truncated) : 0);
        dataFieldLength = trailerEnd - (isSdlsProtected() ? configuration.getSecurityTrailerLength() : 0) - dataFieldStart;
        require(dataFieldLength >= (configuration.isFixedLength() ? 4 : 2), "Missing TFDF header, pointer or data zone");
        if (countLength != 0) {
            virtualChannelFrameCount = 0;
            for (int i = 0; i < countLength; ++i) {
                virtualChannelFrameCount = (virtualChannelFrameCount << 8) | Byte.toUnsignedInt(input.get());
            }
        }
        valid = !fecfPresent || Crc16Algorithm.getCrc16(frame, 0, frame.length - 2) == getFecf();

        if (isSdlsProtected()) {
            require(!isIdleFrame() && !protocolControlCommand, "SDLS applies to USLP user data frames");
            if (plaintextDataField == null) {
                constructionRule = null;
                protocolIdentifier = -1;
                pointer = OptionalInt.empty();
                dataZoneStart = -1;
                return;
            }
        }

        byte[] tfdf = plaintextDataField == null ? frame : plaintextDataField;
        int offset = plaintextDataField == null ? dataFieldStart : 0;
        int tfdfHeader = Byte.toUnsignedInt(tfdf[offset]);
        constructionRule = ConstructionRule.BY_CODE[tfdfHeader >>> 5];
        protocolIdentifier = tfdfHeader & 0x1F;
        require(!truncated || tfdfHeader == (UNSEGMENTED_HEADER | ACCESS_UPID), "Invalid truncated USLP TFDF header");
        require(constructionRule.hasPointer() == configuration.isFixedLength(), "Construction rule disagrees with frame type");
        dataZoneStart = dataFieldStart + (constructionRule.hasPointer() ? 3 : 1);
        int dataZoneLength = dataFieldLength - (dataZoneStart - dataFieldStart);
        if (constructionRule.hasPointer()) {
            int value = Short.toUnsignedInt(ByteBuffer.wrap(tfdf).getShort(offset + 1));
            require(value == NO_BOUNDARY || value < dataZoneLength, "TFDF pointer is outside the data zone");
            pointer = OptionalInt.of(value);
        } else {
            pointer = OptionalInt.empty();
        }
        if (isIdleFrame()) {
            require(mapId == 0 && constructionRule == ConstructionRule.ACCESS_START
                            && protocolIdentifier == IDLE_UPID && pointer.orElse(-1) == dataZoneLength - 1,
                    "Invalid Only Idle Data frame header");
        }
    }

    /** @return whether the wire frame carries SDLS security fields */
    public boolean isSdlsProtected() {
        return configuration.isSdlsEnabled() && !(configuration.isCop1Enabled() && protocolControlCommand);
    }

    /** @return whether the frame was decoded using a COP-1 VC configuration */
    public boolean isCop1Enabled() { return configuration.isCop1Enabled(); }

    @Override
    public Cop1FrameType getCop1FrameType() {
        if (isIdleFrame()) {
            return Cop1FrameType.RESERVED;
        }
        if (isProtocolControlCommand()) {
            return Cop1FrameType.BC;
        }
        return isExpedited() ? Cop1FrameType.BD : Cop1FrameType.AD;
    }

    @Override
    public Cop1ControlCommand getCop1ControlCommand() {
        if (!isCop1Enabled() || !isProtocolControlCommand() || protocolIdentifier != COP1_CONTROL_UPID) {
            return Cop1ControlCommand.RESERVED;
        }
        int commandLength;
        if (constructionRule == ConstructionRule.ACCESS_START && pointer.orElse(NO_BOUNDARY) != NO_BOUNDARY) {
            commandLength = pointer.getAsInt() + 1;
        } else if (constructionRule == ConstructionRule.UNSEGMENTED) {
            commandLength = getDataZoneLength();
        } else {
            return Cop1ControlCommand.RESERVED;
        }
        return decodeCop1Command(frame, dataZoneStart, commandLength);
    }

    @Override
    public short getSetVrValue() {
        if (getCop1ControlCommand() != Cop1ControlCommand.SET_VR) {
            throw new IllegalStateException("USLP frame does not contain a COP-1 Set V(R) command");
        }
        return (short) Byte.toUnsignedInt(frame[dataZoneStart + 2]);
    }

    /**
     * Finalizes a COP-1 frame with the counter assigned when it is released.
     * The SDLS interoperability mask excludes the counter from authentication.
     * The original wire image remains available for the application transfer request.
     *
     * @param count final sequence-controlled or expedited frame count
     * @return the frame with the assigned count and updated FECF
     * @throws IllegalArgumentException if the count cannot be represented in the frame
     * @throws IllegalStateException if the frame has no COP-1 counter field
     */
    public UslpTransferFrame withCop1FrameCount(long count) {
        if (!isCop1Enabled() || countLength == 0) {
            throw new IllegalStateException("USLP frame has no COP-1 counter field");
        }
        if (count < 0 || count >= (1L << (8 * countLength))) {
            throw new IllegalArgumentException("Frame count does not fit configured USLP counter");
        }
        byte[] completed = getFrameCopy();
        for (int i = 0; i < countLength; ++i) {
            completed[BASE_HEADER_LENGTH + i] = (byte) (count >>> (8 * (countLength - 1 - i)));
        }
        if (fecfPresent) {
            ByteBuffer.wrap(completed).putShort(completed.length - 2,
                    Crc16Algorithm.getCrc16(completed, 0, completed.length - 2));
        }
        UslpTransferFrame result = new UslpTransferFrame(completed, configuration, plaintextDataField);
        getAnnotationKeys().forEach(key -> result.setAnnotationValue(key, getAnnotationValue(key)));
        return result;
    }

    /**
     * Verifies an SDLS frame and returns a view with a readable plaintext TFDF.
     * Its frame bytes remain the original wire image, including the ciphertext, tag and FECF.
     *
     * @param association receiving security association selected for this frame's channel
     * @return the authenticated frame view
     * @throws IllegalStateException if the frame is not suitable for SDLS processing
     * @throws IllegalArgumentException if the authenticated TFDF is malformed
     * @throws UslpSecurityAssociation.VerificationException if SDLS verification fails
     */
    public UslpTransferFrame processSecurity(UslpSecurityAssociation.Receiver association)
            throws UslpSecurityAssociation.VerificationException {
        if (!isValid() || !isSdlsProtected() || association.isTruncated() != truncated) {
            throw new IllegalStateException("Frame disagrees with the receiving SDLS association");
        }
        byte[] plaintext = association.processSecurity(frame, securityHeaderStart, dataFieldLength);
        return new UslpTransferFrame(frame, configuration, plaintext);
    }

    /**
     * @param configuration managed wire parameters for the VC
     * @return a frame decoding function suitable for the channel decoder pipeline
     */
    public static IDecodingFunction<UslpTransferFrame> decodingFunction(UslpFrameConfiguration configuration) {
        return frame -> new UslpTransferFrame(frame, configuration);
    }

    private static boolean isTruncatedHeader(byte[] frame) {
        return frame.length >= ADDRESS_LENGTH && (frame[ADDRESS_LENGTH - 1] & 1) != 0;
    }

    /** @return whether this is an Annex D truncated transfer frame */
    public boolean isTruncated() { return truncated; }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }

    /** @return whether the spacecraft ID identifies the destination */
    public boolean isDestination() { return destination; }

    /** @return whether the frame bypasses normal sequence-control acceptance checks */
    public boolean isExpedited() { return expedited; }

    /** @return whether the TFDF carries a protocol control command */
    public boolean isProtocolControlCommand() { return protocolControlCommand; }

    /** @return the Multiplexer Access Point identifier */
    public int getMapId() { return mapId; }

    /** @return the wire counter width in octets, zero if absent */
    public int getFrameCountLength() { return countLength; }

    /** @return the unsigned wire counter, or -1 if absent */
    @Override
    public long getVirtualChannelFrameCount() { return super.getVirtualChannelFrameCount(); }

    private void requireReadableDataField() {
        if (constructionRule == null) {
            throw new IllegalStateException("An SDLS-protected TFDF must be authenticated before reading it");
        }
    }

    /**
     * @return the TFDF construction rule
     * @throws IllegalStateException if the TFDF is still protected
     */
    public ConstructionRule getConstructionRule() {
        requireReadableDataField();
        return constructionRule;
    }

    /**
     * @return the five-bit USLP Protocol Identifier
     * @throws IllegalStateException if the TFDF is still protected
     */
    public int getProtocolIdentifier() {
        requireReadableDataField();
        return protocolIdentifier;
    }

    /**
     * @return the unsigned first-header or last-valid-octet pointer, empty for variable-length rules
     * @throws IllegalStateException if the TFDF is still protected
     */
    public OptionalInt getPointer() {
        requireReadableDataField();
        return pointer;
    }

    /** @return the Insert Zone length in octets, or zero when absent */
    @Override
    public int getInsertZoneLength() { return securityHeaderStart - insertZoneStart; }

    /** @return a copy of the Insert Zone, empty when absent */
    @Override
    public byte[] getInsertZoneCopy() { return Arrays.copyOfRange(frame, insertZoneStart, securityHeaderStart); }

    /**
     * @return the zero-based start of the TFDZ within the frame
     * @throws IllegalStateException if the TFDF is still protected
     */
    public int getDataZoneStart() {
        requireReadableDataField();
        return dataZoneStart;
    }

    /**
     * @return the TFDZ length in octets
     * @throws IllegalStateException if the TFDF is still protected
     */
    public int getDataZoneLength() { return dataFieldStart + dataFieldLength - getDataZoneStart(); }

    /**
     * @return a copy of the plaintext TFDF
     * @throws IllegalStateException if the TFDF is still protected
     */
    @Override
    public byte[] getDataFieldCopy() {
        requireReadableDataField();
        return plaintextDataField == null ? super.getDataFieldCopy() : plaintextDataField.clone();
    }

    /**
     * @return a copy of the plaintext TFDZ, including any transmitted idle fill
     * @throws IllegalStateException if the TFDF is still protected
     */
    public byte[] getDataZoneCopy() {
        requireReadableDataField();
        return plaintextDataField == null
                ? Arrays.copyOfRange(frame, dataZoneStart, dataFieldStart + dataFieldLength)
                : Arrays.copyOfRange(plaintextDataField, dataZoneStart - dataFieldStart, dataFieldLength);
    }

    /** @return whether this frame uses the reserved Only Idle Data VC */
    @Override
    public boolean isIdleFrame() { return virtualChannelId == IDLE_VCID; }
}
