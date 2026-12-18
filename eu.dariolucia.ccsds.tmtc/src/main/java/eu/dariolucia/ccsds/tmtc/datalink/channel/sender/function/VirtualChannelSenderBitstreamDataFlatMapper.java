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

package eu.dariolucia.ccsds.tmtc.datalink.channel.sender.function;

import eu.dariolucia.ccsds.tmtc.datalink.channel.sender.AbstractTmTcAosVirtualChannelSender;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.AbstractTransferFrame;
import eu.dariolucia.ccsds.tmtc.transport.pdu.BitstreamData;

import java.util.function.Consumer;

/**
 * Flat mapper used to convert {@link BitstreamData}.
 *
 * @param <T> the destination frame type
 */
public class VirtualChannelSenderBitstreamDataFlatMapper<T extends AbstractTransferFrame> extends AbstractVirtualChannelSenderFlatMapper<T, BitstreamData> {

    private final Consumer<BitstreamData> dispatch;

    public VirtualChannelSenderBitstreamDataFlatMapper(AbstractTmTcAosVirtualChannelSender<T> sender) {
        super(sender);
        this.dispatch = sender::dispatch;
    }

    @Override
    protected void doDispatch(BitstreamData data) {
        dispatch.accept(data);
    }
}
