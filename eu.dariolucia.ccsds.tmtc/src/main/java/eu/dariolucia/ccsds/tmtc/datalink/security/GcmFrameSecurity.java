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
import eu.dariolucia.ccsds.tmtc.datalink.security.SecurityProcessor.Failure;
import eu.dariolucia.ccsds.tmtc.datalink.security.SecurityProcessor.VerificationException;

import java.math.BigInteger;

/** Typed GCM association operations for the TM and AOS baseline layouts. */
abstract class GcmFrameSecurity {
    static final int HEADER_LENGTH = GcmSecurityAssociation.headerLength(false);
    static final int TRAILER_LENGTH = GcmSecurityAssociation.TRAILER_LENGTH;
    private final GcmSecurityAssociation state;

    GcmFrameSecurity(GcmSecurityAssociation.Profile profile, int spi, byte[] key, byte[] lastIv) {
        this.state = new GcmSecurityAssociation(profile, spi, key, lastIv, false);
    }

    /** @return security parameter index */
    public final int getSpi() {
        return state.getSpi();
    }

    /** @return a copy of the last used or accepted IV */
    public final byte[] getLastIv() {
        return state.getLastIv();
    }

    private static <F extends AbstractTransferFrame & TransferFrameLayout<F>> int headerStart(F frame) {
        if (frame.getSecurityHeaderLength() != HEADER_LENGTH || frame.getSecurityTrailerLength() != TRAILER_LENGTH) {
            throw new IllegalArgumentException("Frame layout disagrees with the GCM association");
        }
        return frame.getDataFieldStart() - HEADER_LENGTH;
    }

    abstract static class Sender<F extends AbstractTransferFrame & TransferFrameLayout<F>>
            extends GcmFrameSecurity implements SecurityProcessor.Sender<F> {
        Sender(GcmSecurityAssociation.Profile profile, int spi, byte[] key, byte[] lastIv) {
            super(profile, spi, key, lastIv);
        }

        @Override
        public final void applySecurity(F frame, byte[] wire) {
            super.state.encrypt(wire, headerStart(frame), frame.getDataFieldLength());
        }
    }

    abstract static class Receiver<F extends AbstractTransferFrame & TransferFrameLayout<F>>
            extends GcmFrameSecurity implements SecurityProcessor.Receiver<F> {
        private final BigInteger window;

        Receiver(GcmSecurityAssociation.Profile profile, int spi, byte[] key, byte[] lastIv, long window) {
            super(profile, spi, key, lastIv);
            if (window <= 0) {
                throw new IllegalArgumentException("SDLS replay window must be positive");
            }
            this.window = BigInteger.valueOf(window);
        }

        @Override
        public final byte[] processSecurity(F frame) throws VerificationException {
            if (!frame.isValid()) {
                throw new VerificationException(Failure.INVALID_FRAME);
            }
            return super.state.decrypt(frame.getFrame(), headerStart(frame), frame.getDataFieldLength(), window);
        }
    }
}
