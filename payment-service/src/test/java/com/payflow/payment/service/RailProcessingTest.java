package com.payflow.payment.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payflow.payment.audit.AuditService;
import com.payflow.payment.client.AccountClient;
import com.payflow.payment.client.LedgerClient;
import com.payflow.payment.domain.PaymentOrder;
import com.payflow.payment.domain.PaymentStatus;
import com.payflow.payment.mq.PaymentEventProducer;
import com.payflow.payment.repository.PaymentOrderRepository;
import com.payflow.payment.routing.Payee;
import com.payflow.payment.routing.PayeeRepository;
import com.payflow.payment.routing.Rail;
import com.payflow.payment.service.PaymentServiceTest.VersionedOrderStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InOrder;

import java.time.Instant;
import java.util.Optional;

import static com.payflow.payment.domain.PaymentStatus.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/**
 * RailProcessing.recheck: 工作流的计时器到期时做的事 (取代原来的 RailSweeper)。
 */
class RailProcessingTest {
    private static final String ID = "PAY-1";
    private static final String FROM = "acc001";
    private static final String PAYEE_ID = "payee-1";
    private static final Instant EARLIER = Instant.now().minusSeconds(3600);
    private final VersionedOrderStore store = new VersionedOrderStore();
    private final PaymentOrderRepository orders = mock(PaymentOrderRepository.class);
    private final AccountClient accounts = mock(AccountClient.class);
    private final LedgerClient ledger = mock(LedgerClient.class);
    private final PaymentEventProducer events = mock(PaymentEventProducer.class);
    private final RailAccountLock locks = mock(RailAccountLock.class);
    private final AuditService audit = mock(AuditService.class);
    private final PayeeRepository payees = mock(PayeeRepository.class);
    private final Payee payee = new Payee();
    private final RailReconciliation reconciliation = new RailReconciliation(orders, audit, new ObjectMapper());
    private final RailSubmissionService submission = new RailSubmissionService(orders, payees, accounts,
            events, locks, reconciliation, audit);
    private final RailSettlementService settlement = new RailSettlementService(orders, accounts, ledger,
            events, locks, reconciliation, audit);
    private final RailProcessing rails = new RailProcessing(orders, submission, settlement, locks, audit);

    @BeforeEach
    void setUp() {
        when(orders.findByPaymentId(ID)).thenAnswer(inv -> store.find(ID));
        when(orders.save(any())).thenAnswer(inv -> store.save(inv.getArgument(0)));
        when(payees.findByPayeeId(PAYEE_ID)).thenReturn(Optional.of(payee));
        when(locks.run(eq(FROM), any())).thenAnswer(inv -> {
            inv.<Runnable>getArgument(1).run();
            return true;
        });
    }

    @Test
    void unclaimedSubmissionIsRepublishedThenTimestamped() {
        store.insert(order(SUBMITTED));

        assertThat(rails.recheck(ID)).isEqualTo(RailProgress.IN_FLIGHT);

        InOrder flow = inOrder(events, orders);
        flow.verify(events).sendRailSubmission(argThat(o -> ID.equals(o.getPaymentId())), same(payee));
        flow.verify(orders).save(any());
        assertThat(row().getUpdatedAt()).isAfter(EARLIER);
        assertThat(row().getStatus()).isEqualTo(SUBMITTED);
        assertThat(row().getRailResult()).isNull();
        verify(audit).log("RAIL_RESUBMITTED", "PAYMENT", ID, null, "SUCCESS", null);
        verifyNoInteractions(accounts, ledger);
    }

    @Test
    void failedRepublishPropagatesSoTheWorkflowRetries() {
        store.insert(order(SUBMITTED));
        doThrow(new IllegalStateException("Kafka down")).when(events).sendRailSubmission(any(), any());

        assertThatThrownBy(() -> rails.recheck(ID)).hasMessage("Kafka down");

        verify(orders, never()).save(any());
        assertThat(row().getUpdatedAt()).isEqualTo(EARLIER);
    }

    @Test
    void claimedResultIsResumedWithoutAnotherSubmission() {
        PaymentOrder order = order(SUBMITTED);
        order.setRailResult("SETTLED");
        store.insert(order);

        assertThat(rails.recheck(ID)).isEqualTo(RailProgress.FINISHED);

        assertThat(row().getStatus()).isEqualTo(COMPLETED);
        InOrder flow = inOrder(ledger, accounts, events);
        flow.verify(ledger).createEntry(ID, FROM, "SETTLE_NPP", 300L);
        flow.verify(accounts).captureHold(ID, "SETTLE_NPP");
        flow.verify(events).sendPaymentCompleted(any());
        verify(events, never()).sendRailSubmission(any(), any());
    }

    @Test
    void unfinishedSubmissionMustDurablyWinCancellationBeforeReleasingHold() {
        store.insert(order(PROCESSING));

        assertThat(rails.recheck(ID)).isEqualTo(RailProgress.FINISHED);

        InOrder flow = inOrder(orders, accounts, events);
        flow.verify(orders).save(argThat(o -> o.getStatus() == CANCELLING));
        flow.verify(accounts).releaseHold(ID, FROM);
        flow.verify(orders).save(argThat(o -> o.getStatus() == FAILED));
        flow.verify(events).sendPaymentFailed(any(), contains(RailProcessing.UNFINISHED_SUBMISSION));
        assertThat(row().getStatus()).isEqualTo(FAILED);
        verifyNoInteractions(ledger);
    }

    @Test
    void processingThatLostTheCancellationRaceNeverReleases() {
        store.insert(order(PROCESSING));
        doAnswer(invocation -> {
            PaymentOrder winner = row();
            winner.transitTo(SUBMITTED);
            store.save(winner);
            return store.save(invocation.getArgument(0)); // stale CANCELLING write
        }).when(orders).save(any());

        assertThat(rails.recheck(ID)).isEqualTo(RailProgress.IN_FLIGHT);

        assertThat(row().getStatus()).isEqualTo(SUBMITTED);
        verifyNoInteractions(accounts, ledger, events);
    }

    @Test
    void cancellationIsResumedAndFinishesTheFailure() {
        store.insert(order(CANCELLING));

        assertThat(rails.recheck(ID)).isEqualTo(RailProgress.FINISHED);

        InOrder flow = inOrder(accounts, orders, events);
        flow.verify(accounts).releaseHold(ID, FROM);
        flow.verify(orders).save(argThat(o -> o.getStatus() == FAILED));
        flow.verify(events).sendPaymentFailed(any(), contains(RailProcessing.RESUMED_CANCELLATION));
        assertThat(row().getStatus()).isEqualTo(FAILED);
    }

    @Test
    void pendingOrderThatNeverGotClaimedIsSubmittedAgain() {
        store.insert(order(PENDING));

        assertThat(rails.recheck(ID)).isEqualTo(RailProgress.IN_FLIGHT);

        assertThat(row().getStatus()).isEqualTo(SUBMITTED);
        InOrder flow = inOrder(accounts, events);
        flow.verify(accounts).createHold(ID, FROM, 300L);
        flow.verify(events).sendRailSubmission(any(), same(payee));
    }

    @Test
    void busyPayerLockPropagatesSoTheWorkflowRetries() {
        store.insert(order(SUBMITTED));
        when(locks.run(eq(FROM), any())).thenReturn(false);

        assertThatThrownBy(() -> rails.recheck(ID)).isInstanceOf(IllegalStateException.class);

        verifyNoInteractions(accounts, ledger, events);
        verify(orders, never()).save(any());
    }

    @Test
    void orderThatFinishedWhileWaitingForTheLockIsLeftAlone() {
        store.insert(order(CANCELLING));
        when(locks.run(eq(FROM), any())).thenAnswer(inv -> {
            PaymentOrder finished = row();
            finished.transitTo(FAILED);
            store.save(finished);
            inv.<Runnable>getArgument(1).run();
            return true;
        });

        assertThat(rails.recheck(ID)).isEqualTo(RailProgress.FINISHED);

        verifyNoInteractions(accounts, ledger, events);
    }

    @Test
    void orderMarkedForReconciliationIsFinishedWithoutWork() {
        PaymentOrder order = order(SUBMITTED);
        order.setReconcileNote("Inspect manually");
        store.insert(order);

        assertThat(rails.recheck(ID)).isEqualTo(RailProgress.FINISHED);

        verifyNoInteractions(accounts, ledger, events, locks);
        verify(orders, never()).save(any());
    }

    @Test
    void internalOrderIsNeverTouched() {
        PaymentOrder order = order(PROCESSING);
        order.setRail(Rail.INTERNAL);
        store.insert(order);

        assertThat(rails.recheck(ID)).isEqualTo(RailProgress.FINISHED);

        verifyNoInteractions(accounts, ledger, events, locks);
        verify(orders, never()).save(any());
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = {"COMPLETED", "FAILED", "REFUNDED", "REJECTED"})
    void terminalOrderIsFinishedWithoutWork(PaymentStatus status) {
        store.insert(order(status));

        assertThat(rails.recheck(ID)).isEqualTo(RailProgress.FINISHED);

        verifyNoInteractions(accounts, ledger, events, locks);
    }

    private PaymentOrder row() {
        return store.find(ID).orElseThrow();
    }

    private PaymentOrder order(PaymentStatus status) {
        PaymentOrder order = new PaymentOrder();
        order.setStatus(status);
        order.setPaymentId(ID);
        order.setRail(Rail.NPP);
        order.setFromAccount(FROM);
        order.setToAccount(PAYEE_ID);
        order.setAmount(300L);
        order.setUpdatedAt(EARLIER);
        return order;
    }
}
