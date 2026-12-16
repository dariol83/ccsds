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


package eu.dariolucia.ccsds.tmtc.datalink.channel.sender;

import eu.dariolucia.ccsds.tmtc.datalink.builder.UslpTransferFrameBuilder;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpFrameConfiguration;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame;

import java.util.Objects;

/**
 * Generates Only Idle Data frames on VC 63 for a fixed-length physical channel.
 * Keep one generator per stream so the Annex H pseudo-noise sequence is continuous.
 */
public final class UslpIdleFrameGenerator {
    private final UslpFrameConfiguration profile;
    private final int spacecraftId;
    private final boolean destination;
    private int shiftRegister = -1;
    private long nextCount;

    /**
     * @param profile fixed-length configuration for the idle VC
     * @param spacecraftId unsigned spacecraft ID
     * @param destination whether the spacecraft is the destination
     */
    public UslpIdleFrameGenerator(UslpFrameConfiguration profile, int spacecraftId, boolean destination) {
        this.profile = Objects.requireNonNull(profile, "profile");
        if (!profile.isFixedLength() || spacecraftId < 0 || spacecraftId > 0xFFFF) {
            throw new IllegalArgumentException("USLP idle frames require a fixed-length profile and valid spacecraft ID");
        }
        this.spacecraftId = spacecraftId;
        this.destination = destination;
    }

    /**
     * Generates an idle frame on MAP zero with the configured sequence-controlled counter width.
     *
     * @param insertZone Insert Service bytes, empty when absent
     * @param ocf OCF contents, null when absent
     * @return the idle transfer frame
     */
    public UslpTransferFrame generate(byte[] insertZone, byte[] ocf) {
        int width = profile.getFrameCountLength(false);
        UslpTransferFrameBuilder builder = new UslpTransferFrameBuilder(profile)
                .setAddress(spacecraftId, destination, 63, 0)
                .setSequence(false, false, width == 0 ? -1 : nextCount)
                .setInsertZone(insertZone).setOcf(ocf);
        byte[] zone = new byte[builder.getFreeUserDataLength()];
        int register = shiftRegister;
        for (int i = 0; i < zone.length; i++) {
            int value = 0;
            for (int j = 0; j < 8; j++) {
                value = (value << 1) | (register & 1);
                // Annex H Fibonacci form, with D1 in bit 31 and D32 in bit 0.
                int feedback = ((register >>> 31) ^ (register >>> 30) ^ (register >>> 10) ^ register) & 1;
                register = (register >>> 1) | (feedback << 31);
            }
            zone[i] = (byte) value;
        }
        UslpTransferFrame frame = builder
                .setDataZone(UslpTransferFrame.ConstructionRule.ACCESS_START, 31, zone.length - 1, zone).build();
        shiftRegister = register;
        nextCount = (nextCount + 1) & ((1L << (8 * width)) - 1);
        return frame;
    }
}
