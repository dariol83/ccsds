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

import eu.dariolucia.ccsds.tmtc.datalink.builder.AosTransferFrameBuilder;
import eu.dariolucia.ccsds.tmtc.datalink.builder.TcTransferFrameBuilder;
import eu.dariolucia.ccsds.tmtc.datalink.builder.TmTransferFrameBuilder;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.AosTransferFrame;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.TcTransferFrame;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.TmTransferFrame;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TransferFrameReceiverTest {

    @Test
    void routesTcFramesWithTheSameVcidBySpacecraft() {
        TcTransferFrame first = tcFrame(7);
        TcTransferFrame second = tcFrame(8);
        TransferFrameReceiver<TcTransferFrame> receiver = new TransferFrameReceiver<>();
        List<TcTransferFrame> master = new ArrayList<>();
        List<TcTransferFrame> virtual = new ArrayList<>();
        receiver.registerMasterChannel(7, master::add);
        receiver.registerVirtualChannel(8, first.getVirtualChannelId(), virtual::add);
        receiver.setInsertOutput((frame, insert) -> fail("TC has no Insert Zone"));
        receiver.setOcfOutput((frame, ocf) -> fail("TC has no OCF"));

        receiver.accept(first);
        receiver.accept(second);
        receiver.accept(tcFrame(9));

        assertEquals(List.of(first), master);
        assertEquals(List.of(second), virtual);
        assertThrows(IllegalArgumentException.class, () -> receiver.registerVirtualChannel(7, 3, virtual::add));
        assertThrows(IllegalArgumentException.class, () -> receiver.registerMasterChannel(8, master::add));
        assertThrows(IllegalArgumentException.class, () -> receiver.registerVirtualChannel(8, 2, virtual::add));
    }

    @Test
    void deliversTmOcfBeforeTheFrame() {
        byte[] ocf = {1, 2, 3, 4};
        TmTransferFrameBuilder builder = TmTransferFrameBuilder.create(32, 0, true, true)
                .setSpacecraftId(7).setVirtualChannelId(2).setSegmentLengthIdentifier(3).setOcf(ocf);
        builder.addData(new byte[builder.getFreeUserDataLength()]);
        TmTransferFrame frame = builder.build();
        TransferFrameReceiver<TmTransferFrame> receiver = new TransferFrameReceiver<>();
        List<String> indications = new ArrayList<>();
        receiver.setInsertOutput((received, insert) -> fail("TM has no Insert Zone"));
        receiver.setOcfOutput((received, bytes) -> {
            assertSame(frame, received);
            assertArrayEquals(ocf, bytes);
            indications.add("ocf");
        });
        receiver.registerVirtualChannel(7, 2, received -> {
            assertSame(frame, received);
            indications.add("frame");
        });

        receiver.accept(frame);

        assertEquals(List.of("ocf", "frame"), indications);
    }

    @Test
    void deliversAosInsertDataOnlyWhenPresent() {
        byte[] insert = {42, 43};
        AosTransferFrame withInsert = aosFrame(insert);
        AosTransferFrame withoutInsert = aosFrame(new byte[0]);
        TransferFrameReceiver<AosTransferFrame> receiver = new TransferFrameReceiver<>();
        List<AosTransferFrame> frames = new ArrayList<>();
        List<AosTransferFrame> insertFrames = new ArrayList<>();
        receiver.registerVirtualChannel(7, 2, frames::add);
        receiver.setInsertOutput((frame, bytes) -> {
            assertArrayEquals(insert, bytes);
            insertFrames.add(frame);
        });

        receiver.accept(withInsert);
        receiver.accept(withoutInsert);

        assertEquals(List.of(withInsert, withoutInsert), frames);
        assertEquals(List.of(withInsert), insertFrames);
        assertThrows(IllegalStateException.class, withoutInsert::getInsertZoneCopy);
    }

    private static TcTransferFrame tcFrame(int spacecraftId) {
        TcTransferFrameBuilder builder = TcTransferFrameBuilder.create(true)
                .setSpacecraftId(spacecraftId).setVirtualChannelId(2);
        builder.addData(new byte[]{1});
        return builder.build();
    }

    private static AosTransferFrame aosFrame(byte[] insert) {
        AosTransferFrameBuilder builder = AosTransferFrameBuilder.create(32, true, insert.length,
                AosTransferFrame.UserDataType.VCA, false, true).setSpacecraftId(7).setVirtualChannelId(2);
        if (insert.length > 0) {
            builder.setInsertZone(insert);
        }
        builder.addData(new byte[builder.getFreeUserDataLength()]);
        return builder.build();
    }
}
