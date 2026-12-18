/*
 *   Copyright (c) 2019 Dario Lucia (https://www.dariolucia.eu)
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package eu.dariolucia.ccsds.tmtc.cop1.farm;

import eu.dariolucia.ccsds.tmtc.datalink.pdu.AbstractCop1TransferFrame;

/**
 * Listener interface for FARM status.
 */
public interface IFarmObserver {

    /**
     * Provide a status report of the internal FARM engine status.
     *
     * @param engine the FARM engine
     * @param status the FARM status
     */
    void statusReport(FarmEngine engine, FarmStatus status);

    /**
     * Reports failure in the downstream consumer of an accepted frame.
     * Called on the delivery thread. The CLCW reflects FARM acceptance,
     * and delivery continues with subsequent frames.
     *
     * @param engine the reporting FARM
     * @param frame accepted frame whose delivery failed
     * @param cause exception from the downstream consumer
     */
    default void deliveryFailed(FarmEngine engine, AbstractCop1TransferFrame frame, RuntimeException cause) {
        // Optional callback.
    }

}
