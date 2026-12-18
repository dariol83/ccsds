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

import eu.dariolucia.ccsds.tmtc.datalink.pdu.AosTransferFrame.UserDataType;

import java.util.Objects;

/** Immutable managed parameters for decoding AOS transfer frames. */
public final class AosFrameConfiguration {

    private final boolean frameHeaderErrorControlPresent;
    private final int transferFrameInsertZoneLength;
    private final UserDataType userDataType;
    private final boolean ocfPresent;
    private final boolean fecfPresent;
    private final int securityHeaderLength;
    private final int securityTrailerLength;
    private final boolean dataFieldReadable;

    /**
     * Creates a layout with no security fields.
     *
     * @param frameHeaderErrorControlPresent whether the frame has header error control
     * @param transferFrameInsertZoneLength Insert Zone length in octets
     * @param userDataType managed data field interpretation
     * @param ocfPresent whether the OCF is present
     * @param fecfPresent whether the frame has an FECF
     */
    public AosFrameConfiguration(boolean frameHeaderErrorControlPresent, int transferFrameInsertZoneLength,
                                 UserDataType userDataType, boolean ocfPresent, boolean fecfPresent) {
        this(frameHeaderErrorControlPresent, transferFrameInsertZoneLength, userDataType, ocfPresent, fecfPresent, 0, 0);
    }

    /**
     * Creates a layout with managed opaque security field lengths.
     *
     * @param frameHeaderErrorControlPresent whether the frame has header error control
     * @param transferFrameInsertZoneLength Insert Zone length in octets
     * @param userDataType managed data field interpretation
     * @param ocfPresent whether the OCF is present
     * @param fecfPresent whether the frame has an FECF
     * @param securityHeaderLength security header length in octets, or zero when absent
     * @param securityTrailerLength security trailer length in octets, or zero when absent
     * @throws IllegalArgumentException if a length is negative
     */
    public AosFrameConfiguration(boolean frameHeaderErrorControlPresent, int transferFrameInsertZoneLength,
                                 UserDataType userDataType, boolean ocfPresent, boolean fecfPresent,
                                 int securityHeaderLength, int securityTrailerLength) {
        this(frameHeaderErrorControlPresent, transferFrameInsertZoneLength, userDataType, ocfPresent,
                fecfPresent, securityHeaderLength, securityTrailerLength, true);
    }

    private AosFrameConfiguration(boolean frameHeaderErrorControlPresent, int transferFrameInsertZoneLength,
                                  UserDataType userDataType, boolean ocfPresent, boolean fecfPresent,
                                  int securityHeaderLength, int securityTrailerLength, boolean dataFieldReadable) {
        if (transferFrameInsertZoneLength < 0 || securityHeaderLength < 0 || securityTrailerLength < 0) {
            throw new IllegalArgumentException("Invalid AOS frame field length");
        }
        this.frameHeaderErrorControlPresent = frameHeaderErrorControlPresent;
        this.transferFrameInsertZoneLength = transferFrameInsertZoneLength;
        this.userDataType = Objects.requireNonNull(userDataType, "userDataType");
        this.ocfPresent = ocfPresent;
        this.fecfPresent = fecfPresent;
        this.securityHeaderLength = securityHeaderLength;
        this.securityTrailerLength = securityTrailerLength;
        this.dataFieldReadable = dataFieldReadable;
    }

    /** @return whether the frame has header error control */
    public boolean isFrameHeaderErrorControlPresent() {
        return frameHeaderErrorControlPresent;
    }

    /** @return Insert Zone length in octets */
    public int getInsertZoneLength() {
        return transferFrameInsertZoneLength;
    }

    /** @return managed data field interpretation */
    public UserDataType getUserDataType() {
        return userDataType;
    }

    /** @return whether the OCF is present */
    public boolean isOcfPresent() {
        return ocfPresent;
    }

    /** @return whether the frame has an FECF */
    public boolean isFecfPresent() {
        return fecfPresent;
    }

    /** @return security header length in octets, or zero when absent */
    public int getSecurityHeaderLength() {
        return securityHeaderLength;
    }

    /** @return security trailer length in octets, or zero when absent */
    public int getSecurityTrailerLength() {
        return securityTrailerLength;
    }
    /** @return whether the data field can be interpreted during frame decoding */
    public boolean isDataFieldReadable() {
        return dataFieldReadable;
    }

    /**
     * Configures when the data field may be interpreted independently of the
     * presence of security fields. Set this to false when decoding encrypted
     * wire frames. Clear and authentication-only layouts may leave it enabled.
     *
     * @param readable whether the frame carries a readable data field
     * @return the corresponding managed layout
     */
    public AosFrameConfiguration withDataFieldReadable(boolean readable) {
        return readable == dataFieldReadable ? this : new AosFrameConfiguration(frameHeaderErrorControlPresent,
                transferFrameInsertZoneLength, userDataType, ocfPresent, fecfPresent,
                securityHeaderLength, securityTrailerLength, readable);
    }

}
