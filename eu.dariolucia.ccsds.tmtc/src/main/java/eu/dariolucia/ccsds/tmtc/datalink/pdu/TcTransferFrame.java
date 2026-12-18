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

/**
 * This class is used to decode and manipulate a TC transfer frame, compliant to CCSDS 232.0-B-3. It includes also support
 * for the security protocol, as defined by the same standard.
 */
public class TcTransferFrame extends AbstractCop1TransferFrame implements TransferFrameLayout<TcTransferFrame> {

    /**
     * Length of the TC Frame header
     */
    public static final int TC_PRIMARY_HEADER_LENGTH = 5;
    /**
     * Maximum length of the TC Frame according to CCSDS
     */
    public static final int MAX_TC_FRAME_LENGTH = 1024;

    /**
     * Decodes TC frames from the channel decoder and removes virtual fill.
     *
     * @param configuration managed frame layout
     * @return the decoding function
     */
    public static IDecodingFunction<TcTransferFrame> decodingFunction(TcFrameConfiguration configuration) {
        return input -> {
            int length = readTcFrameLength(input);
            byte[] frame = length == input.length ? input : Arrays.copyOfRange(input, 0, length);
            return new TcTransferFrame(frame, configuration);
        };
    }

    /**
     * This static method decodes the length of the TC transfer frame. This method is typically used to identify the
     * correct length of the TC frame after decoding from the CLTU, to remove virtual fill bytes.
     *
     * @param data the data (assumed TC frame)
     * @return the length of the TC frame as reported from the TC frame header
     */
    public static int readTcFrameLength(byte[] data) {
        return (ByteBuffer.wrap(data).getInt() & 0x03FF) + 1;
    }

    /**
     * The type of TC frame.
     */
    public enum FrameType {
        /**
         * Sequence-controlled: bypass flag set to 0, control command flag set to 0
         */
        AD,
        /**
         * Reserved for future use: bypass flag set to 0, control command flag set to 1
         */
        RESERVED,
        /**
         * Expedited: bypass flag set to 1, control command flag set to 0
         */
        BD,
        /**
         * Control command (SetVR, Unlock): bypass flag set to 1, control command flag set to 1
         */
        BC
    }

    /**
     * The type of control command.
     */
    public enum ControlCommandType {
        /**
         * COP-1 Unlock directive
         */
        UNLOCK,
        /**
         * COP-1 SetV(R) directive
         */
        SET_VR,
        /**
         * Reserved for future use
         */
        RESERVED
    }

    /**
     * The meaning of the sequence flag in case of TC segment service.
     */
    public enum SequenceFlagType {
        /**
         * Continuation block
         */
        CONTINUE,
        /**
         * First block
         */
        FIRST,
        /**
         * Last block
         */
        LAST,
        /**
         * No segmentation
         */
        NO_SEGMENT
    }

    private final boolean bypassFlag;
    private final boolean controlCommandFlag;
    private final short frameLength;

    private final boolean segmented;
    private byte mapId;
    private SequenceFlagType sequenceFlag;

    // The next attribute is valid only if controlCommandFlag == true and bypassFlag == true
    private ControlCommandType controlCommandType;
    // The next attribute is valid only if frameType == BC and Data Unit is 3 bytes that
    // conform to 4.1.3.3.3
    private short setVrValue;

    // Security header/trailer as per CCSDS 355.0-B-1
    private final int securityHeaderLength;
    private final int securityTrailerLength;

    /**
     * Decodes one complete transfer frame. Use the decoding function for a CLTU data unit with virtual fill.
     *
     * @param frame complete frame bytes
     * @param configuration managed frame layout
     */
    public TcTransferFrame(byte[] frame, TcFrameConfiguration configuration) {
        super(frame, configuration.isFecfPresent());

        ByteBuffer in = ByteBuffer.wrap(frame);
        // First 2 octets
        short twoOctets = in.getShort();

        short tfvn = (short) ((twoOctets & (short) 0xC000) >> 14);
        // 4.1.2.2.2
        if (tfvn != 0) {
            throw new IllegalArgumentException("Transfer Frame Version Number: expected 0, actual " + tfvn);
        }

        transferFrameVersionNumber = tfvn;
        bypassFlag = (twoOctets & (short) 0x2000) != 0;
        controlCommandFlag = (twoOctets & (short) 0x1000) != 0;
        spacecraftId = twoOctets & (short) 0x03FF;

        // Next 2 octets
        twoOctets = in.getShort();

        virtualChannelId = (short) ((twoOctets & 0xFC00) >>> 10);

        // At this stage, you know if the TC frame has segmentation active (only if not BC)
        this.segmented = getFrameType() != FrameType.BC && configuration.isSegmented(virtualChannelId);

        // 4.1.2.7.2
        frameLength = (short) ((twoOctets & (short) 0x03FF) + 1);

        // 4.1.2.7.3
        if(frameLength != frame.length) {
            throw new IllegalArgumentException("Wrong Frame Length: expected " + frame.length + ", actual " + frameLength);
        }

        // Last octet
        virtualChannelFrameCount = Byte.toUnsignedInt(in.get());

        int securityHeaderLength = configuration.getSecurityHeaderLength();
        int securityTrailerLength = configuration.getSecurityTrailerLength();
        // If security is present, then the Transfer Frame Data Field is located as specified by CCSDS 232.0-B-3, 6.3.1.
        if(getFrameType() == FrameType.BC) {
            dataFieldStart = TC_PRIMARY_HEADER_LENGTH;
            dataFieldLength = frameLength - dataFieldStart - (fecfPresent ? 2 : 0);
            this.securityHeaderLength = 0;
            this.securityTrailerLength = 0;
        } else if(securityHeaderLength > 0) {
            dataFieldStart = TC_PRIMARY_HEADER_LENGTH + (this.segmented ? 1 : 0) + securityHeaderLength;
            dataFieldLength = frameLength - dataFieldStart - securityTrailerLength - (fecfPresent ? 2 : 0);
            this.securityHeaderLength = securityHeaderLength;
            this.securityTrailerLength = securityTrailerLength;
        } else {
            dataFieldStart = TC_PRIMARY_HEADER_LENGTH + (this.segmented ? 1 : 0);
            dataFieldLength = frameLength - dataFieldStart - (fecfPresent ? 2 : 0);
            this.securityHeaderLength = 0;
            this.securityTrailerLength = 0;
        }

        // 4.1.3.3
        if(getFrameType() == FrameType.BC) {
            controlCommandType = ControlCommandType.valueOf(decodeCop1Command(frame, dataFieldStart, dataFieldLength).name());
            if (controlCommandType == ControlCommandType.SET_VR) {
                setVrValue = (short) Byte.toUnsignedInt(frame[dataFieldStart + 2]);
            }
        }

        if(this.segmented && getFrameType() != FrameType.BC) {
            // If security is present, the segment header is before the security header, i.e. immediately following the TC primary header
            // as per CCSDS 232.0-B-3, 6.3.1. This is in all cases, so we do not use the dataFieldStart here.
            byte segHeader = frame[TC_PRIMARY_HEADER_LENGTH];
            this.mapId = (byte) (segHeader & 0x3F);
            this.sequenceFlag = SequenceFlagType.values()[((segHeader & 0xC0) >> 6)];
        }

        // FECF
        if(fecfPresent) {
            valid = checkValidity();
        } else {
            // With no FECF it is assumed that the frame is valid
            valid = true;
        }
    }

    private boolean checkValidity() {
        // As this method is called by the check() method, the fecfPresent check is already done
        short crc16 = Crc16Algorithm.getCrc16(this.frame, 0,  this.frame.length - 2);
        short crcFromFrame = getFecf();
        return crc16 == crcFromFrame;
    }

    /**
     * This method returns the type of the TC frame by checking the value of the bypass flag and the control
     * command flag.
     *
     * @return the type of the TC frame, as per {@link TcTransferFrame.FrameType}
     */
    public FrameType getFrameType() {
        if(bypassFlag) {
            return controlCommandFlag ? FrameType.BC : FrameType.BD;
        } else {
            return controlCommandFlag ? FrameType.RESERVED : FrameType.AD;
        }
    }

    /**
     * This method returns whether the frame is an idle frame. TC frames are never idle, so this method always
     * returns false.
     *
     * @return false
     */
    @Override
    public boolean isIdleFrame() {
        return false;
    }

    /**
     * This method returns the value of the bypass flag.
     *
     * @return true if the bypass flag is set (1), false otherwise
     */
    public boolean isBypassFlag() {
        return bypassFlag;
    }

    /**
     * This method returns the value of the control command flag.
     *
     * @return true if the bypass flag is set (1), false otherwise
     */
    public boolean isControlCommandFlag() {
        return controlCommandFlag;
    }

    /**
     * This method returns the type of control command. The return value is valid only if controlCommandFlag == true and bypassFlag == true.
     *
     * @return the type of control command, or null if the TC frame does not contain a control command
     */
    public ControlCommandType getControlCommandType() {
        return controlCommandType;
    }

    /**
     * This method returns the SetV(R) value. The return value is meaningful only if the control command is of type
     * SET_VR.
     *
     * @return the SetV(R) value
     */
    @Override
    public short getSetVrValue() {
        return setVrValue;
    }

    @Override
    public Cop1FrameType getCop1FrameType() {
        return Cop1FrameType.valueOf(getFrameType().name());
    }

    @Override
    public Cop1ControlCommand getCop1ControlCommand() {
        return controlCommandType == null ? Cop1ControlCommand.RESERVED : Cop1ControlCommand.valueOf(controlCommandType.name());
    }

    /**
     * This method returns the value of the MAP ID. The return value is meaningful only if the TC frame contains
     * TC segments (isSegmented returns true).
     *
     * @return the value of the MAP ID
     */
    public byte getMapId() {
        return mapId;
    }

    /**
     * This method returns the value of the sequence flag. The return value is meaningful only if the TC frame contains
     * TC segments (isSegmented returns true).
     *
     * @return the value of the sequence flag
     */
    public SequenceFlagType getSequenceFlag() {
        return sequenceFlag;
    }

    /**
     * This method reports whether the TC frame contains TC segments or not.
     *
     * @return true if the TC frame contains TC segments, false otherwise
     */
    public boolean isSegmented() {
        return segmented;
    }

    /**
     * This method returns whether security information (header, trailer or both) have been used.
     *
     * @return true if security blocks are part of the TC frame
     */
    public boolean isSecurityUsed() {
        return this.securityHeaderLength != 0 || this.securityTrailerLength != 0;
    }

    /**
     * This method returns the length of the security header field in bytes.
     *
     * @return the length of the security header field in bytes
     */
    public int getSecurityHeaderLength() {
        return securityHeaderLength;
    }

    /**
     * This method returns the length of the security trailer field in bytes.
     *
     * @return the length of the security trailer field in bytes
     */
    public int getSecurityTrailerLength() {
        return securityTrailerLength;
    }

    /**
     * This method returns a copy of the security header field.
     *
     * @return a copy of the security header field
     */
    public byte[] getSecurityHeaderCopy() {
        return Arrays.copyOfRange(frame, TC_PRIMARY_HEADER_LENGTH + (segmented ? 1 : 0), TC_PRIMARY_HEADER_LENGTH + (segmented ? 1 : 0) + securityHeaderLength);
    }

    /**
     * This method returns a copy of the security trailer field.
     *
     * @return a copy of the security trailer field
     */
    public byte[] getSecurityTrailerCopy() {
        return Arrays.copyOfRange(frame, frame.length - (fecfPresent ? 2 : 0) - securityTrailerLength, frame.length - (fecfPresent ? 2 : 0));
    }

    @Override
    public String toString() {
        return "TcTransferFrame{" +
                "bypassFlag=" + bypassFlag +
                ", controlCommandFlag=" + controlCommandFlag +
                ", frameLength=" + frameLength +
                ", segmented=" + segmented +
                ", mapId=" + mapId +
                ", sequenceFlag=" + sequenceFlag +
                ", controlCommandType=" + controlCommandType +
                ", setVrValue=" + setVrValue +
                ", securityHeaderLength=" + securityHeaderLength +
                ", securityTrailerLength=" + securityTrailerLength +
                ", fecfPresent=" + fecfPresent +
                ", ocfPresent=" + ocfPresent +
                ", transferFrameVersionNumber=" + transferFrameVersionNumber +
                ", spacecraftId=" + spacecraftId +
                ", virtualChannelId=" + virtualChannelId +
                ", virtualChannelFrameCount=" + virtualChannelFrameCount +
                ", valid=" + valid +
                '}';
    }

    @Override
    public TcTransferFrame withWireImage(byte[] wire) {
        TcTransferFrame result = new TcTransferFrame(wire, new TcFrameConfiguration(vc -> segmented, fecfPresent, securityHeaderLength, securityTrailerLength));
        getAnnotationKeys().forEach(key -> result.setAnnotationValue(key, getAnnotationValue(key)));
        return result;
    }

}
