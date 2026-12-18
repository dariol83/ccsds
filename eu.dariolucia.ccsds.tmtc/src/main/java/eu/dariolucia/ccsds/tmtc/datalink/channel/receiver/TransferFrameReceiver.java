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


package eu.dariolucia.ccsds.tmtc.datalink.channel.receiver;

import eu.dariolucia.ccsds.tmtc.datalink.pdu.AbstractTransferFrame;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Delivers frame-level service indications for one frame type on a physical link.
 * Each spacecraft can deliver whole frames at the master channel or route them
 * by VC ID. Insert Zone and OCF indications are delivered before routing,
 * including for idle frames. Use one instance per frame type and link direction.
 * Instances are intended for serial use.
 *
 * @param <F> the managed transfer frame type
 */
public class TransferFrameReceiver<F extends AbstractTransferFrame> implements Consumer<F> {

    private final Map<Integer, Consumer<? super F>> masterOutputs = new HashMap<>();
    private final Map<Integer, Map<Integer, Consumer<? super F>>> virtualOutputs = new HashMap<>();
    private BiConsumer<? super F, byte[]> insertOutput;
    private BiConsumer<? super F, byte[]> ocfOutput;

    /**
     * Registers a whole-frame consumer for one master channel.
     *
     * @param spacecraftId unsigned spacecraft ID
     * @param output user of the Master Channel Frame service
     * @throws IllegalArgumentException if the address is invalid or the master channel already has a route
     */
    public void registerMasterChannel(int spacecraftId, Consumer<? super F> output) {
        checkSpacecraftId(spacecraftId);
        if (virtualOutputs.containsKey(spacecraftId)) {
            throw new IllegalArgumentException("The master channel already routes by VC");
        }
        if (masterOutputs.putIfAbsent(spacecraftId, Objects.requireNonNull(output, "output")) != null) {
            throw new IllegalArgumentException("The master channel already delivers whole frames");
        }
    }

    /**
     * Registers a whole-frame consumer or a payload receiver on a virtual channel.
     *
     * @param spacecraftId unsigned spacecraft ID
     * @param virtualChannelId unsigned VC ID
     * @param output receiver of the selected frames
     * @throws IllegalArgumentException if the address is invalid, the master channel already delivers
     *                                  whole frames, or the VC already has a route
     */
    public void registerVirtualChannel(int spacecraftId, int virtualChannelId, Consumer<? super F> output) {
        checkSpacecraftId(spacecraftId);
        if (virtualChannelId < 0 || virtualChannelId > 63) {
            throw new IllegalArgumentException("Invalid virtual channel ID: " + virtualChannelId);
        }
        if (masterOutputs.containsKey(spacecraftId)) {
            throw new IllegalArgumentException("The master channel already delivers whole frames");
        }
        Objects.requireNonNull(output, "output");
        Map<Integer, Consumer<? super F>> channels = virtualOutputs.computeIfAbsent(spacecraftId, id -> new HashMap<>());
        if (channels.putIfAbsent(virtualChannelId, output) != null) {
            throw new IllegalArgumentException("The virtual channel already has a receiver");
        }
    }

    private static void checkSpacecraftId(int spacecraftId) {
        if (spacecraftId < 0 || spacecraftId > 0xFFFF) {
            throw new IllegalArgumentException("Invalid spacecraft ID: " + spacecraftId);
        }
    }

    /** @param output consumer of the frame and its Insert Zone, or null to disable */
    public void setInsertOutput(BiConsumer<? super F, byte[]> output) {
        insertOutput = output;
    }

    /** @param output consumer of the frame and its OCF, or null to disable */
    public void setOcfOutput(BiConsumer<? super F, byte[]> output) {
        ocfOutput = output;
    }

    /**
     * Delivers the available frame-level fields and routes the frame to its
     * registered consumer. Idle frames deliver their fields only. Frame
     * eligibility uses {@link AbstractTransferFrame#isValid()}.
     *
     * @param frame decoded transfer frame
     */
    @Override
    public void accept(F frame) {
        if (!frame.isValid()) {
            return;
        }
        if (insertOutput != null && frame.getInsertZoneLength() > 0) {
            insertOutput.accept(frame, frame.getInsertZoneCopy());
        }
        if (ocfOutput != null && frame.isOcfPresent()) {
            ocfOutput.accept(frame, frame.getOcfCopy());
        }
        if (!frame.isIdleFrame()) {
            int spacecraftId = frame.getSpacecraftId();
            Consumer<? super F> output = masterOutputs.get(spacecraftId);
            if (output == null) {
                Map<Integer, Consumer<? super F>> channels = virtualOutputs.get(spacecraftId);
                if (channels != null) {
                    output = channels.get((int) frame.getVirtualChannelId());
                }
            }
            if (output != null) {
                output.accept(frame);
            }
        }
    }
}
