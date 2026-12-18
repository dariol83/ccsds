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

import eu.dariolucia.ccsds.tmtc.datalink.pdu.TcFrameConfiguration;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.TcTransferFrame;
import eu.dariolucia.ccsds.tmtc.datalink.security.SecurityProcessor.Failure;
import eu.dariolucia.ccsds.tmtc.datalink.security.SecurityProcessor.VerificationException;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;

/** CCSDS 355.0-B-2 Annex E2 AES-256-CMAC authentication for TC user data frames. */
public abstract class TcSecurityAssociation {
    /** Security Header length in octets, including the 32-bit sequence number. */
    public static final int HEADER_LENGTH = 6;
    /** Security Trailer length in octets. */
    public static final int TRAILER_LENGTH = 16;
    private static final long MAX_SEQUENCE = 0xFFFF_FFFFL;

    private final int spi;
    private final SecretKeySpec key;
    private long lastSequence;

    private TcSecurityAssociation(int spi, byte[] key, long lastSequence) {
        if (spi <= 0 || spi >= 0xFFFF || key.length != 32 || lastSequence < 0 || lastSequence > MAX_SEQUENCE) {
            throw new IllegalArgumentException("SDLS requires a non-reserved SPI, a 256-bit key and a 32-bit sequence");
        }
        this.spi = spi;
        this.key = new SecretKeySpec(key, "AES");
        this.lastSequence = lastSequence;
    }

    /**
     * @param configuration managed TC layout
     * @return the layout with the baseline security field lengths
     */
    public static TcFrameConfiguration configure(TcFrameConfiguration configuration) {
        return new TcFrameConfiguration(configuration::isSegmented, configuration.isFecfPresent(),
                HEADER_LENGTH, TRAILER_LENGTH);
    }

    /** @return security parameter index */
    public final int getSpi() {
        return spi;
    }

    /** @return last used or accepted security sequence number */
    public final synchronized long getLastSequence() {
        return lastSequence;
    }

    /** Sending state for one managed association. */
    public static final class Sender extends TcSecurityAssociation implements SecurityProcessor.Sender<TcTransferFrame> {
        /**
         * @param spi non-reserved Security Parameter Index
         * @param key AES-256 key
         * @param lastSequence last used or reserved unsigned sequence number
         */
        public Sender(int spi, byte[] key, long lastSequence) {
            super(spi, key, lastSequence);
        }

        @Override
        public synchronized void applySecurity(TcTransferFrame layout, byte[] wire) {
            int header = headerStart(layout);
            if (super.lastSequence == MAX_SEQUENCE) {
                throw new IllegalStateException("TC SDLS sequence space exhausted");
            }
            ByteBuffer.wrap(wire).putShort(header, (short) getSpi())
                    .putInt(header + 2, (int) ++super.lastSequence);
            int trailer = layout.getDataFieldStart() + layout.getDataFieldLength();
            System.arraycopy(super.tag(layout, wire, header, trailer), 0, wire, trailer, TRAILER_LENGTH);
        }
    }

    /** Receiving state for one managed association. */
    public static final class Receiver extends TcSecurityAssociation implements SecurityProcessor.Receiver<TcTransferFrame> {
        private final long window;

        /**
         * @param spi non-reserved Security Parameter Index
         * @param key AES-256 key
         * @param lastSequence managed unsigned sequence below the first acceptable sequence
         * @param window largest acceptable forward increment
         */
        public Receiver(int spi, byte[] key, long lastSequence, long window) {
            super(spi, key, lastSequence);
            if (window <= 0 || window > MAX_SEQUENCE) {
                throw new IllegalArgumentException("Invalid TC SDLS replay window");
            }
            this.window = window;
        }

        @Override
        public synchronized byte[] processSecurity(TcTransferFrame frame) throws VerificationException {
            if (!frame.isValid()) {
                throw new VerificationException(Failure.INVALID_FRAME);
            }
            int header = headerStart(frame);
            byte[] wire = frame.getFrame();
            ByteBuffer input = ByteBuffer.wrap(wire);
            if (Short.toUnsignedInt(input.getShort(header)) != getSpi()) {
                throw new VerificationException(Failure.UNKNOWN_SPI);
            }
            long sequence = Integer.toUnsignedLong(input.getInt(header + 2));
            if (sequence <= super.lastSequence || sequence - super.lastSequence > window) {
                throw new VerificationException(Failure.REPLAY_WINDOW);
            }
            int trailer = frame.getDataFieldStart() + frame.getDataFieldLength();
            if (!MessageDigest.isEqual(super.tag(frame, wire, header, trailer),
                    Arrays.copyOfRange(wire, trailer, trailer + TRAILER_LENGTH))) {
                throw new VerificationException(Failure.AUTHENTICATION);
            }
            super.lastSequence = sequence;
            return frame.getDataFieldCopy();
        }
    }

    private static int headerStart(TcTransferFrame frame) {
        if (frame.getFrameType() == TcTransferFrame.FrameType.BC || frame.getSecurityHeaderLength() != HEADER_LENGTH
                || frame.getSecurityTrailerLength() != TRAILER_LENGTH || frame.getDataFieldLength() < 0) {
            throw new IllegalArgumentException("Frame layout disagrees with the Annex E2 association");
        }
        return frame.getDataFieldStart() - HEADER_LENGTH;
    }

    private byte[] tag(TcTransferFrame frame, byte[] wire, int header, int trailer) {
        // Annex E2 retains the VCID, optional Segment Header, Security Header and data field.
        byte[] masked = new byte[trailer];
        masked[2] = (byte) (wire[2] & 0xFC);
        if (frame.isSegmented()) {
            masked[header - 1] = wire[header - 1];
        }
        System.arraycopy(wire, header, masked, header, trailer - header);
        try {
            Cipher aes = Cipher.getInstance("AES/ECB/NoPadding");
            aes.init(Cipher.ENCRYPT_MODE, key);
            return cmac(aes, masked);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot compute TC SDLS CMAC", e);
        }
    }

    // NIST SP 800-38B. AES encrypts the chained blocks. The last block uses
    // K1 when complete, or 10* padding and K2 when incomplete.
    private static byte[] cmac(Cipher aes, byte[] input) throws GeneralSecurityException {
        int blockSize = TRAILER_LENGTH;
        byte[] k1 = doubleBlock(aes.doFinal(new byte[blockSize]));
        int lastStart = ((input.length - 1) / blockSize) * blockSize;
        byte[] chain = new byte[blockSize];
        for (int offset = 0; offset < lastStart; offset += blockSize) {
            for (int i = 0; i < blockSize; ++i) {
                chain[i] ^= input[offset + i];
            }
            chain = aes.doFinal(chain);
        }
        int tail = input.length - lastStart;
        byte[] subkey = tail == blockSize ? k1 : doubleBlock(k1);
        for (int i = 0; i < tail; ++i) {
            chain[i] ^= input[lastStart + i];
        }
        if (tail < blockSize) {
            chain[tail] ^= (byte) 0x80;
        }
        for (int i = 0; i < blockSize; ++i) {
            chain[i] ^= subkey[i];
        }
        return aes.doFinal(chain);
    }

    private static byte[] doubleBlock(byte[] block) {
        byte[] doubled = new byte[block.length];
        int carry = 0;
        for (int i = block.length - 1; i >= 0; --i) {
            int shifted = (Byte.toUnsignedInt(block[i]) << 1) | carry;
            doubled[i] = (byte) shifted;
            carry = shifted >>> 8;
        }
        doubled[doubled.length - 1] ^= (byte) (0x87 * carry);
        return doubled;
    }
}
