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

import java.util.Objects;

/**
 * Immutable managed wire parameters for a USLP virtual channel on a physical link.
 * Lengths are in octets. Existing constructors select frames without SDLS.
 */
public final class UslpFrameConfiguration {

    /** Managed policy for the four-octet Operational Control Field. */
    public enum OcfPolicy {
        /** OCF must be absent. */ FORBIDDEN,
        /** OCF may vary from frame to frame on a variable-length channel. */ OPTIONAL,
        /** OCF must be present. */ REQUIRED
    }

    private final boolean fixedLength;
    private final int frameLengthLimit;
    private final int insertZoneLength;
    private final boolean fecfPresent;
    private final OcfPolicy ocfPolicy;
    private final int sequenceControlledCountLength;
    private final int expeditedCountLength;
    private final int truncatedFrameLength;
    private final int securityHeaderLength;
    private final int securityTrailerLength;
    private final int truncatedSecurityHeaderLength;
    private final int truncatedSecurityTrailerLength;
    private final boolean cop1;

    /**
     * Configures the frame codec for a single VC's managed settings. The caller selects the
     * applicable configuration when a physical link carries VCs with different settings.
     *
     * @param fixedLength whether the length is exact
     * @param frameLengthLimit exact length for fixed frames, maximum for variable frames
     * @param insertZoneLength configured Insert Zone length, zero when absent
     * @param fecfPresent whether the CRC-16 FECF is present
     * @param ocfPolicy whether an OCF is forbidden, optional, or required
     * @param sequenceControlledCountLength counter length for sequence-controlled frames, from 0 to 7
     * @param expeditedCountLength counter length for expedited frames, from 0 to 7
     * @throws IllegalArgumentException if the settings are inconsistent or outside the wire limits
     */
    public UslpFrameConfiguration(boolean fixedLength, int frameLengthLimit, int insertZoneLength,
                                  boolean fecfPresent, OcfPolicy ocfPolicy,
                                  int sequenceControlledCountLength, int expeditedCountLength) {
        this(fixedLength, frameLengthLimit, insertZoneLength, fecfPresent, ocfPolicy,
                sequenceControlledCountLength, expeditedCountLength, 0);
    }

    /**
     * Configures ordinary frames and optionally enables Annex D truncated frames on the VC.
     *
     * @param fixedLength whether ordinary frames have an exact length
     * @param frameLengthLimit exact or maximum ordinary frame length
     * @param insertZoneLength managed Insert Zone length
     * @param fecfPresent whether ordinary frames carry an FECF
     * @param ocfPolicy managed policy for the OCF in ordinary frames
     * @param sequenceControlledCountLength sequence-controlled counter width, from 0 to 7
     * @param expeditedCountLength expedited counter width, from 0 to 7
     * @param truncatedFrameLength length from 6 to 32, or zero to disable truncated frames
     */
    public UslpFrameConfiguration(boolean fixedLength, int frameLengthLimit, int insertZoneLength,
                                  boolean fecfPresent, OcfPolicy ocfPolicy, int sequenceControlledCountLength,
                                  int expeditedCountLength, int truncatedFrameLength) {
        this(fixedLength, frameLengthLimit, insertZoneLength, fecfPresent, ocfPolicy,
                sequenceControlledCountLength, expeditedCountLength, truncatedFrameLength, 0, 0, 0, 0, false);
    }

    private UslpFrameConfiguration(boolean fixedLength, int frameLengthLimit, int insertZoneLength,
                                   boolean fecfPresent, OcfPolicy ocfPolicy, int sequenceControlledCountLength,
                                   int expeditedCountLength, int truncatedFrameLength, int securityHeaderLength,
                                   int securityTrailerLength, int truncatedSecurityHeaderLength,
                                   int truncatedSecurityTrailerLength, boolean cop1) {
        checkSecurityLengths(securityHeaderLength, securityTrailerLength);
        checkSecurityLengths(truncatedSecurityHeaderLength, truncatedSecurityTrailerLength);
        boolean protectTruncated = truncatedSecurityHeaderLength != 0;
        if (protectTruncated && (truncatedFrameLength == 0 || truncatedSecurityHeaderLength != 6
                || truncatedSecurityTrailerLength != 16)) {
            throw new IllegalArgumentException("Annex D requires a six-octet security header and a sixteen-octet trailer");
        }
        this.securityHeaderLength = securityHeaderLength;
        this.securityTrailerLength = securityTrailerLength;
        this.truncatedSecurityHeaderLength = truncatedSecurityHeaderLength;
        this.truncatedSecurityTrailerLength = truncatedSecurityTrailerLength;
        this.cop1 = cop1;
        if (cop1 && sequenceControlledCountLength != 1) {
            throw new IllegalArgumentException("USLP COP-1 requires a one-octet sequence-controlled counter");
        }
        this.ocfPolicy = Objects.requireNonNull(ocfPolicy, "ocfPolicy");
        if (truncatedFrameLength != 0 && (fixedLength || truncatedFrameLength < (protectTruncated ? 28 : 6)
                || truncatedFrameLength > 32 || truncatedFrameLength > frameLengthLimit)) {
            throw new IllegalArgumentException("Invalid USLP truncated frame length");
        }
        this.truncatedFrameLength = truncatedFrameLength;
        if (sequenceControlledCountLength < 0 || sequenceControlledCountLength > 7
                || expeditedCountLength < 0 || expeditedCountLength > 7) {
            throw new IllegalArgumentException("USLP counter length must be between 0 and 7 octets");
        }
        if (insertZoneLength < 0 || insertZoneLength > 65514 || (!fixedLength && insertZoneLength != 0)) {
            throw new IllegalArgumentException("Invalid USLP Insert Zone length");
        }
        if (fixedLength && ocfPolicy == OcfPolicy.OPTIONAL) {
            throw new IllegalArgumentException("Fixed-length USLP frames require a constant OCF policy");
        }
        // Include the primary header, largest configured counter, TFDF header and minimum data zone.
        int minimumLength = 7 + Math.max(sequenceControlledCountLength, expeditedCountLength)
                + insertZoneLength + (fixedLength ? 3 : 1) + 1
                + (ocfPolicy == OcfPolicy.REQUIRED ? 4 : 0) + (fecfPresent ? 2 : 0)
                + getSecurityHeaderLength(false) + getSecurityTrailerLength(false);
        // The largest BC command, Set V(R), needs three data octets and carries no SDLS fields.
        int minimumBcLength = 7 + expeditedCountLength + insertZoneLength + (fixedLength ? 3 : 1) + 3
                + (ocfPolicy == OcfPolicy.REQUIRED ? 4 : 0) + (fecfPresent ? 2 : 0);
        if (frameLengthLimit < minimumLength || frameLengthLimit > UslpTransferFrame.MAX_FRAME_LENGTH
                || (cop1 && frameLengthLimit < minimumBcLength)) {
            throw new IllegalArgumentException("Invalid USLP managed frame length: " + frameLengthLimit);
        }
        this.fixedLength = fixedLength;
        this.frameLengthLimit = frameLengthLimit;
        this.insertZoneLength = insertZoneLength;
        this.fecfPresent = fecfPresent;
        this.sequenceControlledCountLength = sequenceControlledCountLength;
        this.expeditedCountLength = expeditedCountLength;
    }

    private static void checkSecurityLengths(int header, int trailer) {
        if (header < 0 || trailer < 0 || (long) header + trailer > UslpTransferFrame.MAX_FRAME_LENGTH
                || (header == 0 && trailer != 0)) {
            throw new IllegalArgumentException("Invalid USLP security field lengths");
        }
    }

    /**
     * Sets the lengths for the ordinary frame layout.
     *
     * @param header security header length in octets
     * @param trailer security trailer length in octets
     * @return the configured frame layout
     */
    public UslpFrameConfiguration withSecurityLengths(int header, int trailer) {
        return withSecurityLengths(header, trailer, truncatedSecurityHeaderLength, truncatedSecurityTrailerLength);
    }

    /**
     * Sets the managed lengths for both frame layouts. Annex D protected frames use 6 and 16 octets.
     *
     * @param header ordinary security header length
     * @param trailer ordinary security trailer length
     * @param truncatedHeader truncated security header length
     * @param truncatedTrailer truncated security trailer length
     * @return the configured frame layouts
     */
    public UslpFrameConfiguration withSecurityLengths(int header, int trailer, int truncatedHeader, int truncatedTrailer) {
        return new UslpFrameConfiguration(fixedLength, frameLengthLimit, insertZoneLength, fecfPresent, ocfPolicy,
                sequenceControlledCountLength, expeditedCountLength, truncatedFrameLength,
                header, trailer, truncatedHeader, truncatedTrailer, cop1);
    }

    /**
     * Enables COP-1 on the VC.
     *
     * @return the managed configuration with COP-1 enabled
     * @throws IllegalArgumentException if the sequence-controlled counter is not one octet
     *                                  or Set V(R) cannot fit in a frame
     */
    public UslpFrameConfiguration withCop1() {
        return new UslpFrameConfiguration(fixedLength, frameLengthLimit, insertZoneLength, fecfPresent, ocfPolicy,
                sequenceControlledCountLength, expeditedCountLength, truncatedFrameLength, securityHeaderLength,
                securityTrailerLength, truncatedSecurityHeaderLength, truncatedSecurityTrailerLength, true);
    }

    /** @return whether the VC uses COP-1 */
    public boolean isCop1Enabled() { return cop1; }

    /**
     * @param truncated whether the frame has an Annex D primary header
     * @return the managed security header length in octets
     */
    public int getSecurityHeaderLength(boolean truncated) {
        return truncated ? truncatedSecurityHeaderLength : securityHeaderLength;
    }

    /**
     * @param truncated whether the frame has an Annex D primary header
     * @return the managed security trailer length in octets
     */
    public int getSecurityTrailerLength(boolean truncated) {
        return truncated ? truncatedSecurityTrailerLength : securityTrailerLength;
    }

    /** @return the managed Annex D frame length, or zero when disabled */
    public int getTruncatedFrameLength() { return truncatedFrameLength; }

    /** @return whether the frame length is fixed */
    public boolean isFixedLength() { return fixedLength; }

    /** @return exact or maximum frame length in octets */
    public int getFrameLengthLimit() { return frameLengthLimit; }

    /** @return Insert Zone length in octets */
    public int getInsertZoneLength() { return insertZoneLength; }

    /** @return whether a CRC-16 FECF is present */
    public boolean isFecfPresent() { return fecfPresent; }

    /** @return the configured OCF policy */
    public OcfPolicy getOcfPolicy() { return ocfPolicy; }

    /**
     * @param expedited whether the frame is expedited
     * @return the configured number of counter octets for this service class
     */
    public int getFrameCountLength(boolean expedited) {
        return expedited ? expeditedCountLength : sequenceControlledCountLength;
    }
}
