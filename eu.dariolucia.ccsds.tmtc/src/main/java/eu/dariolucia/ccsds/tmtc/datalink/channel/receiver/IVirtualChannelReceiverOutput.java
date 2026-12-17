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
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame;
import eu.dariolucia.ccsds.tmtc.datalink.security.UslpSecurityAssociation;

import java.util.List;

/**
 * Receives events from a virtual channel. TM, TC, AOS and USLP publish frames and packets
 * through the same callbacks. Other callbacks are used when supported by the receiver.
 */
public interface IVirtualChannelReceiverOutput {

    /**
     * This method signals the reception of the provided transfer frame from the provided virtual channel.
     *
     * @param vc The virtual channel that received the frame
     * @param receivedFrame The received frame
     */
    default void transferFrameReceived(AbstractVirtualChannelReceiver<?> vc, AbstractTransferFrame receivedFrame) {
        // None
    }

    /**
     * This method signals the extraction of the provided space packet, including the first frame, from the provided virtual channel.
     *
     * @param vc the virtual channel that extracted the packet
     * @param firstFrame the frame containing the first part of the packet
     * @param packet the extracted space packet
     * @param qualityIndicator true if the packet has been fully extracted, false if there were problems (frame gap, packet overlap)
     */
    default void spacePacketExtracted(AbstractVirtualChannelReceiver<?> vc,AbstractTransferFrame firstFrame, byte[] packet, boolean qualityIndicator) {
        // None
    }

    /**
     * This method signals the extraction of the provided space packet, including the first frame, from the provided virtual channel.
     *
     * @param vc the virtual channel that extracted the packet
     * @param firstFrame the frame containing the first part of the packet
     * @param packet the extracted space packet
     * @param qualityIndicator true if the packet has been fully extracted, false if there were problems (frame gap, packet overlap)
     * @param gaps the missing ranges in the packet, potentially with unknown length
     */
    default void spacePacketExtracted(AbstractVirtualChannelReceiver<?> vc,AbstractTransferFrame firstFrame, byte[] packet, boolean qualityIndicator, List<PacketGap> gaps) {
        // for backward compatibility
        spacePacketExtracted(vc, firstFrame, packet, qualityIndicator);
    }

    /**
     * This method signals the extraction of the provided encapsulation packet, including the first frame, from the provided virtual channel.
     *
     * @param vc the virtual channel that extracted the packet
     * @param firstFrame the frame containing the first part of the packet
     * @param packet the extracted space packet
     * @param qualityIndicator true if the packet has been fully extracted, false if there were problems (frame gap, packet overlap)
     */
    default void encapsulationPacketExtracted(AbstractVirtualChannelReceiver<?> vc,AbstractTransferFrame firstFrame, byte[] packet, boolean qualityIndicator) {
        // None
    }

    /**
     * This method signals the extraction of the provided encapsulation packet, including the first frame, from the provided virtual channel.
     *
     * @param vc the virtual channel that extracted the packet
     * @param firstFrame the frame containing the first part of the packet
     * @param packet the extracted space packet
     * @param qualityIndicator true if the packet has been fully extracted, false if there were problems (frame gap, packet overlap)
     * @param gaps the missing ranges in the packet, potentially with unknown length
     */
    default void encapsulationPacketExtracted(AbstractVirtualChannelReceiver<?> vc,AbstractTransferFrame firstFrame, byte[] packet, boolean qualityIndicator, List<PacketGap> gaps) {
        // for backward compatibility
        encapsulationPacketExtracted(vc, firstFrame, packet, qualityIndicator);
    }

    /**
     * This method signals the reception of the provided user data from the provided virtual channel.
     *
     * @param vc the virtual channel that extracted the user data
     * @param frame the frame containing the user data
     * @param data the user data
     */
    default void dataExtracted(AbstractVirtualChannelReceiver<?> vc,AbstractTransferFrame frame, byte[] data) {
        // None
    }

    /**
     * This method signals the reception of the provided user data from the provided virtual channel, with the information
     * related to the number of missing bytes, if a gap is detected.
     *
     * @param vc the virtual channel that extracted the user data
     * @param frame the frame containing the user data
     * @param data the user data
     * @param missingBytes the number of bytes missed from the same virtual channel, due to frame gaps
     */
    default void dataExtracted(AbstractVirtualChannelReceiver<?> vc,AbstractTransferFrame frame, byte[] data, int missingBytes) {
        // for backward compatibility
        dataExtracted(vc, frame, data);
    }

    /**
     * This method signals the reception of the provided bit data from the provided virtual channel.
     *
     * @param vc the virtual channel that extracted the bit data
     * @param frame the frame containing the bit data
     * @param data the bit data
     * @param numBits the number of valid bits in the bit data
     */
    default void bitstreamExtracted(AbstractVirtualChannelReceiver<?> vc,AbstractTransferFrame frame, byte[] data, int numBits) {
        // None
    }

    /**
     * This method signals the reception of the provided bit data from the provided virtual channel.
     *
     * @param vc the virtual channel that extracted the bit data
     * @param frame the frame containing the bit data
     * @param data the bit data
     * @param numBits the number of valid bits in the bit data
     * @param missingBytes the number of bytes missed from the same virtual channel, due to frame gaps
     */
    default void bitstreamExtracted(AbstractVirtualChannelReceiver<?> vc,AbstractTransferFrame frame, byte[] data, int numBits, int missingBytes) {
        // for backward compatibility
        bitstreamExtracted(vc, frame, data, numBits);
    }

    /**
     * This method signals the identification of a frame gap.
     *
     * @param vc the virtual channel that identified the gap
     * @param expectedVc the expected VC counter, or -1 if unknown
     * @param receivedVc the received VC counter, or -1 if absent
     * @param missingFrames the computed number of missing frames, or -1 if unknown
     */
    default void gapDetected(AbstractVirtualChannelReceiver<?> vc,int expectedVc, int receivedVc, int missingFrames) {
        // None
    }

    /**
     * Signals a continuity gap in a channel with wide counters, or a packet
     * reconstruction interruption for which the missing frame count is unknown.
     * By default this forwards to the integer callback, using -1 for any value
     * that cannot be represented there.
     *
     * @param vc the virtual channel that identified the gap
     * @param expectedVc the expected VC counter, or -1 if unknown
     * @param receivedVc the received VC counter, or -1 if absent
     * @param missingFrames the number of missing frames, or -1 if unknown
     */
    default void gapDetected(AbstractVirtualChannelReceiver<?> vc, long expectedVc, long receivedVc, long missingFrames) {
        gapDetected(vc, narrowGapValue(expectedVc), narrowGapValue(receivedVc), narrowGapValue(missingFrames));
    }

    /**
     * Delivers one complete USLP VC or MAP Access SDU.
     *
     * @param vc the receiver that extracted the SDU
     * @param firstFrame the frame with the first SDU octet, including the MAP ID and QoS
     * @param sdu the extracted SDU without fill
     */
    default void accessSduExtracted(AbstractVirtualChannelReceiver<?> vc, UslpTransferFrame firstFrame, byte[] sdu) {
        // None
    }

    /**
     * Delivers one USLP MAP Octet Stream chunk. Loss is reported separately through the gap callback.
     *
     * @param vc the receiver that extracted the octets
     * @param frame the frame carrying the octets, including the MAP ID and QoS
     * @param octets the octets in transmission order
     */
    default void octetStreamDataExtracted(AbstractVirtualChannelReceiver<?> vc, UslpTransferFrame frame, byte[] octets) {
        // None
    }

    /**
     * Signals that SDLS rejected a frame. The receiver discards it before updating
     * continuity or extracting user data. Subsequent authenticated frames can report a gap.
     *
     * @param vc the receiver that rejected the frame
     * @param frame the received wire frame
     * @param reason the verification failure
     */
    default void sdlsFrameRejected(AbstractVirtualChannelReceiver<?> vc, UslpTransferFrame frame,
                                   UslpSecurityAssociation.Failure reason) {
        // None
    }

    private static int narrowGapValue(long value) {
        return value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE ? (int) value : -1;
    }

}
