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
import eu.dariolucia.ccsds.tmtc.datalink.security.UslpSecurityProcessor.Failure;
import eu.dariolucia.ccsds.tmtc.datalink.security.UslpSecurityProcessor.VerificationException;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.util.Arrays;

/**
 * Directional SDLS security association for USLP (CCSDS 355.0-B-2, Annex E4).
 * Uses AES-256-GCM with a 96-bit IV as the replay counter and a 128-bit tag.
 * The Annex D variant transmits only the last four octets of the IV.
 * Provision each association for one managed VC and frame format. The SPI must
 * identify the association uniquely on the Master Channel.
 */
public abstract class UslpSecurityAssociation {

    /** Length in octets of the authentication tag. */
    public static final int TRAILER_LENGTH = 16;
    private static final int SPI_LENGTH = 2;
    private static final int IV_LENGTH = 12;
    private static final int TRUNCATED_IV_LENGTH = 4;
    private static final int PREFIX_LENGTH = IV_LENGTH - TRUNCATED_IV_LENGTH;

    private final int spi;
    private final SecretKeySpec key;
    private final boolean truncated;
    private final BigInteger maxIv;
    private BigInteger lastIv;

    private UslpSecurityAssociation(int spi, byte[] key, byte[] lastIv, boolean truncated) {
        if (spi <= 0 || spi >= 0xFFFF || key.length != 32 || lastIv.length != IV_LENGTH) {
            throw new IllegalArgumentException("SDLS requires a non-reserved SPI, a 256-bit key and a 96-bit IV");
        }
        this.spi = spi;
        this.key = new SecretKeySpec(key, "AES");
        this.truncated = truncated;
        this.lastIv = new BigInteger(1, lastIv);
        byte[] maximum = lastIv.clone();
        Arrays.fill(maximum, truncated ? PREFIX_LENGTH : 0, IV_LENGTH, (byte) 0xFF);
        this.maxIv = new BigInteger(1, maximum);
    }

    /** @return the Security Parameter Index of the association */
    public final int getSpi() {
        return spi;
    }

    /** @return whether the association uses the Annex D truncated frame format */
    public final boolean isTruncated() {
        return truncated;
    }

    /**
     * @param truncated whether the frame uses the Annex D format
     * @return length of the Security Header in octets
     */
    public static int headerLength(boolean truncated) {
        return SPI_LENGTH + (truncated ? TRUNCATED_IV_LENGTH : IV_LENGTH);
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
                || layout.getSecurityTrailerLength() != TRAILER_LENGTH) {
            throw new IllegalArgumentException("Frame layout disagrees with the Annex E4 association");
        }
    }

    /**
     * @return a copy of the full last consumed (sender) or accepted (receiver) IV in big-endian order
     */
    public final synchronized byte[] getLastIv() {
        byte[] iv = new byte[IV_LENGTH];
        byte[] value = lastIv.toByteArray();
        int length = Math.min(value.length, IV_LENGTH);
        System.arraycopy(value, value.length - length, iv, IV_LENGTH - length, length);
        return iv;
    }

    /** Sending state for one managed association. */
    public static final class Sender extends UslpSecurityAssociation implements UslpSecurityProcessor.Sender {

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
        public synchronized void applySecurity(byte[] frame, int headerStart, int dataLength) {
            int dataStart = dataStart(frame, headerStart, dataLength, isTruncated());
            if (super.lastIv.equals(super.maxIv)) {
                throw new IllegalStateException("USLP SDLS IV space exhausted");
            }
            // Consume IVs even if an operation or batch subsequently fails.
            super.lastIv = super.lastIv.add(BigInteger.ONE);
            byte[] iv = getLastIv();
            frame[headerStart] = (byte) (super.spi >>> 8);
            frame[headerStart + 1] = (byte) super.spi;
            int ivLength = isTruncated() ? TRUNCATED_IV_LENGTH : IV_LENGTH;
            System.arraycopy(iv, IV_LENGTH - ivLength, frame, headerStart + SPI_LENGTH, ivLength);
            try {
                byte[] encrypted = super.cipher(Cipher.ENCRYPT_MODE, iv, frame, headerStart, dataStart)
                        .doFinal(frame, dataStart, dataLength);
                System.arraycopy(encrypted, 0, frame, dataStart, encrypted.length);
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("Cannot apply USLP SDLS", e);
            }
        }
    }

    /** Receiving state for one managed association. */
    public static final class Receiver extends UslpSecurityAssociation implements UslpSecurityProcessor.Receiver {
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
        public synchronized byte[] processSecurity(byte[] frame, int headerStart, int dataLength)
                throws VerificationException {
            int dataStart = dataStart(frame, headerStart, dataLength, isTruncated());
            int receivedSpi = (Byte.toUnsignedInt(frame[headerStart]) << 8) | Byte.toUnsignedInt(frame[headerStart + 1]);
            if (receivedSpi != super.spi) {
                throw new VerificationException(Failure.UNKNOWN_SPI);
            }
            byte[] iv = getLastIv();
            int ivLength = isTruncated() ? TRUNCATED_IV_LENGTH : IV_LENGTH;
            System.arraycopy(frame, headerStart + SPI_LENGTH, iv, IV_LENGTH - ivLength, ivLength);
            BigInteger sequence = new BigInteger(1, iv);
            BigInteger advance = sequence.subtract(super.lastIv);
            if (advance.signum() <= 0 || advance.compareTo(window) > 0) {
                throw new VerificationException(Failure.REPLAY_WINDOW);
            }
            try {
                byte[] plaintext = super.cipher(Cipher.DECRYPT_MODE, iv, frame, headerStart, dataStart)
                        .doFinal(frame, dataStart, dataLength + TRAILER_LENGTH);
                super.lastIv = sequence;
                return plaintext;
            } catch (AEADBadTagException e) {
                throw new VerificationException(Failure.AUTHENTICATION);
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("Cannot process USLP SDLS", e);
            }
        }
    }

    private static int dataStart(byte[] frame, int headerStart, int dataLength, boolean truncated) {
        int headerLength = headerLength(truncated);
        if (headerStart < 4 || dataLength < 2 || headerStart > frame.length - headerLength - TRAILER_LENGTH
                || dataLength > frame.length - headerStart - headerLength - TRAILER_LENGTH) {
            throw new IllegalArgumentException("Invalid USLP SDLS field boundaries");
        }
        return headerStart + headerLength;
    }

    private Cipher cipher(int operation, byte[] iv, byte[] frame, int headerStart, int dataStart)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(operation, key, new GCMParameterSpec(TRAILER_LENGTH * 8, iv));
        // Annex E4's mask retains VCID, MAP ID and SPI. All other AAD bits, including
        // the Insert Zone and the transmitted part of the IV, are zeroed in place.
        byte[] aad = new byte[dataStart];
        aad[2] = (byte) (frame[2] & 0x07);
        aad[3] = (byte) (frame[3] & 0xFE);
        System.arraycopy(frame, headerStart, aad, headerStart, SPI_LENGTH);
        cipher.updateAAD(aad);
        return cipher;
    }
}
