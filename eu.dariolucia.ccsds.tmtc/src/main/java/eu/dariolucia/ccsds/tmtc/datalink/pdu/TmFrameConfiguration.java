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

/** Immutable managed parameters for decoding TM transfer frames. */
public final class TmFrameConfiguration {

    private final boolean fecfPresent;
    private final int securityHeaderLength;
    private final int securityTrailerLength;

    /**
     * Creates a layout with no security fields.
     *
     * @param fecfPresent whether the frame has an FECF
     */
    public TmFrameConfiguration(boolean fecfPresent) {
        this(fecfPresent, 0, 0);
    }

    /**
     * Creates a layout with managed opaque security field lengths.
     *
     * @param fecfPresent whether the frame has an FECF
     * @param securityHeaderLength security header length in octets, or zero when absent
     * @param securityTrailerLength security trailer length in octets, or zero when absent
     * @throws IllegalArgumentException if a length is negative
     */
    public TmFrameConfiguration(boolean fecfPresent, int securityHeaderLength, int securityTrailerLength) {
        if (securityHeaderLength < 0 || securityTrailerLength < 0) {
            throw new IllegalArgumentException("Invalid TM frame field length");
        }
        this.fecfPresent = fecfPresent;
        this.securityHeaderLength = securityHeaderLength;
        this.securityTrailerLength = securityTrailerLength;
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
}
