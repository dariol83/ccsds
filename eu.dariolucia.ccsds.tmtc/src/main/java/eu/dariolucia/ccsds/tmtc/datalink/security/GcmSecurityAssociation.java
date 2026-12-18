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

import eu.dariolucia.ccsds.tmtc.datalink.security.SecurityProcessor.Failure;
import eu.dariolucia.ccsds.tmtc.datalink.security.SecurityProcessor.VerificationException;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.util.Arrays;

/** Stateful AES-GCM operations shared by the Annex E1, E3 and E4 associations. */
final class GcmSecurityAssociation {
    enum Profile { TM, AOS, USLP }

    /** Length in octets of the authentication tag. */
    static final int TRAILER_LENGTH = 16;
    private static final int SPI_LENGTH = 2;
    private static final int IV_LENGTH = 12;
    private static final int TRUNCATED_IV_LENGTH = 4;
    private static final int PREFIX_LENGTH = IV_LENGTH - TRUNCATED_IV_LENGTH;

    private final Profile profile;
    private final int spi;
    private final SecretKeySpec key;
    private final boolean truncated;
    private final BigInteger maxIv;
    private BigInteger lastIv;

    GcmSecurityAssociation(Profile profile, int spi, byte[] key, byte[] lastIv, boolean truncated) {
        this.profile = profile;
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
    final int getSpi() {
        return spi;
    }

    /** @return whether the association uses the Annex D truncated frame format */
    final boolean isTruncated() {
        return truncated;
    }

    /**
     * @param truncated whether the frame uses the Annex D format
     * @return length of the Security Header in octets
     */
    static int headerLength(boolean truncated) {
        return SPI_LENGTH + (truncated ? TRUNCATED_IV_LENGTH : IV_LENGTH);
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

    synchronized void encrypt(byte[] frame, int headerStart, int dataLength) {
        int dataStart = dataStart(frame, headerStart, dataLength);
        if (lastIv.equals(maxIv)) {
            throw new IllegalStateException("SDLS IV space exhausted");
        }
        // Consume IVs even if an operation or batch subsequently fails.
        lastIv = lastIv.add(BigInteger.ONE);
        byte[] iv = getLastIv();
        frame[headerStart] = (byte) (spi >>> 8);
        frame[headerStart + 1] = (byte) spi;
        int ivLength = isTruncated() ? TRUNCATED_IV_LENGTH : IV_LENGTH;
        System.arraycopy(iv, IV_LENGTH - ivLength, frame, headerStart + SPI_LENGTH, ivLength);
        try {
            byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, iv, frame, headerStart, dataStart)
                    .doFinal(frame, dataStart, dataLength);
            System.arraycopy(encrypted, 0, frame, dataStart, encrypted.length);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot apply SDLS", e);
        }
    }

    synchronized byte[] decrypt(byte[] frame, int headerStart, int dataLength, BigInteger window)
            throws VerificationException {
        int dataStart = dataStart(frame, headerStart, dataLength);
        int receivedSpi = (Byte.toUnsignedInt(frame[headerStart]) << 8) | Byte.toUnsignedInt(frame[headerStart + 1]);
        if (receivedSpi != spi) {
            throw new VerificationException(Failure.UNKNOWN_SPI);
        }
        byte[] iv = getLastIv();
        int ivLength = isTruncated() ? TRUNCATED_IV_LENGTH : IV_LENGTH;
        System.arraycopy(frame, headerStart + SPI_LENGTH, iv, IV_LENGTH - ivLength, ivLength);
        BigInteger sequence = new BigInteger(1, iv);
        BigInteger advance = sequence.subtract(lastIv);
        if (advance.signum() <= 0 || advance.compareTo(window) > 0) {
            throw new VerificationException(Failure.REPLAY_WINDOW);
        }
        try {
            byte[] plaintext = cipher(Cipher.DECRYPT_MODE, iv, frame, headerStart, dataStart)
                    .doFinal(frame, dataStart, dataLength + TRAILER_LENGTH);
            lastIv = sequence;
            return plaintext;
        } catch (AEADBadTagException e) {
            throw new VerificationException(Failure.AUTHENTICATION);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot process SDLS", e);
        }
    }

    private int dataStart(byte[] frame, int headerStart, int dataLength) {
        int headerLength = headerLength(truncated);
        if (headerStart < 4 || dataLength < (profile == Profile.USLP ? 2 : 0) || headerStart > frame.length - headerLength - TRAILER_LENGTH
                || dataLength > frame.length - headerStart - headerLength - TRAILER_LENGTH) {
            throw new IllegalArgumentException("Invalid SDLS field boundaries");
        }
        return headerStart + headerLength;
    }

    private Cipher cipher(int operation, byte[] iv, byte[] frame, int headerStart, int dataStart)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(operation, key, new GCMParameterSpec(TRAILER_LENGTH * 8, iv));
        byte[] aad = new byte[dataStart];
        switch (profile) {
            case TM:
                aad[1] = (byte) (frame[1] & 0x0E); // VCID
                break;
            case AOS:
                aad[1] = (byte) (frame[1] & 0x3F); // VCID
                break;
            case USLP:
                aad[2] = (byte) (frame[2] & 0x07);
                aad[3] = (byte) (frame[3] & 0xFE); // VCID and MAP ID
                break;
            default:
                throw new AssertionError(profile);
        }
        System.arraycopy(frame, headerStart, aad, headerStart, SPI_LENGTH);
        cipher.updateAAD(aad);
        return cipher;
    }
}
