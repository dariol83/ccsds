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


package eu.dariolucia.ccsds.tmtc.coding;

import eu.dariolucia.ccsds.tmtc.algorithm.BchCltuAlgorithm;
import eu.dariolucia.ccsds.tmtc.algorithm.RandomizerAlgorithm;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Encodes and decodes a managed USLP batch in one standard BCH CLTU.
 * Optional randomization runs once across the batch and fill is added afterwards.
 */
public final class UslpCltuCodec {
    private static final int MAXIMUM_FILL = 6;
    private final UslpFrameBatch batch;
    private final boolean randomized;
    private final BchCltuAlgorithm coding = new BchCltuAlgorithm();

    /**
     * @param batch managed frame batch configuration
     * @param randomized whether the BCH profile randomizes the data unit
     */
    public UslpCltuCodec(UslpFrameBatch batch, boolean randomized) {
        this.batch = Objects.requireNonNull(batch, "batch");
        this.randomized = randomized;
    }

    /**
     * @param frames frames in transmission order
     * @return one BCH CLTU
     */
    public byte[] encode(List<UslpTransferFrame> frames) {
        byte[] payload = batch.pack(frames);
        if (randomized) {
            RandomizerAlgorithm.randomizeFrameCltu(payload);
        }
        return coding.encodeCltu(payload);
    }

    /**
     * @param cltu one complete BCH CLTU
     * @return all validated frames in transmission order
     * @throws IllegalArgumentException if the CLTU coding or any framed contents are invalid
     */
    public List<UslpTransferFrame> decode(byte[] cltu) {
        // Standard BCH framing has ten sync/tail octets and at least one eight-octet block.
        if (cltu.length < 18 || (cltu.length - 10) % 8 != 0) {
            throw new IllegalArgumentException("Invalid BCH CLTU length");
        }
        byte[] wire = coding.decodeCltu(cltu);
        // The existing decoder strips parity. Re-encoding checks each block without changing that API.
        if (!Arrays.equals(cltu, coding.encodeCltu(wire))) {
            throw new IllegalArgumentException("Invalid BCH parity in USLP CLTU");
        }
        if (!randomized) {
            return batch.unpack(wire, MAXIMUM_FILL);
        }
        byte[] data = wire.clone();
        RandomizerAlgorithm.randomizeFrameCltu(data);
        return batch.unpack(data, wire, MAXIMUM_FILL);
    }
}
