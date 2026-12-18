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

/**
 * Managed layout and reconstruction operations for a concrete transfer frame.
 *
 * @param <F> concrete frame type
 */
public interface TransferFrameLayout<F extends AbstractTransferFrame> {
    /** @return the start of the frame data field */
    int getDataFieldStart();

    /** @return the length of the frame data field in the managed layout */
    int getDataFieldLength();

    /** @return the managed security header length */
    int getSecurityHeaderLength();

    /** @return the managed security trailer length */
    int getSecurityTrailerLength();

    /**
     * Rebuilds the frame from replacement bytes using the same managed layout.
     *
     * @param wire replacement frame bytes
     * @return the rebuilt frame with the original annotations
     */
    F withWireImage(byte[] wire);

    /**
     * Rebuilds a local frame whose data field has been decoded. Frame formats
     * supporting a shorter logical plaintext field may override this method.
     *
     * @param wire replacement frame bytes with plaintext and finalized FECF
     * @param plaintextLength number of decoded data field octets
     * @return the local plaintext frame
     */
    default F withDecodedWireImage(byte[] wire, int plaintextLength) {
        if (plaintextLength != getDataFieldLength()) {
            throw new IllegalArgumentException("Plaintext length disagrees with the managed frame layout");
        }
        return withWireImage(wire);
    }
}
