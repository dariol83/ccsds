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

package eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.function;

import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.AbstractTmTcAosVirtualChannelReceiver;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.AbstractVirtualChannelReceiver;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.IVirtualChannelReceiverOutput;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.AbstractTransferFrame;
import eu.dariolucia.ccsds.tmtc.transport.pdu.SpacePacket;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * This abstract class allows, when subclassed, to use a virtual channel as a {@link Function} object, converting a stream
 * of transfer frames, derived from {@link AbstractTransferFrame}, into a different object, e.g list of {@link SpacePacket},
 * {@link eu.dariolucia.ccsds.tmtc.transport.pdu.BitstreamData} or byte[], depending on the virtual channel access mode.
 *
 * When the use of the mapper is over, the method dispose() shall be called to deregister the mapper from the
 * virtual channel.
 *
 * @param <T> the specific frame class
 * @param <K> the specific output
 */
public abstract class AbstractVirtualChannelReceiverMapper<T extends AbstractTransferFrame, K> implements Function<T, K>, IVirtualChannelReceiverOutput {

    private final AbstractTmTcAosVirtualChannelReceiver<T> virtualChannel;
    private volatile boolean disposed = false;
    protected AtomicReference<K> data = null;

    public AbstractVirtualChannelReceiverMapper(AbstractTmTcAosVirtualChannelReceiver<T> virtualChannel) {
        this.virtualChannel = virtualChannel;
        this.virtualChannel.register(this);
        this.data = new AtomicReference<>();
    }

    public int getVirtualChannelId() {
        return this.virtualChannel.getVirtualChannelId();
    }

    @Override
    public K apply(T t) {
        if(this.disposed) {
            throw new IllegalStateException("Virtual channel mapper disposed");
        }
        this.data.set(createEmptyData());
        this.virtualChannel.processFrame(t);
        return data.get();
    }

    protected abstract K createEmptyData();

    public void dispose() {
        this.virtualChannel.deregister(this);
        this.disposed = true;
    }

    @Override
    public void transferFrameReceived(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame receivedFrame) {
        // Not used
    }

    @Override
    public void spacePacketExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame firstFrame, byte[] packet, boolean qualityIndicator) {
        // Not used
    }

    @Override
    public void dataExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame frame, byte[] data) {
        // Not used
    }

    @Override
    public void bitstreamExtracted(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame frame, byte[] data, int numBits) {
        // Not used
    }

    @Override
    public void gapDetected(AbstractVirtualChannelReceiver<?> vc, int expectedVc, int receivedVc, int missingFrames) {
        // Not used
    }
}
