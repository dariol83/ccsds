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

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.OptionalInt;

/**
 * Unified Space Data Link Protocol transfer frame (CCSDS 732.1-B-3, section 4 and Annex D).
 * The Transfer Frame Data Field (TFDF) includes its header and the Transfer Frame Data Zone (TFDZ).
 * Malformed frames are rejected, while an FECF mismatch is reported through {@link #isValid()}.
 */
public final class UslpTransferFrame extends AbstractTransferFrame {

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

    private static final int ADDRESS_LENGTH = 4;
    private static final int BASE_HEADER_LENGTH = 7;
    private static final int IDLE_VCID = 63;
    private static final int IDLE_UPID = 31;
    private static final int UNSEGMENTED_HEADER = 0xE0;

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
        super(frame, !isTruncatedHeader(frame) && configuration.isFecfPresent());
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

        if (truncated) {
            require(configuration.getTruncatedFrameLength() == frame.length && !isIdleFrame(),
                    "Truncated frame disagrees with managed length or uses the idle VC");
            require(Byte.toUnsignedInt(frame[ADDRESS_LENGTH]) == (UNSEGMENTED_HEADER | ACCESS_UPID),
                    "Invalid truncated USLP TFDF header");
            expedited = true;
            protocolControlCommand = false;
            countLength = 0;
            virtualChannelFrameCount = -1;
            ocfStart = -1;
            insertZoneStart = ADDRESS_LENGTH;
            dataFieldStart = ADDRESS_LENGTH;
            dataFieldLength = frame.length - ADDRESS_LENGTH;
            constructionRule = ConstructionRule.UNSEGMENTED;
            protocolIdentifier = ACCESS_UPID;
            pointer = OptionalInt.empty();
            dataZoneStart = ADDRESS_LENGTH + 1;
            valid = true;
            return;
        }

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
        require(countLength == configuration.getFrameCountLength(expedited), "Counter width disagrees with managed length");

        // Resolve all field boundaries before reading the counter, TFDF header or pointer.
        int dataFieldEnd = frame.length - (fecfPresent ? 2 : 0) - (ocfPresent ? 4 : 0);
        ocfStart = ocfPresent ? dataFieldEnd : -1;
        insertZoneStart = BASE_HEADER_LENGTH + countLength;
        dataFieldStart = insertZoneStart + configuration.getInsertZoneLength();
        dataFieldLength = dataFieldEnd - dataFieldStart;
        require(dataFieldLength >= 2, "Missing TFDF header or data zone");

        virtualChannelFrameCount = -1;
        if (countLength != 0) {
            virtualChannelFrameCount = 0;
            for (int i = 0; i < countLength; ++i) {
                virtualChannelFrameCount = (virtualChannelFrameCount << 8) | Byte.toUnsignedInt(input.get());
            }
        }

        int tfdfHeader = Byte.toUnsignedInt(frame[dataFieldStart]);
        constructionRule = ConstructionRule.BY_CODE[tfdfHeader >>> 5];
        protocolIdentifier = tfdfHeader & 0x1F;
        require(constructionRule.hasPointer() == configuration.isFixedLength(), "Construction rule disagrees with frame type");
        dataZoneStart = dataFieldStart + (constructionRule.hasPointer() ? 3 : 1);
        require(dataZoneStart < dataFieldEnd, "Missing TFDF pointer or data zone");
        if (constructionRule.hasPointer()) {
            int value = Short.toUnsignedInt(input.getShort(dataFieldStart + 1));
            require(value == NO_BOUNDARY || value < getDataZoneLength(), "TFDF pointer is outside the data zone");
            pointer = OptionalInt.of(value);
        } else {
            pointer = OptionalInt.empty();
        }
        if (isIdleFrame()) {
            require(mapId == 0 && constructionRule == ConstructionRule.ACCESS_START
                    && protocolIdentifier == IDLE_UPID && pointer.orElse(-1) == getDataZoneLength() - 1,
                    "Invalid Only Idle Data frame header");
        }
        valid = !fecfPresent || Crc16Algorithm.getCrc16(frame, 0, frame.length - 2) == getFecf();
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

    /** @return the TFDF construction rule */
    public ConstructionRule getConstructionRule() { return constructionRule; }

    /** @return the five-bit USLP Protocol Identifier */
    public int getProtocolIdentifier() { return protocolIdentifier; }

    /** @return the unsigned first-header or last-valid-octet pointer, empty for variable-length rules */
    public OptionalInt getPointer() { return pointer; }

    /** @return a copy of the Insert Zone, empty when absent */
    public byte[] getInsertZoneCopy() { return Arrays.copyOfRange(frame, insertZoneStart, dataFieldStart); }

    /** @return the zero-based start of the TFDZ within the frame */
    public int getDataZoneStart() { return dataZoneStart; }

    /** @return the TFDZ length in octets */
    public int getDataZoneLength() { return dataFieldStart + dataFieldLength - dataZoneStart; }

    /** @return a copy of the TFDZ, including any transmitted idle fill */
    public byte[] getDataZoneCopy() { return Arrays.copyOfRange(frame, dataZoneStart, dataZoneStart + getDataZoneLength()); }

    /** @return whether this frame uses the reserved Only Idle Data VC */
    @Override
    public boolean isIdleFrame() { return virtualChannelId == IDLE_VCID; }
}
