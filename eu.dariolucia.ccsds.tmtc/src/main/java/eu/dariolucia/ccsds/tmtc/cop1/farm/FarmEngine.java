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
import eu.dariolucia.ccsds.tmtc.datalink.pdu.TcTransferFrame;
import eu.dariolucia.ccsds.tmtc.ocf.builder.ClcwBuilder;
import eu.dariolucia.ccsds.tmtc.ocf.pdu.Clcw;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * This class implements the FARM side of the COP-1 protocol, as defined by CCSDS 232.1-B-2 Cor. 1.
 *
 * This class is thread-safe.
 */
public class FarmEngine implements Supplier<Clcw> {

    private static final System.Logger LOG = System.getLogger(FarmEngine.class.getName());

    /**
     * Annotation carrying the FARM sequence epoch on delivered AD frames after Set V(R).
     * The annotation is absent in the initial epoch. Downstream reassembly can use
     * an epoch change to recognize the start of a new sequence.
     */
    public static final String ANNOTATION_SEQUENCE_EPOCH = "##COP1_SEQUENCE_EPOCH";

    private long sequenceEpoch;

    private final int virtualChannelId;

    private final Consumer<AbstractCop1TransferFrame> output;
    private final Predicate<AbstractCop1TransferFrame> frameValidator;

    private final ExecutorService farmExecutor;

    private final ExecutorService highLevelExecutor;

    private volatile Thread confinementThread; // NOSONAR only used for thread equality

    private final BlockingQueue<AbstractCop1TransferFrame> framesToDeliver;

    private final List<IFarmObserver> observers = new CopyOnWriteArrayList<>();

    /**
     * This flag indicates whether the FARM shall behave as per 6.1.8.3.1 or as per 6.1.8.3.2.
     */
    private final boolean retransmissionAllowed;

    private final ClcwBuilder clcwBuilder;

    // ---------------------------------------------------------------------------------------------------------
    // FARM variables as per CCSDS 232.1-B-2 Cor. 1, section 6.1
    // ---------------------------------------------------------------------------------------------------------

    /**
     * This variable represents the state of FARM-1 for the specific Virtual Channel.
     */
    private AbstractFarmState state;

    /**
     * The Retransmit_Flag is set to '1' whenever the state machine knows that a Type-AD
     * Transfer Frame has been lost in transmission or has been discarded because there was no
     * buffer space available; otherwise, it is '0'.
     */
    private boolean retransmitFlag;

    /**
     * This variable is incremented whenever a valid Type-BD or Type-BC Transfer Frame arrives.
     */
    private long farmBCounter;

    /**
     * This variable records the value of N(S) expected to be seen in the next Type-AD Transfer
     * Frame on this Virtual Channel.
     */
    private int receiverFrameSequenceNumber; // V(R)

    private final int farmSlidingWindowWidth; // W

    private final LinkedHashSet<Integer> positiveWindow = new LinkedHashSet<>();
    private final LinkedHashSet<Integer> negativeWindow = new LinkedHashSet<>();

    // These variable must be immediately reflected in the next CLCW
    private volatile int statusField;
    private volatile boolean noBitLockFlag = true; // No bit lock at construction
    private volatile boolean noRfAvailableFlag = true; // No RF at construction
    private volatile int reservedSpare;

    /**
     * Constructor of the FARM engine.
     *
     * @param virtualChannelId the TC virtual channel ID controlled by this FARM entity
     * @param output the {@link Consumer} to which accepted TC frames shall be forwarded
     * @param retransmissionAllowed true if retransmission is allowed (ref. 6.1.8.2)
     * @param bufferSize number of TC frames that can be accomodated in the buffer for forwarding to higher procedure
     * @param farmSlidingWindowWidth width of the FARM sliding window
     * @param initialState the initial state of the FARM, can be null. In such case, the FARM starts in LOCKOUT (S3)
     * @param initialReceiverFrameSequenceNumber the initial V(R), typically 0
     */
    public FarmEngine(int virtualChannelId, Consumer<TcTransferFrame> output, boolean retransmissionAllowed,
                      int bufferSize, int farmSlidingWindowWidth, FarmState initialState, int initialReceiverFrameSequenceNumber) {
        this(virtualChannelId, frame -> output.accept((TcTransferFrame) frame), retransmissionAllowed, bufferSize,
                farmSlidingWindowWidth, initialState, initialReceiverFrameSequenceNumber, TcTransferFrame.class::isInstance);
    }

    /**
     * Creates a FARM with caller-managed frame admission and delivery.
     *
     * @param virtualChannelId virtual channel controlled by this FARM
     * @param output consumer of accepted user data frames
     * @param retransmissionAllowed true if retransmission is enabled
     * @param bufferSize capacity of the delivery buffer
     * @param farmSlidingWindowWidth width of the FARM sliding window
     * @param initialState initial FARM state, or null for lockout
     * @param initialReceiverFrameSequenceNumber initial next expected sequence number
     * @param frameValidator admission check applied before the state machine
     */
    public FarmEngine(int virtualChannelId, Consumer<AbstractCop1TransferFrame> output, boolean retransmissionAllowed,
                       int bufferSize, int farmSlidingWindowWidth, FarmState initialState,
                       int initialReceiverFrameSequenceNumber, Predicate<AbstractCop1TransferFrame> frameValidator) {
        if(retransmissionAllowed && (farmSlidingWindowWidth < 2 || farmSlidingWindowWidth > 254)) { // 6.1.8.2
            throw new IllegalArgumentException("If retransmission is allowed, farmSlidingWindowWidth must be within 2 and 254 (included)");
        }
        if(retransmissionAllowed && farmSlidingWindowWidth % 2 != 0) { // 6.1.8.2
            throw new IllegalArgumentException("If retransmission is allowed, farmSlidingWindowWidth must be an EVEN number");
        }
        if(!retransmissionAllowed && farmSlidingWindowWidth > 255) { // 6.1.8.3.2
            throw new IllegalArgumentException("If retransmission is not allowed, farmSlidingWindowWidth must not exceed 255");
        }
        this.output = output;
        this.frameValidator = frameValidator;
        this.virtualChannelId = virtualChannelId;
        this.retransmissionAllowed = retransmissionAllowed;
        this.farmSlidingWindowWidth = farmSlidingWindowWidth;
        this.farmExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            t.setName("FARM Entity Processor for VC " + virtualChannelId);
            FarmEngine.this.confinementThread = t;
            return t;
        });
        this.framesToDeliver = new ArrayBlockingQueue<>(bufferSize);
        this.highLevelExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            t.setName("FARM Entity High Level for VC " + virtualChannelId);
            return t;
        });
        this.highLevelExecutor.execute(this::deliverFrames);
        //
        switch (initialState == null ? FarmState.S3 : initialState) {
            case S1:
                this.state = new S1FarmState(this);
                break;
            case S2:
                this.state = new S2FarmState(this);
                break;
            default:
                this.state = new S3FarmState(this); // The FARM starts in Lockout state
                break;
        }
        this.receiverFrameSequenceNumber = initialReceiverFrameSequenceNumber % 256;
        if(this.receiverFrameSequenceNumber < 0) {
            this.receiverFrameSequenceNumber += 256;
        }
        // Prepare the builder
        this.clcwBuilder = ClcwBuilder.create().setVirtualChannelId(virtualChannelId);
        try {
            // Set the initial VR to 0
            this.farmExecutor.submit(() -> setVr(this.receiverFrameSequenceNumber)).get();
            // Generate the first CLCW state based on the initialised state
            this.farmExecutor.submit(this::processReport).get();
        } catch (InterruptedException | ExecutionException e) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("Exception while creating first CLCW during initialisation", e);
        }
    }

    /**
     * Register an {@link IFarmObserver} as listener to FARM state changes.
     *
     * @param observer the observer to register
     */
    public void register(IFarmObserver observer) {
        this.observers.add(observer);
    }

    /**
     * Deregister an {@link IFarmObserver} listener.
     *
     * @param observer the observer to deregister
     */
    public void deregister(IFarmObserver observer) {
        this.observers.remove(observer);
    }

    private void deliverFrames() {
        while(!highLevelExecutor.isShutdown()) {
            try {
                AbstractCop1TransferFrame frameToDeliver = this.framesToDeliver.take();
                try {
                    farmExecutor.execute(this::processBufferRelease);
                } catch (RejectedExecutionException e) {
                    if (farmExecutor.isShutdown()) {
                        return;
                    }
                    throw e;
                }
                if (!highLevelExecutor.isShutdown()) {
                    try {
                        output.accept(frameToDeliver);
                    } catch (RuntimeException e) {
                        reportDeliveryFailure(frameToDeliver, e);
                    }
                }
            } catch(InterruptedException e) {
                // Nothing, about to be disposed
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void reportDeliveryFailure(AbstractCop1TransferFrame frame, RuntimeException cause) {
        LOG.log(System.Logger.Level.WARNING, "COP-1 FARM delivery failed on VC " + virtualChannelId, cause);
        for (IFarmObserver observer : observers) {
            try {
                observer.deliveryFailed(this, frame, cause);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "COP-1 FARM delivery failure observer threw", e);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // FARM-1 public operations as per CCSDS definition for event injection
    // ---------------------------------------------------------------------------------------------------------

    /**
     * Signal the FARM that a new {@link AbstractCop1TransferFrame} arrived.
     *
     * @param frame the frame to be accepted
     */
    public void frameArrived(TcTransferFrame frame) {
        frameArrived((AbstractCop1TransferFrame) frame);
    }

    /**
     * Submits a received frame to this FARM's admission checks and state machine.
     *
     * @param frame a decoded frame of the managed type
     */
    public void frameArrived(AbstractCop1TransferFrame frame) {
        if(frame.getVirtualChannelId() != virtualChannelId) {
            throw new IllegalArgumentException("Injected frame does not match expected VC ID, expected " + virtualChannelId + ", arrived " + frame.getVirtualChannelId());
        }
        if (frameValidator.test(frame)) {
            farmExecutor.execute(() -> processFrame(frame));
        }
    }

    /**
     * Set the status field value.
     *
     * @param statusField integer from 0 to 7
     */
    public void setStatusField(int statusField) {
        if(statusField < 0 || statusField > 7) {
            throw new IllegalArgumentException("Status field must be between 0 and 7 (inclusive), got " + statusField);
        }
        this.statusField = statusField;
    }

    /**
     * Set the no bit lock flag.
     *
     * @param noBitLockFlag true if flag is set (1), false otherwise (0)
     */
    public void setNoBitLockFlag(boolean noBitLockFlag) {
        this.noBitLockFlag = noBitLockFlag;
    }

    /**
     * Set the no RF available flag.
     *
     * @param noRfAvailableFlag true if flag is set (1), false otherwise (0)
     */
    public void setNoRfAvailableFlag(boolean noRfAvailableFlag) {
        this.noRfAvailableFlag = noRfAvailableFlag;
    }

    /**
     * Set the reserved spare value.
     *
     * @param reservedSpare integer from 0 to 3
     */
    public void setReservedSpare(int reservedSpare) {
        if(reservedSpare < 0 || reservedSpare > 3) {
            throw new IllegalArgumentException("Reserved Spare must be between 0 and 3 (inclusive), got " + reservedSpare);
        }
        this.reservedSpare = reservedSpare;
    }

    /**
     * Dispose the FARM entity. This operation has the following effects:
     * <ul>
     *     <li>the internal executors are shutdown</li>
     * </ul>
     *
     * Calling other methods after that this method is invoked will likely cause the raising of {@link java.lang.reflect.InvocationTargetException}
     * due to the fact that the executors are shut down.
     */
    public void dispose() {
        this.farmExecutor.shutdownNow();
        this.highLevelExecutor.shutdownNow();
    }

    // ---------------------------------------------------------------------------------------------------------
    // FARM-1 actions defined as per CCSDS definition. All these actions are performed by the state transitions
    // and executed by the farmExecutor service. Thread access is enforced to avoid misuse.
    // ---------------------------------------------------------------------------------------------------------

    void accept(AbstractCop1TransferFrame frame) {
        checkThreadAccess();
        if (sequenceEpoch != 0 && frame.getCop1FrameType() == AbstractCop1TransferFrame.Cop1FrameType.AD) {
            frame.setAnnotationValue(ANNOTATION_SEQUENCE_EPOCH, sequenceEpoch);
        }
        boolean inBuffer = this.framesToDeliver.offer(frame);
        if(!inBuffer) {
            // State machine problem
            throw new IllegalStateException("FARM buffer full but frame nevertheless accepted");
        }
    }

    void discard(AbstractCop1TransferFrame frame) { // NOSONAR part of the standard
        checkThreadAccess();
        // Discard
    }

    void increaseVr() {
        checkThreadAccess();
        setVr((this.receiverFrameSequenceNumber + 1) % 256);
    }

    void resetRetransmitFlag() {
        checkThreadAccess();
        this.retransmitFlag = false;
    }

    void setRetransmitFlag() {
        checkThreadAccess();
        this.retransmitFlag = true;
    }

    void increaseFarmB() {
        checkThreadAccess();
        this.farmBCounter++;
    }

    void setVrFromCommand(int setVrValue) {
        setVr(setVrValue);
        ++sequenceEpoch;
    }

    void setVr(int setVrValue) {
        checkThreadAccess();
        this.receiverFrameSequenceNumber = setVrValue;
        this.positiveWindow.clear();
        this.negativeWindow.clear();
        if(retransmissionAllowed) {
            // Use approach as per 6.1.8.3.1
            for (int i = 0; i < this.farmSlidingWindowWidth / 2 - 1; ++i) {
                this.positiveWindow.add((this.receiverFrameSequenceNumber + 1 + i) % 256);
            }
            for (int i = 0; i < this.farmSlidingWindowWidth / 2; ++i) {
                int pos = this.receiverFrameSequenceNumber - 1 - i;
                if (pos < 0) {
                    pos += 256;
                }
                this.negativeWindow.add(pos);
            }
        } else {
            // Use approach as per 6.1.8.3.2, with PW = W
            for (int i = 0; i < this.farmSlidingWindowWidth; ++i) {
                this.positiveWindow.add((this.receiverFrameSequenceNumber + 1 + i) % 256);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // FARM-1 methods performed by the farmExecutor (thread confinement)
    // ---------------------------------------------------------------------------------------------------------

    private void processFrame(AbstractCop1TransferFrame frame) {
        FarmEvent event;
        if(frame.getCop1FrameType() == AbstractCop1TransferFrame.Cop1FrameType.AD) {
            if(frame.getVirtualChannelFrameCount() == this.receiverFrameSequenceNumber) {
                if(this.framesToDeliver.remainingCapacity() > 0) {
                    event = new FarmEvent(FarmEvent.EventNumber.E1, frame);
                } else {
                    event = new FarmEvent(FarmEvent.EventNumber.E2, frame);
                }
            } else if(insidePositivePart(frame)) {
                event = new FarmEvent(FarmEvent.EventNumber.E3, frame);
            } else if(insideNegativePart(frame)) {
                event = new FarmEvent(FarmEvent.EventNumber.E4, frame);
            } else {
                event = new FarmEvent(FarmEvent.EventNumber.E5, frame);
            }
        } else if(frame.getCop1FrameType() == AbstractCop1TransferFrame.Cop1FrameType.BD) {
            event = new FarmEvent(FarmEvent.EventNumber.E6, frame);
        } else if(frame.getCop1FrameType() == AbstractCop1TransferFrame.Cop1FrameType.BC) {
            if(frame.getCop1ControlCommand() == AbstractCop1TransferFrame.Cop1ControlCommand.UNLOCK) {
                event = new FarmEvent(FarmEvent.EventNumber.E7, frame);
            } else if(frame.getCop1ControlCommand() == AbstractCop1TransferFrame.Cop1ControlCommand.SET_VR) {
                event = new FarmEvent(FarmEvent.EventNumber.E8, frame);
            } else {
                event = new FarmEvent(FarmEvent.EventNumber.E9, frame);
            }
        } else {
            event = new FarmEvent(FarmEvent.EventNumber.E9, frame);
        }
        applyStateTransition(event);
    }

    private boolean insideNegativePart(AbstractCop1TransferFrame frame) {
        return negativeWindow.contains(Math.toIntExact(frame.getVirtualChannelFrameCount()));
    }

    private boolean insidePositivePart(AbstractCop1TransferFrame frame) {
        return positiveWindow.contains(Math.toIntExact(frame.getVirtualChannelFrameCount()));
    }

    private void processBufferRelease() {
        FarmEvent event = new FarmEvent(FarmEvent.EventNumber.E10);
        applyStateTransition(event);
    }

    private Clcw processReport() {
        this.clcwBuilder.setFarmBCounter((int) (farmBCounter % 4));
        this.clcwBuilder.setRetransmitFlag(retransmitFlag);
        this.clcwBuilder.setCopInEffect(true);
        this.clcwBuilder.setLockoutFlag(state instanceof S3FarmState);
        this.clcwBuilder.setWaitFlag(state instanceof S2FarmState);
        this.clcwBuilder.setReportValue(receiverFrameSequenceNumber);
        this.clcwBuilder.setStatusField(statusField);
        this.clcwBuilder.setNoBitlockFlag(noBitLockFlag);
        this.clcwBuilder.setNoRfAvailableFlag(noRfAvailableFlag);
        this.clcwBuilder.setReservedSpare(reservedSpare);
        return this.clcwBuilder.build();
    }

    private void reportStatus(FarmState previousState, FarmState currentState, FarmEvent.EventNumber number) {
        FarmStatus status = new FarmStatus(this.framesToDeliver.size(), processReport(), previousState, currentState, number);
        observers.forEach(o -> o.statusReport(this, status));
    }

    private void applyStateTransition(FarmEvent event) {
        FarmState previousState = this.state.getState();
        this.state = this.state.event(event);
        FarmState currentState = this.state.getState();
        reportStatus(previousState, currentState, event.getNumber());
    }

    // ---------------------------------------------------------------------------------------------------------
    // Other members
    // ---------------------------------------------------------------------------------------------------------

    private void checkThreadAccess() {
        if(Thread.currentThread() != this.confinementThread) {
            throw new IllegalAccessError("Violation on thread confinement for class FarmEngine: method can only be accessed by thread " + this.confinementThread.getName());
        }
    }

    /**
     * Generate and return the information to be placed in the CLCW based on the current status of FARM-1.
     *
     * @return the CLCW
     * @throws IllegalStateException in case of interruptions or error in executing the construction of the CLCW
     */
    @Override
    public Clcw get() {
        try {
            return farmExecutor.submit(this::processReport).get();
        } catch (InterruptedException | ExecutionException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Exception while retrieving CLCW from FARM for TC VC ID " + virtualChannelId, e);
        }
    }
}
