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


package eu.dariolucia.ccsds.tmtc.datalink.pdu;

/**
 * Transfer frame with the classification and control information used by COP-1.
 */
public abstract class AbstractCop1TransferFrame extends AbstractTransferFrame {

    /** Frame types used by the COP-1 state machines. */
    public enum Cop1FrameType {
        /** Sequence-controlled data. */ AD,
        /** Expedited data. */ BD,
        /** Bypass control command. */ BC,
        /** Reserved type. */ RESERVED
    }

    /** Control commands recognized by FARM-1. */
    public enum Cop1ControlCommand {
        /** Clear lockout. */ UNLOCK,
        /** Set the next expected sequence number. */ SET_VR,
        /** Unrecognized or absent command. */ RESERVED
    }

    protected AbstractCop1TransferFrame(byte[] frame, boolean fecfPresent) {
        super(frame, fecfPresent);
    }

    /** @return the frame classification for COP-1 */
    public abstract Cop1FrameType getCop1FrameType();

    /** @return the decoded COP-1 control command */
    public abstract Cop1ControlCommand getCop1ControlCommand();

    /**
     * Decodes the COP-1 command octets. TC and USLP use the same command encoding.
     *
     * @param data buffer containing the command
     * @param offset start of the command
     * @param length length of the command without frame padding
     * @return the recognized command
     */
    protected static Cop1ControlCommand decodeCop1Command(byte[] data, int offset, int length) {
        if (length == 1 && data[offset] == 0) {
            return Cop1ControlCommand.UNLOCK;
        }
        if (length == 3 && data[offset] == (byte) 0x82 && data[offset + 1] == 0) {
            return Cop1ControlCommand.SET_VR;
        }
        return Cop1ControlCommand.RESERVED;
    }

    /** @return the unsigned Set V(R) operand when the command is SET_VR */
    public abstract short getSetVrValue();
}
