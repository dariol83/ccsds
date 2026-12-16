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
import eu.dariolucia.ccsds.tmtc.transport.pdu.IPacket;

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

    /** Receives a packet and the frame in which that packet started. */
    @FunctionalInterface
    public interface PacketListener<T extends AbstractTransferFrame> {
        /**
         * @param firstFrame the frame carrying the first byte of the packet
         * @param packet the extracted packet, including its protocol-specific quality indicator
         */
        void packetExtracted(T firstFrame, IPacket packet);
    }

    private final int virtualChannelId;
    private final List<PacketListener<T>> packetListeners = new CopyOnWriteArrayList<>();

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

    /** @param listener the listener to add */
    public final void addPacketListener(PacketListener<T> listener) {
        packetListeners.add(Objects.requireNonNull(listener, "listener"));
    }

    /** @param listener the listener to remove */
    public final void removePacketListener(PacketListener<T> listener) {
        packetListeners.remove(listener);
    }

    /** @return whether any listeners are registered for common packet output */
    protected final boolean hasPacketListeners() {
        return !packetListeners.isEmpty();
    }

    /**
     * @param firstFrame the frame where the packet started
     * @param packet the extracted packet
     */
    protected final void notifyPacketExtracted(T firstFrame, IPacket packet) {
        packetListeners.forEach(listener -> listener.packetExtracted(firstFrame, packet));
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
