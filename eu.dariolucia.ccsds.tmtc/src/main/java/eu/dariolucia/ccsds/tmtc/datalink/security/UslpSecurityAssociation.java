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


package eu.dariolucia.ccsds.tmtc.datalink.security;

import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpFrameConfiguration;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame;
import eu.dariolucia.ccsds.tmtc.datalink.security.SecurityProcessor.Failure;
import eu.dariolucia.ccsds.tmtc.datalink.security.SecurityProcessor.VerificationException;

import java.math.BigInteger;

/**
 * Directional SDLS security association for USLP (CCSDS 355.0-B-2, Annex E4).
 * Uses AES-256-GCM with a 96-bit IV as the replay counter and a 128-bit tag.
 * The Annex D variant transmits only the last four octets of the IV.
 * Provision each association for one managed VC and frame format. The SPI must
 * identify the association uniquely on the Master Channel.
 */
public abstract class UslpSecurityAssociation {

    /** Length in octets of the authentication tag. */
    public static final int TRAILER_LENGTH = GcmSecurityAssociation.TRAILER_LENGTH;
    private final GcmSecurityAssociation state;

    private UslpSecurityAssociation(int spi, byte[] key, byte[] lastIv, boolean truncated) {
        this.state = new GcmSecurityAssociation(GcmSecurityAssociation.Profile.USLP, spi, key, lastIv, truncated);
    }

    /** @return the Security Parameter Index of the association */
    public final int getSpi() {
        return state.getSpi();
    }

    /** @return whether the association uses the Annex D truncated frame format */
    public final boolean isTruncated() {
        return state.isTruncated();
    }

    /**
     * @param truncated whether the frame uses the Annex D format
     * @return length of the Security Header in octets
     */
    public static int headerLength(boolean truncated) {
        return GcmSecurityAssociation.headerLength(truncated);
    }

    /**
     * Configures Annex E4 wire lengths, including the Annex D layout when truncation is managed.
     *
     * @param configuration managed VC parameters
     * @return the profile with the baseline security field lengths
     */
    public static UslpFrameConfiguration configure(UslpFrameConfiguration configuration) {
        return configuration.getTruncatedFrameLength() == 0
                ? configuration.withSecurityLengths(headerLength(false), TRAILER_LENGTH)
                : configuration.withSecurityLengths(headerLength(false), TRAILER_LENGTH, headerLength(true), TRAILER_LENGTH);
    }

    private static void checkLayout(UslpTransferFrame layout, boolean truncated) {
        if (layout.isTruncated() != truncated || layout.getSecurityHeaderLength() != headerLength(truncated)
                || layout.getSecurityTrailerLength() != TRAILER_LENGTH || layout.getDataFieldLength() < 2) {
            throw new IllegalArgumentException("Frame layout disagrees with the Annex E4 association");
        }
    }

    /**
     * @return a copy of the full last consumed (sender) or accepted (receiver) IV in big-endian order
     */
    public final byte[] getLastIv() {
        return state.getLastIv();
    }

    /** Sending state for one managed association. */
    public static final class Sender extends UslpSecurityAssociation implements SecurityProcessor.Sender<UslpTransferFrame> {

        /**
         * @param spi security parameter index, from 1 to 65534
         * @param key AES-256 key
         * @param lastIv last used or reserved 96-bit IV, incremented before the next transmission
         * @param truncated whether to transmit only the low 32 bits for Annex D frames
         */
        public Sender(int spi, byte[] key, byte[] lastIv, boolean truncated) {
            super(spi, key, lastIv, truncated);
        }

        @Override
        public void applySecurity(UslpTransferFrame layout, byte[] wire) {
            checkLayout(layout, isTruncated());
            applySecurity(wire, layout.getSecurityHeaderStart(), layout.getDataFieldLength());
        }

        /**
         * Protects an initialized frame in place, before FECF generation. The caller must
         * have reserved space for the Security Header and Trailer.
         *
         * @param frame frame with a plaintext TFDF
         * @param headerStart start of the Security Header
         * @param dataLength length of the TFDF
         * @throws IllegalStateException if the IV space is exhausted
         */
        public void applySecurity(byte[] frame, int headerStart, int dataLength) {
            super.state.encrypt(frame, headerStart, dataLength);
        }
    }

    /** Receiving state for one managed association. */
    public static final class Receiver extends UslpSecurityAssociation implements SecurityProcessor.Receiver<UslpTransferFrame> {
        private final BigInteger window;

        /**
         * @param spi security parameter index, from 1 to 65534
         * @param key AES-256 key
         * @param lastIv managed 96-bit IV below the first acceptable IV
         * @param truncated whether the high 64 IV bits are implicit for Annex D frames
         * @param window largest positive increment accepted relative to the last authenticated IV
         */
        public Receiver(int spi, byte[] key, byte[] lastIv, boolean truncated, long window) {
            super(spi, key, lastIv, truncated);
            if (window <= 0) {
                throw new IllegalArgumentException("SDLS replay window must be positive");
            }
            this.window = BigInteger.valueOf(window);
        }

        @Override
        public byte[] processSecurity(UslpTransferFrame frame) throws VerificationException {
            if (!frame.isValid()) {
                throw new VerificationException(Failure.INVALID_FRAME);
            }
            checkLayout(frame, isTruncated());
            return processSecurity(frame.getFrame(), frame.getSecurityHeaderStart(), frame.getDataFieldLength());
        }

        /**
         * Authenticates and decrypts one received TFDF. Only authenticated frames
         * within the forward window advance the replay counter.
         *
         * @param frame received frame bytes, after frame validation and VC routing
         * @param headerStart start of the Security Header
         * @param dataLength length of the encrypted TFDF
         * @return authenticated plaintext TFDF
         * @throws VerificationException if SPI, tag or replay window verification fails
         */
        public byte[] processSecurity(byte[] frame, int headerStart, int dataLength)
                throws VerificationException {
            return super.state.decrypt(frame, headerStart, dataLength, window);
        }
    }
}
