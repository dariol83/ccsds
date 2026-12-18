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

import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpFrameConfiguration;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.IntFunction;

/**
 * Delimits a USLP data unit exchanged with the coding sublayer. Frames are contiguous
 * and use one wire format per batch. Ordinary lengths come from the headers and
 * truncated lengths come from the managed VC configuration.
 */
public final class UslpFrameBatch {
    private final int maximumFrames;
    private final IntFunction<UslpFrameConfiguration> profiles;

    /**
     * @param maximumFrames managed maximum number of frames per coding data unit
     * @param profiles configuration lookup by spacecraft ID and VC ID, returning null for an unknown channel
     */
    public UslpFrameBatch(int maximumFrames, BiFunction<Integer, Integer, UslpFrameConfiguration> profiles) {
        this(maximumFrames, address -> profiles.apply((address >>> 12) & 0xFFFF, (address >>> 5) & 0x3F));
    }

    /**
     * @param maximumFrames managed maximum number of frames per coding data unit
     * @param profiles configuration lookup keyed by the first four header octets in network order
     */
    public UslpFrameBatch(int maximumFrames, IntFunction<UslpFrameConfiguration> profiles) {
        if (maximumFrames < 1) {
            throw new IllegalArgumentException("USLP batch limit must be positive");
        }
        this.maximumFrames = maximumFrames;
        this.profiles = Objects.requireNonNull(profiles, "profiles");
    }

    /**
     * Concatenates frame bytes without coding or fill.
     *
     * @param frames frames in transmission order
     * @return the coding sublayer data unit
     * @throws IllegalArgumentException if the batch is empty, oversized, mixed or has an invalid frame
     */
    public byte[] pack(List<UslpTransferFrame> frames) {
        if (frames.isEmpty() || frames.size() > maximumFrames) {
            throw new IllegalArgumentException("USLP batch size is outside its managed limit");
        }
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        boolean truncated = frames.get(0).isTruncated();
        for (UslpTransferFrame frame : frames) {
            checkType(truncated, frame.isTruncated());
            UslpFrameConfiguration profile = profileFor(ByteBuffer.wrap(frame.getFrame()).getInt());
            if (!new UslpTransferFrame(frame.getFrame(), profile).isValid()) {
                throw new IllegalArgumentException("Invalid USLP frame in the coding batch");
            }
            data.writeBytes(frame.getFrame());
        }
        return data.toByteArray();
    }

    /**
     * Splits decoded data and removes up to the supplied number of standard 0x55 fill octets.
     *
     * @param data decoded data unit
     * @param maximumFill maximum number of trailing fill octets allowed by the coding profile
     * @return validated transfer frames
     */
    public List<UslpTransferFrame> unpack(byte[] data, int maximumFill) {
        return unpack(data, data, maximumFill);
    }

    // BCH randomization is removed from data, but its trailing fill was added after randomization.
    List<UslpTransferFrame> unpack(byte[] data, byte[] fillSource, int maximumFill) {
        if (maximumFill < 0) {
            throw new IllegalArgumentException("Negative USLP coding fill limit");
        }
        List<UslpTransferFrame> frames = new ArrayList<>();
        int offset = 0;
        while (offset < data.length) {
            int remaining = data.length - offset;
            if (remaining <= maximumFill && isFill(fillSource, offset)) {
                break;
            }
            if (remaining < 4 || frames.size() == maximumFrames
                    || (Byte.toUnsignedInt(data[offset]) >>> 4) != UslpTransferFrame.VERSION) {
                throw new IllegalArgumentException("Invalid USLP coding data at octet " + offset);
            }
            int address = (Byte.toUnsignedInt(data[offset]) << 24) | (Byte.toUnsignedInt(data[offset + 1]) << 16)
                    | (Byte.toUnsignedInt(data[offset + 2]) << 8) | Byte.toUnsignedInt(data[offset + 3]);
            boolean truncated = (address & 1) != 0;
            if (!frames.isEmpty()) {
                checkType(frames.get(0).isTruncated(), truncated);
            }
            UslpFrameConfiguration profile = profileFor(address);
            int length;
            if (truncated) {
                length = profile.getTruncatedFrameLength();
            } else {
                if (remaining < 7) {
                    throw new IllegalArgumentException("Incomplete ordinary USLP header");
                }
                length = (Byte.toUnsignedInt(data[offset + 4]) << 8) + Byte.toUnsignedInt(data[offset + 5]) + 1;
            }
            if (length == 0 || length > remaining) {
                throw new IllegalArgumentException("Missing or incomplete USLP transfer frame");
            }
            UslpTransferFrame frame = new UslpTransferFrame(Arrays.copyOfRange(data, offset, offset + length), profile);
            if (!frame.isValid()) {
                throw new IllegalArgumentException("USLP FECF mismatch in coding batch");
            }
            frames.add(frame);
            offset += length;
        }
        if (frames.isEmpty()) {
            throw new IllegalArgumentException("Empty USLP coding batch");
        }
        return frames;
    }

    private UslpFrameConfiguration profileFor(int address) {
        UslpFrameConfiguration profile = profiles.apply(address);
        if (profile == null) {
            throw new IllegalArgumentException("Unmanaged USLP address: " + Integer.toHexString(address));
        }
        return profile;
    }

    private static void checkType(boolean expectedTruncated, boolean truncated) {
        if (expectedTruncated != truncated) {
            throw new IllegalArgumentException("Cannot mix truncated and ordinary USLP frames in one coding batch");
        }
    }

    private static boolean isFill(byte[] data, int offset) {
        for (int i = offset; i < data.length; i++) {
            if (data[i] != 0x55) {
                return false;
            }
        }
        return true;
    }
}
