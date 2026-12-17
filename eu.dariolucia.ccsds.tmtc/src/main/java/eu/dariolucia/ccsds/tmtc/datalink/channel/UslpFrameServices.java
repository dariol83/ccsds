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


package eu.dariolucia.ccsds.tmtc.datalink.channel;

import eu.dariolucia.ccsds.tmtc.datalink.builder.UslpTransferFrameBuilder;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.TransferFrameReceiver;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpFrameConfiguration;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame;

import java.util.function.Consumer;

/**
 * Compatibility entry point for USLP frame services.
 *
 * @deprecated Use {@link TransferFrameReceiver} for reception and {@link UslpTransferFrameBuilder}
 *             for completion of externally formatted frames.
 */
@Deprecated
public final class UslpFrameServices extends TransferFrameReceiver<UslpTransferFrame> {

    @Override
    public void registerVirtualChannel(int spacecraftId, int virtualChannelId, Consumer<? super UslpTransferFrame> output) {
        if (virtualChannelId == 63) {
            throw new IllegalArgumentException("The USLP idle VC is reserved");
        }
        super.registerVirtualChannel(spacecraftId, virtualChannelId, output);
    }

    @Override
    public void accept(UslpTransferFrame frame) {
        super.accept(frame);
    }

    /**
     * @param frameData the formatted frame with managed fields reserved
     * @param profile the managed wire configuration
     * @param insertZone Insert Service bytes, empty when absent
     * @return the completed frame
     * @deprecated Use {@link UslpTransferFrameBuilder#completeMasterChannelFrame(byte[], UslpFrameConfiguration, byte[])}.
     */
    @Deprecated
    public static UslpTransferFrame completeMasterChannelFrame(byte[] frameData, UslpFrameConfiguration profile,
                                                              byte[] insertZone) {
        return UslpTransferFrameBuilder.completeMasterChannelFrame(frameData, profile, insertZone);
    }

    /**
     * @param frameData the formatted frame with managed fields reserved
     * @param profile the managed wire configuration
     * @param insertZone Insert Service bytes, empty when absent
     * @param ocf OCF Service bytes to insert, or null to retain the submitted OCF
     * @return the completed frame
     * @deprecated Use {@link UslpTransferFrameBuilder#completeVirtualChannelFrame(byte[], UslpFrameConfiguration, byte[], byte[])}.
     */
    @Deprecated
    public static UslpTransferFrame completeVirtualChannelFrame(byte[] frameData, UslpFrameConfiguration profile,
                                                               byte[] insertZone, byte[] ocf) {
        return UslpTransferFrameBuilder.completeVirtualChannelFrame(frameData, profile, insertZone, ocf);
    }
}
