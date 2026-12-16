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

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Common frame input and packet output for a virtual channel. Implementations
 * define which frames they accept and how they extract and reconstruct packets.
 * Supply frames serially in link order.
 *
 * @param <T> the protocol's transfer frame type
 */
public abstract class AbstractVirtualChannelReceiver<T extends AbstractTransferFrame> implements Consumer<T> {

    private final int virtualChannelId;
    private final List<IVirtualChannelReceiverOutput> listeners = new CopyOnWriteArrayList<>();

    /**
     * @param virtualChannelId the virtual channel identifier
     */
    protected AbstractVirtualChannelReceiver(int virtualChannelId) {
        this.virtualChannelId = virtualChannelId;
    }

    /** @return the configured virtual channel identifier */
    public final int getVirtualChannelId() {
        return virtualChannelId;
    }

    /** @param listener the receiver output to register */
    public final void register(IVirtualChannelReceiverOutput listener) {
        listeners.add(Objects.requireNonNull(listener, "listener"));
    }

    /** @param listener the receiver output to deregister */
    public final void deregister(IVirtualChannelReceiverOutput listener) {
        listeners.remove(listener);
    }

    /** @param notification the callback to dispatch to each registered output */
    protected final void notifyListeners(Consumer<IVirtualChannelReceiverOutput> notification) {
        listeners.forEach(notification);
    }

    /** @param frame the received frame */
    protected final void notifyTransferFrameReceived(T frame) {
        notifyListeners(o -> o.transferFrameReceived(this, frame));
    }

    /**
     * @param firstFrame the frame where the packet started
     * @param packet the extracted Space Packet
     * @param qualityIndicator whether extraction was complete
     * @param gaps the missing ranges in the packet
     */
    protected final void notifySpacePacketExtracted(T firstFrame, byte[] packet, boolean qualityIndicator, List<PacketGap> gaps) {
        notifyListeners(o -> o.spacePacketExtracted(this, firstFrame, packet, qualityIndicator, gaps));
    }

    /**
     * @param firstFrame the frame where the packet started
     * @param packet the extracted Encapsulation Packet
     * @param qualityIndicator whether extraction was complete
     * @param gaps the missing ranges in the packet
     */
    protected final void notifyEncapsulationPacketExtracted(T firstFrame, byte[] packet, boolean qualityIndicator, List<PacketGap> gaps) {
        notifyListeners(o -> o.encapsulationPacketExtracted(this, firstFrame, packet, qualityIndicator, gaps));
    }

    /**
     * @param frame the decoded frame to process
     */
    @Override
    public void accept(T frame) {
        processFrame(frame);
    }

    /**
     * Processes a frame and emits any packets extracted from it.
     *
     * @param frame the decoded frame to process
     */
    public abstract void processFrame(T frame);
}
