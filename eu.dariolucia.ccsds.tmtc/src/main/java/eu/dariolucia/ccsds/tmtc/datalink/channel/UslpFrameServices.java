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

import eu.dariolucia.ccsds.tmtc.algorithm.Crc16Algorithm;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpFrameConfiguration;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Frame-level USLP service endpoints for one physical link. Insert and OCF consumers
 * receive their fields from valid frames before routing, including Only Idle Data
 * frames. Each master channel can deliver whole frames or route by VC ID.
 */
public final class UslpFrameServices implements Consumer<UslpTransferFrame> {
    private final Map<Integer, Consumer<UslpTransferFrame>> masterOutputs = new HashMap<>();
    private final Map<Integer, Consumer<UslpTransferFrame>> virtualOutputs = new HashMap<>();
    private BiConsumer<UslpTransferFrame, byte[]> insertOutput;
    private BiConsumer<UslpTransferFrame, byte[]> ocfOutput;

    /**
     * @param spacecraftId the master channel's unsigned spacecraft ID
     * @param output user of the Master Channel Frame service
     */
    public void registerMasterChannel(int spacecraftId, Consumer<UslpTransferFrame> output) {
        checkAddress(spacecraftId, 0);
        if (virtualOutputs.keySet().stream().anyMatch(key -> (key >>> 6) == spacecraftId)) {
            throw new IllegalArgumentException("USLP master channel already routes by VC");
        }
        register(masterOutputs, spacecraftId, output);
    }

    /**
     * Registers a Virtual Channel Frame user or a VC service receiver on the physical link.
     *
     * @param spacecraftId the master channel's unsigned spacecraft ID
     * @param virtualChannelId the user VC ID
     * @param output receiver of the selected frames
     */
    public void registerVirtualChannel(int spacecraftId, int virtualChannelId, Consumer<UslpTransferFrame> output) {
        checkAddress(spacecraftId, virtualChannelId);
        if (masterOutputs.containsKey(spacecraftId)) {
            throw new IllegalArgumentException("USLP master channel already delivers whole frames");
        }
        register(virtualOutputs, (spacecraftId << 6) | virtualChannelId, output);
    }

    private static void register(Map<Integer, Consumer<UslpTransferFrame>> outputs, int address,
                                 Consumer<UslpTransferFrame> output) {
        if (outputs.putIfAbsent(address, Objects.requireNonNull(output, "output")) != null) {
            throw new IllegalArgumentException("USLP frame service already registered for address " + address);
        }
    }

    private static void checkAddress(int spacecraftId, int virtualChannelId) {
        if (spacecraftId < 0 || spacecraftId > 0xFFFF || virtualChannelId < 0 || virtualChannelId > 62) {
            throw new IllegalArgumentException("Invalid USLP frame service address");
        }
    }

    /** @param output Insert Service consumer receiving the frame context and Insert SDU, or null to disable */
    public void setInsertOutput(BiConsumer<UslpTransferFrame, byte[]> output) {
        insertOutput = output;
    }

    /** @param output OCF Service consumer receiving the frame context and OCF SDU, or null to disable */
    public void setOcfOutput(BiConsumer<UslpTransferFrame, byte[]> output) {
        ocfOutput = output;
    }

    /**
     * Delivers validated Frame, Insert and OCF indications from the physical link.
     *
     * @param frame decoded USLP frame
     */
    @Override
    public void accept(UslpTransferFrame frame) {
        if (!frame.isValid()) {
            return;
        }
        if (insertOutput != null) {
            byte[] insertZone = frame.getInsertZoneCopy();
            if (insertZone.length != 0) {
                insertOutput.accept(frame, insertZone);
            }
        }
        if (ocfOutput != null && frame.isOcfPresent()) {
            ocfOutput.accept(frame, frame.getOcfCopy());
        }
        if (!frame.isIdleFrame()) {
            int spacecraftId = frame.getSpacecraftId();
            Consumer<UslpTransferFrame> output = masterOutputs.get(spacecraftId);
            if (output == null) {
                output = virtualOutputs.get((spacecraftId << 6) | frame.getVirtualChannelId());
            }
            if (output != null) {
                output.accept(frame);
            }
        }
    }

    /**
     * Completes an externally formatted Master Channel Frame Service SDU.
     * The submitted frame's own OCF is preserved.
     *
     * @param frameData the formatted frame with managed fields reserved
     * @param profile the managed wire configuration
     * @param insertZone Insert Service bytes, empty when absent
     * @return the completed frame
     */
    public static UslpTransferFrame completeMasterChannelFrame(byte[] frameData, UslpFrameConfiguration profile,
                                                              byte[] insertZone) {
        return complete(frameData, profile, insertZone, null);
    }

    /**
     * Completes an externally formatted Virtual Channel Frame Service SDU.
     * Fixed-length submissions reserve any required OCF in the frame. An optional
     * OCF can be appended to a variable-length submission if it fits.
     *
     * @param frameData the formatted frame with managed fields reserved
     * @param profile the managed wire configuration
     * @param insertZone Insert Service bytes, empty when absent
     * @param ocf OCF Service bytes to insert, or null to retain the submitted OCF
     * @return the completed frame
     */
    public static UslpTransferFrame completeVirtualChannelFrame(byte[] frameData, UslpFrameConfiguration profile,
                                                               byte[] insertZone, byte[] ocf) {
        return complete(frameData, profile, insertZone, ocf);
    }

    private static UslpTransferFrame complete(byte[] frameData, UslpFrameConfiguration profile,
                                              byte[] insertZone, byte[] ocf) {
        UslpTransferFrame submitted = new UslpTransferFrame(frameData, profile);
        int insertLength = submitted.isTruncated() ? 0 : profile.getInsertZoneLength();
        if (insertZone.length != insertLength
                || (ocf != null && (ocf.length != 4 || profile.getOcfPolicy() == UslpFrameConfiguration.OcfPolicy.FORBIDDEN
                || submitted.isTruncated()))) {
            throw new IllegalArgumentException("USLP frame service fields disagree with the managed format");
        }
        boolean appendOcf = ocf != null && !submitted.isOcfPresent();
        int length = frameData.length + (appendOcf ? 4 : 0);
        if (length > profile.getFrameLengthLimit()) {
            throw new IllegalArgumentException("USLP frame service output exceeds the managed length");
        }
        byte[] completed = Arrays.copyOf(frameData, length);
        int insertStart = submitted.getDataFieldStart() - profile.getSecurityHeaderLength(submitted.isTruncated())
                - insertZone.length;
        System.arraycopy(insertZone, 0, completed, insertStart, insertZone.length);
        if (appendOcf) {
            completed[4] = (byte) ((length - 1) >>> 8);
            completed[5] = (byte) (length - 1);
            completed[6] |= 8;
        }
        if (ocf != null) {
            System.arraycopy(ocf, 0, completed, length - 4 - (submitted.isFecfPresent() ? 2 : 0), 4);
        }
        if (submitted.isFecfPresent()) {
            short crc = Crc16Algorithm.getCrc16(completed, 0, length - 2);
            completed[length - 2] = (byte) (crc >>> 8);
            completed[length - 1] = (byte) crc;
        }
        return new UslpTransferFrame(completed, profile);
    }
}
