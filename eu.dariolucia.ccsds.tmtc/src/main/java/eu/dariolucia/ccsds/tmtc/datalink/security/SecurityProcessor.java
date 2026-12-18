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

import eu.dariolucia.ccsds.tmtc.datalink.pdu.AbstractTransferFrame;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.TransferFrameLayout;
import eu.dariolucia.ccsds.tmtc.algorithm.Crc16Algorithm;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** Application-defined SDLS processing for managed transfer-frame layouts. */
public interface SecurityProcessor {

    /**
     * Applies protection to a newly finalized wire layout.
     *
     * @param <F> concrete transfer frame type
     */
    @FunctionalInterface
    interface Sender<F extends AbstractTransferFrame & TransferFrameLayout<F>> {
        /**
         * Fills the reserved security fields and, as applicable, transforms the TFDF.
         * The other fields are already populated. The caller computes the FECF afterwards.
         * The frame argument provides the offsets and lengths for the supplied wire buffer.
         *
         * @param layout frame layout with final primary header and other managed fields
         * @param wire mutable output confined to the security header, TFDF and security trailer
         */
        void applySecurity(F layout, byte[] wire);

        /**
         * Protects an assembled frame and recomputes its FECF when present.
         *
         * @param frame frame with a clear TFDF, reserved security fields and final header values
         * @return the protected frame, preserving the original frame and its annotations
         * @throws IllegalArgumentException if the frame has no managed security fields
         */
        default F protect(F frame) {
            if (frame.getSecurityHeaderLength() == 0 && frame.getSecurityTrailerLength() == 0) {
                throw new IllegalArgumentException("Frame has no managed security fields");
            }
            byte[] wire = frame.getFrameCopy();
            applySecurity(frame, wire);
            writeFecf(frame, wire);
            return frame.withWireImage(wire);
        }
    }

    /**
     * Verifies wire data and provides the clear TFDF for protocol parsing.
     *
     * @param <F> concrete transfer frame type
     */
    @FunctionalInterface
    interface Receiver<F extends AbstractTransferFrame & TransferFrameLayout<F>> {
        /**
         * Processes the configured security service without modifying the wire frame.
         *
         * @param frame frame with validated framing and FECF
         * @return clear TFDF, with any security padding removed
         * @throws VerificationException if the association rejects the frame
         */
        byte[] processSecurity(F frame) throws VerificationException;

        /**
         * Verifies the received frame and returns a local frame with plaintext in
         * its frame data field. The received security fields and annotations are
         * retained. The recomputed FECF validates the local bytes. The original
         * received frame is preserved for wire-level inspection. Use the local
         * frame for service extraction. Its retained tag describes the received
         * wire frame.
         *
         * @param frame received protected frame
         * @return the local plaintext frame
         * @throws VerificationException if the received frame or plaintext is invalid
         */
        default F processSecurityFrame(F frame) throws VerificationException {
            if (frame.getSecurityHeaderLength() == 0 && frame.getSecurityTrailerLength() == 0) {
                throw new VerificationException(Failure.SECURITY_POLICY);
            }
            if (!frame.isValid()) {
                throw new VerificationException(Failure.INVALID_FRAME);
            }
            byte[] plaintext = processSecurity(frame);
            int dataLength = frame.getDataFieldLength();
            int start = frame.getDataFieldStart();
            if (plaintext.length > dataLength) {
                throw new VerificationException(Failure.INVALID_DATA_FIELD);
            }
            byte[] clear = frame.getFrameCopy();
            System.arraycopy(plaintext, 0, clear, start, plaintext.length);
            Arrays.fill(clear, start + plaintext.length, start + dataLength, (byte) 0);
            writeFecf(frame, clear);
            try {
                return frame.withDecodedWireImage(clear, plaintext.length);
            } catch (IllegalArgumentException e) {
                throw new VerificationException(Failure.INVALID_DATA_FIELD, e);
            }
        }

    }

    private static void writeFecf(AbstractTransferFrame frame, byte[] bytes) {
        if (frame.isFecfPresent()) {
            int offset = bytes.length - 2;
            ByteBuffer.wrap(bytes).putShort(offset, Crc16Algorithm.getCrc16(bytes, 0, offset));
        }
    }

    /** Reason for rejecting a frame during SDLS processing. */
    public enum Failure {
        /** The received transfer frame failed its frame validity check. */
        INVALID_FRAME,
        /** The received frame and the endpoint disagree about using SDLS. */
        SECURITY_POLICY,
        /** The frame's SPI does not match the managed association. */
        UNKNOWN_SPI,
        /** Authentication failed. */
        AUTHENTICATION,
        /** The security sequence or IV is outside the managed forward window. */
        REPLAY_WINDOW,
        /** The authenticated data field does not conform to the managed frame layout. */
        INVALID_DATA_FIELD
    }

    /** A frame failed SDLS verification. */
    public static final class VerificationException extends Exception {
        private static final long serialVersionUID = 1L;
        private final Failure reason;

        public VerificationException(Failure reason) {
            this(reason, null);
        }

        public VerificationException(Failure reason, Throwable cause) {
            super(reason.name(), cause);
            this.reason = reason;
        }

        /** @return the reason for discarding the frame */
        public Failure getReason() {
            return reason;
        }
    }

}
