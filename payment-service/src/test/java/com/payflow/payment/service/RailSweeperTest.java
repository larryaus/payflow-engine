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
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InOrder;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static com.payflow.payment.domain.PaymentStatus.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class RailSweeperTest {
    private static final String ID = "PAY-1";
    private static final String FROM = "acc001";
    private static final String PAYEE_ID = "payee-1";
    private static final Instant STALE = Instant.now().minusSeconds(3600);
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
    private final RailSweeper sweeper = new RailSweeper(orders, submission, settlement, locks, audit,
            Duration.ofMinutes(2));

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
    void staleUnclaimedSubmissionRepublishesThenRefreshesTimestamp() {
        select(order(SUBMITTED));

        sweeper.sweep();

        InOrder flow = inOrder(events, orders);
        flow.verify(events).sendRailSubmission(argThat(o -> ID.equals(o.getPaymentId())), same(payee));
        flow.verify(orders).save(any());
        assertThat(row().getUpdatedAt()).isAfter(STALE);
        assertThat(row().getStatus()).isEqualTo(SUBMITTED);
        assertThat(row().getRailResult()).isNull();
        verifyNoInteractions(accounts, ledger);
    }

    @Test
    void failedPublishLeavesOrderStaleForNextSweep() {
        select(order(SUBMITTED));
        doThrow(new IllegalStateException("Kafka down")).when(events).sendRailSubmission(any(), any());
        sweeper.sweep();
        verify(orders, never()).save(any());
        assertThat(row().getUpdatedAt()).isEqualTo(STALE);
    }

    @Test
    void staleClaimResumesSettlementWithoutPublishingAnotherSubmission() {
        PaymentOrder order = order(SUBMITTED);
        order.setRailResult("SETTLED");
        select(order);

        sweeper.sweep();

        assertThat(row().getStatus()).isEqualTo(COMPLETED);
        InOrder flow = inOrder(ledger, accounts, events);
        flow.verify(ledger).createEntry(ID, FROM, "SETTLE_NPP", 300L);
        flow.verify(accounts).captureHold(ID, "SETTLE_NPP");
        flow.verify(events).sendPaymentCompleted(any());
        verify(events, never()).sendRailSubmission(any(), any());
    }

    @Test
    void staleProcessingMustDurablyWinCancellationBeforeReleasingHold() {
        select(order(PROCESSING));
        sweeper.sweep();
        InOrder flow = inOrder(orders, accounts, events);
        flow.verify(orders).save(argThat(o -> o.getStatus() == CANCELLING));
        flow.verify(accounts).releaseHold(ID, FROM);
        flow.verify(orders).save(argThat(o -> o.getStatus() == FAILED));
        flow.verify(events).sendPaymentFailed(any(), anyString());
        assertThat(row().getStatus()).isEqualTo(FAILED);
        verifyNoInteractions(ledger);
    }

    @Test
    void processingThatLostTheCancellationRaceNeverReleases() {
        select(order(PROCESSING));
        doAnswer(invocation -> {
            PaymentOrder winner = row();
            winner.transitTo(SUBMITTED);
            store.save(winner);
            return store.save(invocation.getArgument(0)); // stale CANCELLING write
        }).when(orders).save(any());

        sweeper.sweep();

        assertThat(row().getStatus()).isEqualTo(SUBMITTED);
        verifyNoInteractions(accounts, ledger, events);
    }

    @Test
    void staleCancellingResumesReleaseAndFinishesFailure() {
        select(order(CANCELLING));
        sweeper.sweep();
        InOrder flow = inOrder(accounts, orders, events);
        flow.verify(accounts).releaseHold(ID, FROM);
        flow.verify(orders).save(argThat(o -> o.getStatus() == FAILED));
        flow.verify(events).sendPaymentFailed(any(), anyString());
        assertThat(row().getStatus()).isEqualTo(FAILED);
    }

    @ParameterizedTest
    @CsvSource({"NPP,true,false", "INTERNAL,false,false", "NPP,false,true"})
    void notedInternalOrFreshRowsAreIgnored(Rail rail, boolean noted, boolean fresh) {
        PaymentOrder order = order(SUBMITTED);
        order.setRail(rail);
        if (noted) {
            order.setReconcileNote("Inspect manually");
        }
        if (fresh) {
            order.setUpdatedAt(Instant.now());
        }
        select(order);

        sweeper.sweep();

        verifyNoInteractions(accounts, ledger, events);
        verify(orders, never()).save(any());
    }

    @Test
    void changedSelectionIsSkippedAfterTakingTheLock() {
        select(order(PROCESSING));
        PaymentOrder fresh = row();
        fresh.transitTo(SUBMITTED);
        fresh.setUpdatedAt(STALE);
        store.save(fresh);

        sweeper.sweep();

        verifyNoInteractions(accounts, ledger, events);
        verify(orders, never()).save(any());
        assertThat(row().getStatus()).isEqualTo(SUBMITTED);
    }

    @Test
    void claimChangedSinceSelectionDefersWorkToTheNextSweep() {
        select(order(SUBMITTED));
        PaymentOrder fresh = row();
        fresh.setRailResult("SETTLED");
        store.save(fresh);

        sweeper.sweep();

        verifyNoInteractions(accounts, ledger, events);
        verify(orders, never()).save(any());
    }

    private void select(PaymentOrder order) {
        store.insert(order);
        PaymentOrder snapshot = row();
        when(orders.findByStatusInAndUpdatedAtBefore(anyCollection(), any()))
                .thenReturn(List.of(snapshot));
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
        order.setUpdatedAt(STALE);
        return order;
    }
}
