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

import eu.dariolucia.ccsds.tmtc.datalink.pdu.TmFrameConfiguration;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.TmTransferFrame;

/** CCSDS 355.0-B-2 Annex E1 AES-256-GCM baseline for TM frames. */
public final class TmSecurityAssociation {
    /** Security Header length in octets. */
    public static final int HEADER_LENGTH = GcmFrameSecurity.HEADER_LENGTH;
    /** Security Trailer length in octets. */
    public static final int TRAILER_LENGTH = GcmFrameSecurity.TRAILER_LENGTH;

    private TmSecurityAssociation() {
    }

    /**
     * @param configuration managed frame layout
     * @return the layout with the baseline security field lengths
     */
    public static TmFrameConfiguration configure(TmFrameConfiguration configuration) {
        return new TmFrameConfiguration(configuration.isFecfPresent(), HEADER_LENGTH, TRAILER_LENGTH);
    }

    /** Sending state for one managed association. */
    public static final class Sender extends GcmFrameSecurity.Sender<TmTransferFrame> {
        /**
         * @param spi non-reserved Security Parameter Index
         * @param key AES-256 key
         * @param lastIv last used or reserved 96-bit IV, incremented before use
         */
        public Sender(int spi, byte[] key, byte[] lastIv) {
            super(GcmSecurityAssociation.Profile.TM, spi, key, lastIv);
        }
    }

    /** Receiving state for one managed association. */
    public static final class Receiver extends GcmFrameSecurity.Receiver<TmTransferFrame> {
        /**
         * @param spi non-reserved Security Parameter Index
         * @param key AES-256 key
         * @param lastIv 96-bit IV below the first acceptable IV
         * @param window largest acceptable forward IV increment
         */
        public Receiver(int spi, byte[] key, byte[] lastIv, long window) {
            super(GcmSecurityAssociation.Profile.TM, spi, key, lastIv, window);
        }
    }
}
