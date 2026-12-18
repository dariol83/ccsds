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

import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame;
import eu.dariolucia.ccsds.tmtc.algorithm.Crc16Algorithm;

import java.nio.ByteBuffer;

/** Application-defined security processing for managed USLP security fields. */
public interface UslpSecurityProcessor {

    /** Applies protection to a newly finalized wire layout. */
    @FunctionalInterface
    interface Sender {
        /**
         * Fills the reserved security fields and, as applicable, transforms the TFDF.
         * The other fields are already populated. The caller computes the FECF afterwards.
         * The frame argument provides the offsets and lengths for the supplied wire buffer.
         *
         * @param layout frame layout with final primary header and other managed fields
         * @param wire mutable output confined to the security header, TFDF and security trailer
         */
        void applySecurity(UslpTransferFrame layout, byte[] wire);

        /**
         * Protects an assembled frame and recomputes its FECF when present.
         *
         * @param frame frame with a clear TFDF, reserved security fields and final header values
         * @return the protected frame, preserving the original frame and its annotations
         * @throws IllegalArgumentException if the frame has no managed security fields
         */
        default UslpTransferFrame protect(UslpTransferFrame frame) {
            if (!frame.isSdlsProtected()) {
                throw new IllegalArgumentException("Frame has no managed security fields");
            }
            byte[] wire = frame.getFrameCopy();
            applySecurity(frame, wire);
            if (frame.isFecfPresent()) {
                int offset = wire.length - 2;
                ByteBuffer.wrap(wire).putShort(offset, Crc16Algorithm.getCrc16(wire, 0, offset));
            }
            return frame.withWireImage(wire);
        }
    }

    /** Verifies wire data and provides the clear TFDF for protocol parsing. */
    @FunctionalInterface
    interface Receiver {
        /**
         * Processes the configured security service without modifying the wire frame.
         *
         * @param frame frame with validated framing and FECF
         * @return clear TFDF, with any security padding removed
         * @throws VerificationException if the association rejects the frame
         */
        byte[] processSecurity(UslpTransferFrame frame) throws VerificationException;
    }

    /** Reason for rejecting a frame during SDLS processing. */
    public enum Failure {
        /** The received frame and the endpoint disagree about using SDLS. */
        SECURITY_POLICY,
        /** The frame's SPI does not match the managed association. */
        UNKNOWN_SPI,
        /** Authentication failed. */
        AUTHENTICATION,
        /** The IV is stale, repeated or outside the managed forward window. */
        REPLAY_WINDOW,
        /** The authenticated data field does not conform to the managed USLP format. */
        INVALID_DATA_FIELD
    }

    /** A frame failed SDLS verification. */
    public static final class VerificationException extends Exception {
        private static final long serialVersionUID = 1L;
        private final Failure reason;

        public VerificationException(Failure reason) {
            super(reason.name());
            this.reason = reason;
        }

        /** @return the reason for discarding the frame */
        public Failure getReason() {
            return reason;
        }
    }

}
