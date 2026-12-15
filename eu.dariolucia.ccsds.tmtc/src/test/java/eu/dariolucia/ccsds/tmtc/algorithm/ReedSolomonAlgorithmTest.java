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

package eu.dariolucia.ccsds.tmtc.algorithm;

import eu.dariolucia.ccsds.tmtc.coding.decoder.ReedSolomonDecoder;
import eu.dariolucia.ccsds.tmtc.util.StringUtil;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class ReedSolomonAlgorithmTest {

    private static final String testFrame = "07B11A15185F00000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000C6AC03A01250000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000C6AC03B01250000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000C6AC03C01250000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000C6AC03D0125000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000";
    private static final String encodedTestFrame = "07B11A15185F00000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000C6AC03A01250000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000C6AC03B01250000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000C6AC03C01250000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000C6AC03D0125000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000FAD47CE809B8EBA844984DFD7D37F544A7F62C75D0FF97937FFE5A5CD424B92D2ACCFF0AEFAB0977918FCBA0DBDD54E657DC0098CE8B95E0B6398D1AAA177FA134E866B4645EC4C9AD9365954549C85D6BD363F000DA9CC26E48F067EEDD1A859967FA1120F27484FF3CA64012391C76AA7C38AA19F11C4CF54C9EA3AD5B83AB09895E6F9BBB416B329C15E3CB9F4019D637081154E182A8ACA395ED45A267CE";

    @Test
    public void testFrameEncodingDecoding() {
        {
            byte[] cadu = StringUtil.toByteArray(encodedTestFrame);
            byte[] frame = StringUtil.toByteArray(testFrame);
            byte[] encoded = ReedSolomonAlgorithm.TM_255_223.encodeFrame(frame, 5);
            assertArrayEquals(cadu, encoded);

            byte[] decoded = ReedSolomonAlgorithm.TM_255_223.decodeFrame(encoded, 5, true);
            assertArrayEquals(frame, decoded);
        }
        {
            byte[] cadu = StringUtil.toByteArray(encodedTestFrame);
            byte[] frame = StringUtil.toByteArray(testFrame);
            byte[] encoded = ReedSolomonAlgorithm.TM_255_223.encodeFrame(frame, 5);
            assertArrayEquals(cadu, encoded);

            encoded[1200] = 0x00;

            byte[] decoded = ReedSolomonAlgorithm.TM_255_223.decodeFrame(encoded, 5, true);
            assertNull(decoded);
        }
    }

    @Test
    void correctsCodewordsThroughTheSymbolLimit() {
        checkCodewordCorrection(ReedSolomonAlgorithm.TM_255_223, 223, 16);
        checkCodewordCorrection(ReedSolomonAlgorithm.TM_255_239, 239, 8);
        // A shorter conventional-basis codeword with an odd number of parity symbols and first root zero.
        checkCodewordCorrection(new ReedSolomonAlgorithm(40, 51, 0x11D, 2, 0, false), 40, 5);
    }

    private void checkCodewordCorrection(ReedSolomonAlgorithm algorithm, int messageLength, int limit) {
        Random random = new Random(231);
        byte[] message = new byte[messageLength];
        random.nextBytes(message);
        byte[] codeword = algorithm.encodeCodeword(message);
        assertArrayEquals(message, algorithm.correctCodeword(codeword));

        for (int errors = 1; errors <= limit; errors++) {
            byte[] damaged = codeword.clone();
            // Always touch parity and, when there are at least two errors, the first message symbol.
            damaged[damaged.length - 1] ^= 0x39;
            if (errors >= 2) {
                damaged[0] ^= (byte) 0xB4;
            }
            boolean[] used = new boolean[damaged.length];
            used[0] = used[damaged.length - 1] = true;
            for (int i = 2; i < errors; i++) {
                int position;
                do {
                    position = random.nextInt(damaged.length);
                } while (used[position]);
                used[position] = true;
                damaged[position] ^= (byte) (1 + random.nextInt(255));
            }

            byte[] snapshot = damaged.clone();
            assertArrayEquals(message, algorithm.correctCodeword(damaged), "errors=" + errors);
            assertArrayEquals(snapshot, damaged);
            assertNull(algorithm.decodeCodeword(damaged, true));
            assertArrayEquals(Arrays.copyOf(snapshot, messageLength), algorithm.decodeCodeword(damaged, false));
        }
    }

    @Test
    void correctsKnownInterleavedFrameAndPreservesLegacyModes() {
        ReedSolomonAlgorithm algorithm = ReedSolomonAlgorithm.TM_255_223;
        byte[] frame = StringUtil.toByteArray(testFrame);
        byte[] cadu = StringUtil.toByteArray(encodedTestFrame);
        cadu[0] ^= 0x20;
        cadu[1] ^= 0x42;
        cadu[cadu.length - 1] ^= 0x55;
        byte[] snapshot = cadu.clone();

        assertArrayEquals(frame, ReedSolomonDecoder.withErrorCorrection(algorithm, 5).apply(cadu));
        assertArrayEquals(snapshot, cadu);
        assertNull(new ReedSolomonDecoder(algorithm, 5, true).apply(cadu));
        assertArrayEquals(Arrays.copyOf(snapshot, frame.length), new ReedSolomonDecoder(algorithm).apply(cadu));
    }

    @Test
    void correctsEachInterleavedCodewordAtItsOwnLimit() {
        ReedSolomonAlgorithm algorithm = ReedSolomonAlgorithm.TM_255_239;
        Random random = new Random(41);
        for (int depth : new int[]{1, 2, 3, 4, 5, 8}) {
            byte[] frame = new byte[239 * depth];
            random.nextBytes(frame);
            byte[] cadu = algorithm.encodeFrame(frame, depth);
            for (int lane = 0; lane < depth; lane++) {
                for (int symbol = 0; symbol < 7; symbol++) {
                    cadu[symbol * depth + lane] ^= (byte) (symbol + lane + 1);
                }
                cadu[254 * depth + lane] ^= (byte) (81 + lane);
            }
            assertArrayEquals(frame, algorithm.correctFrame(cadu, depth), "depth=" + depth);
        }
    }

    @Test
    void rejectsUncorrectableCodewordsAndInvalidLengths() {
        ReedSolomonAlgorithm algorithm = ReedSolomonAlgorithm.TM_255_239;
        byte[] cadu = algorithm.encodeFrame(new byte[239 * 2], 2);
        // Nine errors in one lane exceed its eight-symbol correction limit.
        for (int i = 0; i < 9; i++) {
            cadu[2 * i + 1] ^= (byte) (i + 1);
        }

        assertNull(ReedSolomonDecoder.withErrorCorrection(algorithm, 2).apply(cadu));
        assertThrows(IllegalArgumentException.class, () -> algorithm.correctFrame(cadu, 1));
        assertThrows(IllegalArgumentException.class, () -> algorithm.correctFrame(new byte[509], 2));
        assertThrows(IllegalArgumentException.class, () -> algorithm.correctCodeword(cadu));
    }

    @Test
    public void testEncodingSpeed() {
        {
            byte[] frame = StringUtil.toByteArray(testFrame);
            long time = System.currentTimeMillis();
            int encodedTimes = 0;
            for(int i = 0; i < 10000; ++i) {
                byte[] encoded = ReedSolomonAlgorithm.TM_255_223.encodeFrame(frame, 5);
                // Artificial counting...
                if(encoded != null) {
                    ++encodedTimes;
                }
            }
            long timeEnd = System.currentTimeMillis();
            double rate = ((double)encodedTimes/(double)(timeEnd - time))*1000;
            System.out.println("RS encoded frames: " + encodedTimes + ", encoding time: " + (timeEnd - time) + " ms, encoding speed: " + rate + " frames/sec");
            // Guarantee at least 1 mbps: at 1279 bytes per CADU, this means ca 100 frames per second
            assertTrue(rate > 100);
        }
    }

}