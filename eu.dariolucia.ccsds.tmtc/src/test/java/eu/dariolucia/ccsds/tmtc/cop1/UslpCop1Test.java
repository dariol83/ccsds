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

package eu.dariolucia.ccsds.tmtc.cop1;

import eu.dariolucia.ccsds.tmtc.cop1.farm.FarmEngine;
import eu.dariolucia.ccsds.tmtc.cop1.farm.FarmEvent;
import eu.dariolucia.ccsds.tmtc.cop1.farm.FarmState;
import eu.dariolucia.ccsds.tmtc.cop1.farm.FarmStatus;
import eu.dariolucia.ccsds.tmtc.cop1.farm.IFarmObserver;
import eu.dariolucia.ccsds.tmtc.cop1.fop.FopAlertCode;
import eu.dariolucia.ccsds.tmtc.cop1.fop.FopDirective;
import eu.dariolucia.ccsds.tmtc.cop1.fop.FopEngine;
import eu.dariolucia.ccsds.tmtc.cop1.fop.FopEvent;
import eu.dariolucia.ccsds.tmtc.cop1.fop.FopOperationStatus;
import eu.dariolucia.ccsds.tmtc.cop1.fop.FopState;
import eu.dariolucia.ccsds.tmtc.cop1.fop.FopStatus;
import eu.dariolucia.ccsds.tmtc.cop1.fop.IFopObserver;
import eu.dariolucia.ccsds.tmtc.datalink.builder.UslpTransferFrameBuilder;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.AbstractVirtualChannelReceiver;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.IVirtualChannelReceiverOutput;
import eu.dariolucia.ccsds.tmtc.datalink.channel.receiver.UslpVirtualChannelReceiver;
import eu.dariolucia.ccsds.tmtc.datalink.channel.sender.UslpVirtualChannelSender;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.AbstractCop1TransferFrame;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpFrameConfiguration;
import eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpTransferFrame;
import eu.dariolucia.ccsds.tmtc.datalink.security.UslpSecurityAssociation;
import eu.dariolucia.ccsds.tmtc.datalink.security.SecurityProcessor;
import eu.dariolucia.ccsds.tmtc.ocf.builder.ClcwBuilder;
import eu.dariolucia.ccsds.tmtc.util.StringUtil;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

import static eu.dariolucia.ccsds.tmtc.datalink.pdu.AbstractCop1TransferFrame.Cop1ControlCommand.SET_VR;
import static eu.dariolucia.ccsds.tmtc.datalink.pdu.AbstractCop1TransferFrame.Cop1ControlCommand.UNLOCK;
import static eu.dariolucia.ccsds.tmtc.datalink.pdu.AbstractCop1TransferFrame.Cop1FrameType.BC;
import static eu.dariolucia.ccsds.tmtc.datalink.pdu.UslpFrameConfiguration.OcfPolicy.FORBIDDEN;
import static org.junit.jupiter.api.Assertions.*;

class UslpCop1Test {

    private static final int SPACECRAFT = 0x8123;
    private static final int VC = 5;
    private static final byte[] EMPTY = new byte[0];

    @Test
    void requiresAnEightBitAdCounterAndEncodesBcCommands() {
        for (int width = 0; width <= 7; ++width) {
            UslpFrameConfiguration managed = new UslpFrameConfiguration(false, 50, 0, false, FORBIDDEN, width, 1);
            if (width == 1) {
                assertTrue(managed.withCop1().isCop1Enabled());
            } else {
                assertEquals(width, managed.getFrameCountLength(false));
                assertThrows(IllegalArgumentException.class, managed::withCop1);
            }
        }
        UslpFrameConfiguration variable = new UslpFrameConfiguration(false, 50, 0, false, FORBIDDEN, 1, 1).withCop1();
        UslpTransferFrameBuilder builder = new UslpTransferFrameBuilder(variable).setAddress(SPACECRAFT, true, VC, 0);
        // Address, length minus one, bypass/control flags, expedited count, TFDF header, command.
        UslpTransferFrame unlock = builder.buildCop1Unlock();
        assertArrayEquals(StringUtil.toByteArray("C81238A00009C100E100"), unlock.getFrame());
        assertEquals(UNLOCK, unlock.getCop1ControlCommand());
        UslpTransferFrame setVr = builder.buildCop1SetVr(254);
        assertArrayEquals(StringUtil.toByteArray("C81238A0000BC100E18200FE"), setVr.getFrame());
        assertEquals(SET_VR, setVr.getCop1ControlCommand());
        assertEquals(254, setVr.getSetVrValue());

        UslpFrameConfiguration fixed = new UslpFrameConfiguration(true, 64, 2, true, FORBIDDEN, 1, 1)
                .withSecurityLengths(14, 16).withCop1();
        UslpTransferFrame protectedChannelBc = new UslpTransferFrameBuilder(fixed)
                .setAddress(SPACECRAFT, true, VC, 0).setInsertZone(new byte[]{4, 5}).buildCop1SetVr(7);
        assertTrue(protectedChannelBc.isValid());
        assertFalse(protectedChannelBc.isSdlsProtected());
        assertEquals(2, protectedChannelBc.getPointer().orElseThrow());
        assertArrayEquals(new byte[]{4, 5}, protectedChannelBc.getInsertZoneCopy());
        assertEquals(7, protectedChannelBc.getSetVrValue());
    }

    @Test
    void retransmitsOriginalSecuredFramesAndAcknowledgesAcrossRollover() throws InterruptedException {
        UslpFrameConfiguration profile = new UslpFrameConfiguration(false, 50, 0, true, FORBIDDEN, 1, 1)
                .withCop1().withSecurityLengths(14, 16);
        byte[] key = new byte[32];
        byte[] iv = new byte[12];
        UslpSecurityAssociation.Sender association = new UslpSecurityAssociation.Sender(2, key, iv, false);
        UslpVirtualChannelSender sender = new UslpVirtualChannelSender(profile, SPACECRAFT, true, VC, null, null,
                byte[]::new, byte[]::new);
        UslpVirtualChannelReceiver receiver = new UslpVirtualChannelReceiver(SPACECRAFT, true, VC,
                Map.of(0, UslpVirtualChannelReceiver.Service.ACCESS), 100);
        UslpSecurityAssociation.Receiver security = new UslpSecurityAssociation.Receiver(2, key, iv, false, 16);
        BlockingQueue<byte[]> deliveries = new LinkedBlockingQueue<>();
        BlockingQueue<SecurityProcessor.Failure> securityFailures = new LinkedBlockingQueue<>();
        receiver.register(new IVirtualChannelReceiverOutput() {
            @Override
            public void accessSduExtracted(AbstractVirtualChannelReceiver<?> vc, UslpTransferFrame firstFrame, byte[] sdu) {
                deliveries.add(sdu);
            }
        });
        BlockingQueue<FarmStatus> reports = new LinkedBlockingQueue<>();
        BlockingQueue<UslpTransferFrame> sent = new LinkedBlockingQueue<>();
        BlockingQueue<Object> confirmed = new LinkedBlockingQueue<>();
        Consumer<UslpTransferFrame> deliver = resetAwareDelivery(receiver);
        FarmEngine farm = farm(frame -> {
            try {
                deliver.accept(security.processSecurityFrame(frame));
            } catch (SecurityProcessor.VerificationException e) {
                securityFailures.add(e.getReason());
            }
        }, 8, FarmState.S1);
        farm.register((engine, status) -> reports.add(status));
        FopEngine fop = fop(profile, association, sent::add);
        fop.register(new ConfirmationObserver(confirmed));

        try {
            fop.directive(null, FopDirective.SET_T1_INITIAL, 10);
            fop.directive(null, FopDirective.SET_TRANSMISSION_LIMIT, 3);
            fop.directive(null, FopDirective.SET_FOP_SLIDING_WINDOW, 4);
            fop.directive("init", FopDirective.INIT_AD_WITH_SET_V_R, 254);
            UslpTransferFrame control = take(sent);
            assertEquals(BC, control.getCop1FrameType());
            assertEquals(254, control.getSetVrValue());
            assertFalse(control.isSdlsProtected());
            farm.frameArrived(new UslpTransferFrame(control.getFrameCopy(), profile));
            FarmStatus initialized = report(reports, FarmEvent.EventNumber.E8);
            assertEquals(FarmState.S1, initialized.getCurrentState());
            fop.clcw(initialized.getLastClcw());
            assertEquals("init", take(confirmed));

            // Three independently produced transfer requests start at the sender's own draft count.
            UslpTransferFrame first = sender.sendVcAccess(new byte[]{11}, false, EMPTY, null).get(0);
            UslpTransferFrame second = sender.sendVcAccess(new byte[]{12}, false, EMPTY, null).get(0);
            UslpTransferFrame third = sender.sendVcAccess(new byte[]{13}, false, EMPTY, null).get(0);
            assertEquals(0, first.getVirtualChannelFrameCount());
            assertTrue(fop.transmit(first, 2000));
            UslpTransferFrame missing = take(sent);
            assertEquals(254, missing.getVirtualChannelFrameCount());
            assertTrue(missing.isValid());
            assertTrue(fop.transmit(second, 2000));
            UslpTransferFrame outOfOrder = take(sent);
            assertEquals(255, outOfOrder.getVirtualChannelFrameCount());
            farm.frameArrived(new UslpTransferFrame(outOfOrder.getFrameCopy(), profile));
            FarmStatus loss = report(reports, FarmEvent.EventNumber.E3);
            assertEquals(254, loss.getLastClcw().getReportValue());
            assertTrue(loss.getLastClcw().isRetransmitFlag());
            assertTrue(deliveries.isEmpty());
            fop.clcw(loss.getLastClcw());

            UslpTransferFrame firstRetry = take(sent);
            UslpTransferFrame secondRetry = take(sent);
            assertArrayEquals(missing.getFrame(), firstRetry.getFrame());
            assertArrayEquals(outOfOrder.getFrame(), secondRetry.getFrame());
            farm.frameArrived(new UslpTransferFrame(firstRetry.getFrameCopy(), profile));
            farm.frameArrived(new UslpTransferFrame(secondRetry.getFrameCopy(), profile));
            report(reports, FarmEvent.EventNumber.E1);
            FarmStatus wrap = report(reports, FarmEvent.EventNumber.E1);
            assertEquals(0, wrap.getLastClcw().getReportValue());
            fop.clcw(wrap.getLastClcw());
            assertSame(first, take(confirmed));
            assertSame(second, take(confirmed));
            assertArrayEquals(new byte[]{11}, take(deliveries));
            assertArrayEquals(new byte[]{12}, take(deliveries));

            farm.frameArrived(new UslpTransferFrame(secondRetry.getFrameCopy(), profile));
            report(reports, FarmEvent.EventNumber.E4);
            assertTrue(deliveries.isEmpty());
            assertTrue(fop.transmit(third, 2000));
            UslpTransferFrame afterWrap = take(sent);
            assertEquals(0, afterWrap.getVirtualChannelFrameCount());
            farm.frameArrived(new UslpTransferFrame(afterWrap.getFrameCopy(), profile));
            FarmStatus acknowledged = report(reports, FarmEvent.EventNumber.E1);
            assertEquals(1, acknowledged.getLastClcw().getReportValue());
            fop.clcw(acknowledged.getLastClcw());
            assertSame(third, take(confirmed));
            assertArrayEquals(new byte[]{13}, take(deliveries));

            UslpTransferFrame expedited = sender.sendVcAccess(new byte[]{14}, true, EMPTY, null).get(0);
            assertTrue(fop.transmit(expedited, 2000));
            UslpTransferFrame bypass = take(sent);
            assertTrue(bypass.isExpedited());
            assertEquals(1, bypass.getVirtualChannelFrameCount()); // The BC frame consumed expedited count zero.
            farm.frameArrived(new UslpTransferFrame(bypass.getFrameCopy(), profile));
            assertEquals(1, report(reports, FarmEvent.EventNumber.E6).getLastClcw().getReportValue());
            assertArrayEquals(new byte[]{14}, take(deliveries));
            assertTrue(securityFailures.isEmpty());
        } finally {
            fop.dispose();
            farm.dispose();
        }
    }

    @Test
    void unlocksFarmAndDeliversReusedCountAfterSetVr() throws InterruptedException {
        UslpFrameConfiguration profile = new UslpFrameConfiguration(false, 50, 0, true, FORBIDDEN, 1, 1).withCop1();
        UslpVirtualChannelSender sender = new UslpVirtualChannelSender(profile, SPACECRAFT, true, VC);
        UslpVirtualChannelReceiver receiver = new UslpVirtualChannelReceiver(SPACECRAFT, true, VC,
                Map.of(0, UslpVirtualChannelReceiver.Service.ACCESS), 100);
        BlockingQueue<byte[]> deliveries = new LinkedBlockingQueue<>();
        BlockingQueue<FarmStatus> reports = new LinkedBlockingQueue<>();
        receiver.register(new IVirtualChannelReceiverOutput() {
            @Override
            public void accessSduExtracted(AbstractVirtualChannelReceiver<?> vc, UslpTransferFrame firstFrame, byte[] sdu) {
                deliveries.add(sdu);
            }
        });
        FarmEngine farm = farm(resetAwareDelivery(receiver), 4, FarmState.S3);
        farm.register((engine, status) -> reports.add(status));
        BlockingQueue<UslpTransferFrame> sent = new LinkedBlockingQueue<>();
        BlockingQueue<Object> confirmed = new LinkedBlockingQueue<>();
        FopEngine fop = fop(profile, null, sent::add);
        fop.register(new ConfirmationObserver(confirmed));
        try {
            fop.directive(null, FopDirective.SET_T1_INITIAL, 10);
            fop.directive(null, FopDirective.SET_FOP_SLIDING_WINDOW, 4);
            fop.directive("unlock", FopDirective.INIT_AD_WITH_UNLOCK, 0);
            UslpTransferFrame unlock = take(sent);
            assertEquals(UNLOCK, unlock.getCop1ControlCommand());
            farm.frameArrived(unlock);
            FarmStatus unlocked = report(reports, FarmEvent.EventNumber.E7);
            assertEquals(FarmState.S1, unlocked.getCurrentState());
            fop.clcw(unlocked.getLastClcw());
            assertEquals("unlock", take(confirmed));

            UslpTransferFrame first = sender.sendVcAccess(new byte[]{1}, false, EMPTY, null).get(0);
            farm.frameArrived(first.withCop1FrameCount(0));
            report(reports, FarmEvent.EventNumber.E1);
            assertArrayEquals(new byte[]{1}, take(deliveries));
            farm.frameArrived(new UslpTransferFrameBuilder(profile).setAddress(SPACECRAFT, true, VC, 0).buildCop1SetVr(0));
            assertEquals(0, report(reports, FarmEvent.EventNumber.E8).getLastClcw().getReportValue());
            UslpTransferFrame second = sender.sendVcAccess(new byte[]{2}, false, EMPTY, null).get(0);
            farm.frameArrived(second.withCop1FrameCount(0));
            report(reports, FarmEvent.EventNumber.E1);
            assertArrayEquals(new byte[]{2}, take(deliveries));
        } finally {
            fop.dispose();
            farm.dispose();
        }
    }

    @Test
    void processorSeesFinalCop1CountAndRunsOnlyOnce() throws InterruptedException {
        UslpFrameConfiguration profile = new UslpFrameConfiguration(false, 50, 0, true, FORBIDDEN, 1, 1)
                .withCop1().withSecurityLengths(3, 1);
        BlockingQueue<Long> runs = new LinkedBlockingQueue<>();
        UslpVirtualChannelSender sender = new UslpVirtualChannelSender(profile, SPACECRAFT, true, VC, null, null,
                byte[]::new, byte[]::new);
        SecurityProcessor.Sender<UslpTransferFrame> security = (layout, wire) -> {
            // A fixture tag covering the assigned AD count.
            runs.add(layout.getVirtualChannelFrameCount());
            wire[layout.getSecurityHeaderStart()] = 42;
            wire[layout.getDataFieldStart() + layout.getDataFieldLength()] =
                    (byte) layout.getVirtualChannelFrameCount();
        };
        BlockingQueue<UslpTransferFrame> sent = new LinkedBlockingQueue<>();
        BlockingQueue<Object> confirmed = new LinkedBlockingQueue<>();
        FopEngine fop = fop(profile, security, sent::add);
        fop.register(new ConfirmationObserver(confirmed));
        try {
            fop.directive(null, FopDirective.SET_T1_INITIAL, 10);
            fop.directive(null, FopDirective.SET_TRANSMISSION_LIMIT, 3);
            fop.directive(null, FopDirective.SET_V_S, 215);
            fop.directive(null, FopDirective.SET_FOP_SLIDING_WINDOW, 4);
            fop.directive("init", FopDirective.INIT_AD_WITHOUT_CLCW, 0);
            assertEquals("init", take(confirmed));
            UslpTransferFrame draft = sender.sendMapAccess(0, new byte[]{1, 2}, false).get(0);
            assertTrue(runs.isEmpty());
            assertArrayEquals(new byte[3], draft.getSecurityHeaderCopy());
            assertArrayEquals(new byte[1], draft.getSecurityTrailerCopy());
            assertArrayEquals(new byte[]{(byte) 0xE5, 1, 2}, draft.getWireDataFieldCopy());
            assertTrue(draft.isValid());
            assertTrue(fop.transmit(draft, 2000));
            UslpTransferFrame first = take(sent);
            assertEquals(215L, take(runs));
            assertEquals(215, first.getVirtualChannelFrameCount());
            assertArrayEquals(new byte[]{(byte) 215}, first.getSecurityTrailerCopy());
            assertTrue(first.isValid());
            fop.clcw(ClcwBuilder.create().setCopInEffect(true).setVirtualChannelId(VC).setReportValue(215).setRetransmitFlag(true).build());
            assertArrayEquals(first.getFrame(), take(sent).getFrame());
            assertTrue(runs.isEmpty());
        } finally {
            fop.dispose();
        }
    }

    @Test
    void bcPreparationFailureCompletesDirectiveAndLeavesTheFopUsable() throws InterruptedException {
        for (boolean failFactory : new boolean[]{true, false}) {
            FopDirective directive = failFactory ? FopDirective.INIT_AD_WITH_UNLOCK : FopDirective.INIT_AD_WITH_SET_V_R;
            UslpFrameConfiguration profile = new UslpFrameConfiguration(false, 50, 0, true, FORBIDDEN, 1, 1).withCop1();
            AtomicInteger sequence = new AtomicInteger(11);
            BlockingQueue<FopOperationStatus> status = new LinkedBlockingQueue<>();
            BlockingQueue<Throwable> escaped = new LinkedBlockingQueue<>();
            BlockingQueue<AbstractCop1TransferFrame> sent = new LinkedBlockingQueue<>();
            IllegalStateException failure = new IllegalStateException("BC preparation failed");
            FopEngine fop = new FopEngine(VC, sequence::get, sequence::set,
                    () -> {
                        Thread.currentThread().setUncaughtExceptionHandler((thread, error) -> escaped.add(error));
                        throw failure;
                    },
                    value -> controlBuilder(profile).buildCop1SetVr(value),
                    sent::add, UslpCop1Test::matchesManagedChannel,
                    (frame, value) -> {
                        Thread.currentThread().setUncaughtExceptionHandler((thread, error) -> escaped.add(error));
                        throw failure;
                    });
            fop.register(new ConfirmationObserver(new LinkedBlockingQueue<>()) {
                @Override
                public void directiveNotification(FopEngine engine, FopOperationStatus update, Object tag,
                                                  FopDirective command, int qualifier) {
                    status.add(update);
                }
            });
            try {
                fop.directive("fail", directive, 19);
                assertEquals(FopOperationStatus.ACCEPT_RESPONSE, take(status));
                assertEquals(FopOperationStatus.NEGATIVE_CONFIRM, take(status));
                assertEquals(11, sequence.get());
                assertTrue(sent.isEmpty());

                fop.directive("recover", FopDirective.INIT_AD_WITHOUT_CLCW, 0);
                assertEquals(FopOperationStatus.ACCEPT_RESPONSE, take(status));
                assertEquals(FopOperationStatus.POSITIVE_CONFIRM, take(status));
                assertTrue(escaped.isEmpty());
            } finally {
                fop.dispose();
            }
        }
    }

    @Test
    void bdPreparationFailureAllowsTheNextExpeditedFrame() throws InterruptedException {
        assertBdRecovery(true);
    }

    @Test
    void throwingLowerLayerCallbackReportsBdRejectionAndAllowsTheNextFrame() throws InterruptedException {
        assertBdRecovery(false);
    }

    private static void assertBdRecovery(boolean failInPreparation) throws InterruptedException {
        UslpFrameConfiguration profile = new UslpFrameConfiguration(false, 50, 0, true, FORBIDDEN, 1, 1).withCop1();
        UslpTransferFrame first = controlBuilder(profile).setSequence(true, false, 0)
                .setDataZone(UslpTransferFrame.ConstructionRule.UNSEGMENTED,
                        UslpTransferFrame.ACCESS_UPID, -1, new byte[]{1}).build();
        UslpTransferFrame next = first.withCop1FrameCount(1);
        BlockingQueue<FopStatus> statuses = new LinkedBlockingQueue<>();
        BlockingQueue<Object> notifications = new LinkedBlockingQueue<>();
        BlockingQueue<AbstractCop1TransferFrame> sent = new LinkedBlockingQueue<>();
        BlockingQueue<Throwable> escaped = new LinkedBlockingQueue<>();
        AtomicInteger sequence = new AtomicInteger();
        FopEngine fop = new FopEngine(VC, sequence::get, sequence::set, null, null, frame -> {
            if (frame == first && !failInPreparation) {
                Thread.currentThread().setUncaughtExceptionHandler((thread, error) -> escaped.add(error));
                throw new IllegalStateException("Output callback failed");
            }
            return sent.add(frame);
        }, UslpCop1Test::matchesManagedChannel, (frame, sequenceNumber) -> {
            if (frame == first && failInPreparation) {
                throw new IllegalStateException("BD finalizer failed");
            }
            return frame;
        });
        fop.register(new ConfirmationObserver(notifications) {
            @Override
            public void statusReport(FopEngine engine, FopStatus status) {
                statuses.add(status);
            }
        });
        try {
            assertFalse(fop.transmit(first, 2000));
            assertEquals(FopEvent.EventNumber.E21, take(statuses).getEvent());
            FopStatus rejection = take(statuses);
            assertEquals(FopEvent.EventNumber.E46, rejection.getEvent());
            assertEquals(FopAlertCode.LLIF, take(notifications));
            assertTrue(rejection.isBdOutReadyFlag());
            assertTrue(sent.isEmpty());

            assertTrue(fop.transmit(next, 2000));
            assertSame(next, take(sent));
            assertEquals(FopEvent.EventNumber.E21, take(statuses).getEvent());
            assertEquals(FopEvent.EventNumber.E45, take(statuses).getEvent());
            assertTrue(escaped.isEmpty());
        } finally {
            fop.dispose();
        }
    }

    @Test
    void adOutputFailureAllowsTransmissionAfterReinitialization() throws InterruptedException {
        UslpFrameConfiguration profile = new UslpFrameConfiguration(false, 50, 0, true, FORBIDDEN, 1, 1).withCop1();
        UslpTransferFrame frame = controlBuilder(profile).setSequence(false, false, 0)
                .setDataZone(UslpTransferFrame.ConstructionRule.UNSEGMENTED,
                        UslpTransferFrame.ACCESS_UPID, -1, new byte[]{1}).build();
        BlockingQueue<FopStatus> statuses = new LinkedBlockingQueue<>();
        BlockingQueue<Object> notifications = new LinkedBlockingQueue<>();
        BlockingQueue<UslpTransferFrame> sent = new LinkedBlockingQueue<>();
        FopEngine fop = fopWithOneOutputFailure(profile, statuses, notifications, sent);
        try {
            fop.directive(null, FopDirective.SET_T1_INITIAL, 10);
            fop.directive(null, FopDirective.SET_FOP_SLIDING_WINDOW, 4);
            fop.directive("initial", FopDirective.INIT_AD_WITHOUT_CLCW, 0);
            assertEquals("initial", take(notifications));
            assertTrue(fop.transmit(frame, 2000));
            assertEquals(FopAlertCode.LLIF, take(notifications));
            assertEquals(FopState.S6, statusFor(statuses, FopEvent.EventNumber.E42).getCurrentState());

            fop.directive(null, FopDirective.SET_V_S, 11);
            fop.directive("recover", FopDirective.INIT_AD_WITHOUT_CLCW, 0);
            assertEquals("recover", take(notifications));
            assertTrue(fop.transmit(frame, 2000));
            assertEquals(11, take(sent).getVirtualChannelFrameCount());
            statusFor(statuses, FopEvent.EventNumber.E41);
            fop.clcw(ClcwBuilder.create().setCopInEffect(true).setVirtualChannelId(VC).setReportValue(12).build());
            assertSame(frame, take(notifications));
        } finally {
            fop.dispose();
        }
    }

    @Test
    void bcOutputFailureAllowsAnotherUnlock() throws InterruptedException {
        UslpFrameConfiguration profile = new UslpFrameConfiguration(false, 50, 0, true, FORBIDDEN, 1, 1).withCop1();
        BlockingQueue<FopStatus> statuses = new LinkedBlockingQueue<>();
        BlockingQueue<Object> notifications = new LinkedBlockingQueue<>();
        BlockingQueue<UslpTransferFrame> sent = new LinkedBlockingQueue<>();
        FopEngine fop = fopWithOneOutputFailure(profile, statuses, notifications, sent);
        try {
            fop.directive(null, FopDirective.SET_T1_INITIAL, 10);
            fop.directive("initial", FopDirective.INIT_AD_WITH_UNLOCK, 0);
            assertEquals(FopAlertCode.LLIF, take(notifications));
            assertEquals(FopState.S6, statusFor(statuses, FopEvent.EventNumber.E44).getCurrentState());

            fop.directive("recover", FopDirective.INIT_AD_WITH_UNLOCK, 0);
            assertEquals(UNLOCK, take(sent).getCop1ControlCommand());
            statusFor(statuses, FopEvent.EventNumber.E43);
            fop.clcw(ClcwBuilder.create().setCopInEffect(true).setVirtualChannelId(VC).setReportValue(0).build());
            assertEquals("recover", take(notifications));
        } finally {
            fop.dispose();
        }
    }

    private static FopEngine fopWithOneOutputFailure(UslpFrameConfiguration profile, BlockingQueue<FopStatus> statuses,
                                                   BlockingQueue<Object> notifications,
                                                   BlockingQueue<UslpTransferFrame> sent) {
        AtomicInteger attempts = new AtomicInteger();
        FopEngine engine = fop(profile, null, frame -> {
            if (attempts.getAndIncrement() == 0) {
                throw new IllegalStateException("Output callback failed");
            }
            return sent.add(frame);
        });
        engine.register(new ConfirmationObserver(notifications) {
            @Override
            public void statusReport(FopEngine fop, FopStatus status) {
                statuses.add(status);
            }
        });
        return engine;
    }

    private static FopStatus statusFor(BlockingQueue<FopStatus> statuses, FopEvent.EventNumber event)
            throws InterruptedException {
        FopStatus status;
        do {
            status = take(statuses);
        } while (status.getEvent() != event);
        return status;
    }

    @Test
    void farmKeepsDeliveringAfterAnOutputFailure() throws InterruptedException {
        UslpFrameConfiguration profile = new UslpFrameConfiguration(false, 50, 0, true, FORBIDDEN, 1, 1).withCop1();
        BlockingQueue<Long> attempts = new LinkedBlockingQueue<>();
        BlockingQueue<RuntimeException> failures = new LinkedBlockingQueue<>();
        BlockingQueue<Throwable> escaped = new LinkedBlockingQueue<>();
        BlockingQueue<FarmStatus> reports = new LinkedBlockingQueue<>();
        IllegalStateException failure = new IllegalStateException("Downstream failure");
        FarmEngine farm = farm(frame -> {
            attempts.add(frame.getVirtualChannelFrameCount());
            if (frame.getVirtualChannelFrameCount() == 0) {
                Thread.currentThread().setUncaughtExceptionHandler((thread, error) -> escaped.add(error));
                throw failure;
            }
        }, 4, FarmState.S1);
        farm.register(new IFarmObserver() {
            @Override
            public void statusReport(FarmEngine engine, FarmStatus status) {
                reports.add(status);
            }

            @Override
            public void deliveryFailed(FarmEngine engine, AbstractCop1TransferFrame frame, RuntimeException cause) {
                assertEquals(0, frame.getVirtualChannelFrameCount());
                failures.add(cause);
            }
        });
        try {
            UslpTransferFrameBuilder builder = controlBuilder(profile).setDataZone(
                    UslpTransferFrame.ConstructionRule.UNSEGMENTED, UslpTransferFrame.ACCESS_UPID, -1, new byte[]{1});
            farm.frameArrived(builder.setSequence(false, false, 0).build());
            assertEquals(0, take(attempts));
            assertSame(failure, take(failures));
            assertEquals(1, report(reports, FarmEvent.EventNumber.E1).getLastClcw().getReportValue());
            farm.frameArrived(builder.setSequence(false, false, 1).build());
            assertEquals(1, take(attempts));
            assertEquals(2, report(reports, FarmEvent.EventNumber.E1).getLastClcw().getReportValue());
            assertTrue(escaped.isEmpty());
        } finally {
            farm.dispose();
        }
    }

    private static FopEngine fop(UslpFrameConfiguration profile, SecurityProcessor.Sender<UslpTransferFrame> security,
                                 Function<UslpTransferFrame, Boolean> output) {
        long[] expeditedCount = {0};
        AtomicInteger nextSequence = new AtomicInteger();
        return new FopEngine(VC, nextSequence::get, nextSequence::set,
                () -> controlBuilder(profile).buildCop1Unlock(),
                sequence -> controlBuilder(profile).buildCop1SetVr(sequence),
                frame -> output.apply((UslpTransferFrame) frame),
                UslpCop1Test::matchesManagedChannel,
                (frame, sequence) -> {
                    UslpTransferFrame sequenced = (UslpTransferFrame) frame;
                    int width = sequenced.getFrameCountLength();
                    if (sequence >= 0) {
                        sequenced = sequenced.withCop1FrameCount(sequence);
                    } else if (width > 0) {
                        // BC and BD share the expedited counter.
                        sequenced = sequenced.withCop1FrameCount(expeditedCount[0]);
                        expeditedCount[0] = (expeditedCount[0] + 1) & ((1L << (8 * width)) - 1);
                    }
                    return sequenced.isSdlsProtected() ? security.protect(sequenced) : sequenced;
                });
    }

    private static UslpTransferFrameBuilder controlBuilder(UslpFrameConfiguration profile) {
        return new UslpTransferFrameBuilder(profile).setAddress(SPACECRAFT, true, VC, 0);
    }

    private static FarmEngine farm(Consumer<UslpTransferFrame> output, int bufferSize, FarmState initialState) {
        return new FarmEngine(VC, frame -> output.accept((UslpTransferFrame) frame),
                true, bufferSize, 8, initialState, 0, UslpCop1Test::matchesManagedChannel);
    }

    private static boolean matchesManagedChannel(AbstractCop1TransferFrame frame) {
        return frame instanceof UslpTransferFrame && frame.isValid()
                && frame.getSpacecraftId() == SPACECRAFT && frame.getVirtualChannelId() == VC
                && ((UslpTransferFrame) frame).isDestination() && ((UslpTransferFrame) frame).isCop1Enabled();
    }

    private static Consumer<UslpTransferFrame> resetAwareDelivery(UslpVirtualChannelReceiver receiver) {
        return new Consumer<UslpTransferFrame>() {
            private Object lastSequenceEpoch;

            @Override
            public void accept(UslpTransferFrame frame) {
                Object epoch = frame.getAnnotationValue(FarmEngine.ANNOTATION_SEQUENCE_EPOCH);
                boolean reset = !frame.isExpedited() && !Objects.equals(lastSequenceEpoch, epoch);
                receiver.processFrame(frame, reset);
                if (!frame.isExpedited()) {
                    lastSequenceEpoch = epoch;
                }
            }
        };
    }

    private static FarmStatus report(BlockingQueue<FarmStatus> reports, FarmEvent.EventNumber event)
            throws InterruptedException {
        FarmStatus status = take(reports);
        while (status.getEvent() == FarmEvent.EventNumber.E10) {
            status = take(reports);
        }
        assertEquals(event, status.getEvent());
        return status;
    }

    private static <T> T take(BlockingQueue<T> values) throws InterruptedException {
        T value = values.poll(3, TimeUnit.SECONDS);
        assertNotNull(value, "Timed out waiting for a COP-1 event");
        return value;
    }

    private static class ConfirmationObserver implements IFopObserver {
        private final BlockingQueue<Object> confirmations;

        private ConfirmationObserver(BlockingQueue<Object> confirmations) {
            this.confirmations = confirmations;
        }

        @Override
        public void transferNotification(FopEngine engine, FopOperationStatus status, AbstractCop1TransferFrame frame) {
            if (status == FopOperationStatus.POSITIVE_CONFIRM) {
                confirmations.add(frame);
            }
        }

        @Override
        public void directiveNotification(FopEngine engine, FopOperationStatus status, Object tag,
                                          FopDirective directive, int qualifier) {
            if (status == FopOperationStatus.POSITIVE_CONFIRM && tag != null) {
                confirmations.add(tag);
            }
        }

        @Override
        public void alert(FopEngine engine, FopAlertCode code) {
            confirmations.add(code);
        }

        @Override
        public void suspend(FopEngine engine) {
        }

        @Override
        public void statusReport(FopEngine engine, FopStatus status) {
        }
    }
}
