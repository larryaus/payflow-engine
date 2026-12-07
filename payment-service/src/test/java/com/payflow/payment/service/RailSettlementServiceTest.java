package com.payflow.payment.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payflow.payment.audit.AuditService;
import com.payflow.payment.client.AccountClient;
import com.payflow.payment.client.LedgerClient;
import com.payflow.payment.domain.PaymentOrder;
import com.payflow.payment.domain.PaymentStatus;
import com.payflow.payment.mq.PaymentEventProducer;
import com.payflow.payment.mq.RailSettlement;
import com.payflow.payment.mq.RailSettlementConsumer;
import com.payflow.payment.repository.PaymentOrderRepository;
import com.payflow.payment.routing.Rail;
import com.payflow.payment.service.PaymentServiceTest.VersionedOrderStore;
import com.payflow.payment.workflow.PaymentWorkflow;
import com.payflow.payment.workflow.PaymentWorkflowIds;
import feign.FeignException;
import io.temporal.api.common.v1.WorkflowExecution;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowNotFoundException;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import static com.payflow.payment.domain.PaymentStatus.COMPLETED;
import static com.payflow.payment.domain.PaymentStatus.FAILED;
import static com.payflow.payment.domain.PaymentStatus.SUBMITTED;
import static com.payflow.payment.mq.RailSettlement.Result.REJECTED;
import static com.payflow.payment.mq.RailSettlement.Result.SETTLED;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RailSettlementServiceTest {
    private static final String ID = "PAY-1";
    private static final String FROM = "acc001";
    private static final String CREDIT = "SETTLE_NPP";
    private static final long AMOUNT = 800L;
    private final VersionedOrderStore store = new VersionedOrderStore();
    private final PaymentOrderRepository orders = mock(PaymentOrderRepository.class);
    private final AccountClient accounts = mock(AccountClient.class);
    private final LedgerClient ledger = mock(LedgerClient.class);
    private final PaymentEventProducer events = mock(PaymentEventProducer.class);
    private final RailAccountLock locks = mock(RailAccountLock.class);
    private final AuditService audit = mock(AuditService.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final RailSettlementService service = new RailSettlementService(orders, accounts, ledger, events,
            locks, new RailReconciliation(orders, audit, mapper), audit);
    private final WorkflowClient workflows = mock(WorkflowClient.class);
    private final PaymentWorkflow workflow = mock(PaymentWorkflow.class);
    private final RailSettlementConsumer consumer = new RailSettlementConsumer(mapper, service, workflows);

    @BeforeEach
    void setUp() {
        when(orders.findByPaymentId(ID)).thenAnswer(inv -> store.find(ID));
        when(orders.save(any())).thenAnswer(inv -> store.save(inv.getArgument(0)));
        when(locks.run(eq(FROM), any())).thenAnswer(inv -> {
            inv.<Runnable>getArgument(1).run();
            return true;
        });
        seed(SUBMITTED, null);
        when(workflows.newWorkflowStub(PaymentWorkflow.class, PaymentWorkflowIds.of(ID))).thenReturn(workflow);
    }

    @Test
    void settledClaimsThenCreatesLedgerThenCapturesThenCompletes() {
        service.handle(event(SETTLED));

        PaymentOrder row = row();
        assertThat(row.getStatus()).isEqualTo(COMPLETED);
        assertThat(row.getRailResult()).isEqualTo("SETTLED");
        assertThat(row.getRailReference()).isEqualTo("ref-1");
        InOrder flow = inOrder(orders, ledger, accounts, events);
        flow.verify(orders).save(argThat(o -> o.getStatus() == SUBMITTED && "SETTLED".equals(o.getRailResult())));
        flow.verify(ledger).createEntry(ID, FROM, CREDIT, AMOUNT);
        flow.verify(accounts).captureHold(ID, CREDIT);
        flow.verify(orders).save(argThat(o -> o.getStatus() == COMPLETED));
        flow.verify(events).sendPaymentCompleted(any());
        verifyNoMoreInteractions(ledger, accounts);
    }

    @Test
    void rejectedClaimsThenReleasesBeforeFailing() {
        service.handle(event(REJECTED));

        assertThat(row().getStatus()).isEqualTo(FAILED);
        assertThat(row().getRailResultReason()).isEqualTo("AC04");
        InOrder flow = inOrder(orders, accounts, events);
        flow.verify(orders).save(argThat(o -> o.getStatus() == SUBMITTED && "REJECTED".equals(o.getRailResult())));
        flow.verify(accounts).releaseHold(ID, FROM);
        flow.verify(orders).save(argThat(o -> o.getStatus() == FAILED));
        flow.verify(events).sendPaymentFailed(any(), contains("AC04"));
        verifyNoInteractions(ledger);
    }

    @Test
    void rejectionWithoutAReasonIsReportedAsSuch() {
        service.handle(new RailSettlement(ID, Rail.NPP, REJECTED, "ref-1", null));

        assertThat(row().getStatus()).isEqualTo(FAILED);
        verify(events).sendPaymentFailed(any(), eq("NPP rejected: no reason given"));
        verify(audit).log(eq("PAYMENT_FAILED"), eq("PAYMENT"), eq(ID), eq("NPP rejected: no reason given"),
                eq("FAILED"), isNull());
    }

    @Test
    void unknownPaymentIsIgnored() {
        service.handle(new RailSettlement("unknown", Rail.NPP, SETTLED, null, null));
        verifyNoInteractions(locks, ledger, accounts, events);
    }

    @Test
    void busyAccountLockLeavesTheEventRetryable() {
        doReturn(false).when(locks).run(eq(FROM), any());
        assertThatThrownBy(() -> service.handle(event(SETTLED))).isInstanceOf(IllegalStateException.class);
        verify(orders, never()).save(any());
        verifyNoInteractions(ledger, accounts, events);
    }

    @Test
    void failureToSaveTheClaimPreventsEitherMoneyMovement() {
        store.failNextSaveOf(SUBMITTED);
        assertThatThrownBy(() -> service.handle(event(SETTLED))).hasMessageContaining("simulated DB failure");
        assertThat(row().getRailResult()).isNull();
        verifyNoInteractions(ledger, accounts, events);
    }

    @ParameterizedTest
    @CsvSource({"COMPLETED,SETTLED", "FAILED,REJECTED"})
    void terminalDuplicateHasNoSideEffects(PaymentStatus status, RailSettlement.Result result) {
        seed(status, result);
        service.handle(event(result));
        verify(orders, never()).save(any());
        verifyNoInteractions(ledger, accounts, events, audit);
    }

    @ParameterizedTest
    @CsvSource({"SUBMITTED,SETTLED,REJECTED", "COMPLETED,SETTLED,REJECTED", "FAILED,REJECTED,SETTLED"})
    void opposingResultOnlyRecordsReconciliation(PaymentStatus status, RailSettlement.Result winner,
                                                RailSettlement.Result loser) {
        seed(status, winner);
        service.handle(event(loser));
        assertThat(row().getStatus()).isEqualTo(status);
        assertThat(row().getRailResult()).isEqualTo(winner.name());
        assertThat(row().getRailReference()).isEqualTo("original");
        assertThat(row().getReconcileNote()).contains(winner.name(), loser.name());
        verifyNoInteractions(ledger, accounts, events);
    }

    @Test
    void retryAfterCaptureRepeatsSameIdempotentOperationsAndFinalizesOnce() {
        store.failNextSaveOf(COMPLETED);
        assertThatThrownBy(() -> service.handle(event(SETTLED))).hasMessageContaining("simulated DB failure");
        assertThat(row().getStatus()).isEqualTo(SUBMITTED);
        assertThat(row().getRailResult()).isEqualTo("SETTLED");
        assertThat(row().getReconcileNote()).isNull();
        verifyNoInteractions(events);

        service.handle(new RailSettlement(ID, Rail.NPP, SETTLED, "later", null));
        assertThat(row().getStatus()).isEqualTo(COMPLETED);
        assertThat(row().getRailReference()).isEqualTo("ref-1");
        verify(ledger, times(2)).createEntry(ID, FROM, CREDIT, AMOUNT);
        verify(accounts, times(2)).captureHold(ID, CREDIT);
        verifyNoMoreInteractions(ledger, accounts);
        verify(events).sendPaymentCompleted(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"HOLD_CONFLICT", "LEDGER_CONFLICT"})
    void permanent409RecordsANoteAndPreventsFurtherMoneyCalls(String code) {
        FeignException failure = upstream(409, "{\"error_code\":\"" + code + "\"}");
        if (code.equals("HOLD_CONFLICT")) {
            doThrow(failure).when(accounts).captureHold(ID, CREDIT);
        } else {
            doThrow(failure).when(ledger).createEntry(ID, FROM, CREDIT, AMOUNT);
        }

        service.handle(event(SETTLED));
        assertThat(row().getReconcileNote()).contains(code);
        assertThat(row().getStatus()).isEqualTo(SUBMITTED);
        verify(audit).log(eq("RECONCILE_REQUIRED"), eq("PAYMENT"), eq(ID), contains(code), eq("FAILED"), isNull());
        clearInvocations(ledger, accounts, events, orders);

        service.handle(event(SETTLED));
        verifyNoInteractions(ledger, accounts, events);
        verify(orders, never()).save(any());
    }

    @ParameterizedTest
    @CsvSource({"409,CONCURRENT_MODIFICATION", "503,HOLD_CONFLICT", "409,UNKNOWN"})
    void otherFailuresLeaveTheClaimRetryable(int status, String code) {
        FeignException failure = upstream(status, "{\"error_code\":\"" + code + "\"}");
        doThrow(failure).when(accounts).releaseHold(ID, FROM);
        assertThatThrownBy(() -> service.handle(event(REJECTED))).isSameAs(failure);
        assertThat(row().getRailResult()).isEqualTo("REJECTED");
        assertThat(row().getStatus()).isEqualTo(SUBMITTED);
        assertThat(row().getReconcileNote()).isNull();
        verifyNoInteractions(ledger, events);
    }

    @Test
    void permanentConflictWithFailedReconciliationSaveIsRetried() {
        seed(SUBMITTED, SETTLED);
        store.failNextSaveOf(SUBMITTED);
        doThrow(upstream(409, "{\"error_code\":\"HOLD_CONFLICT\"}")).when(accounts).captureHold(ID, CREDIT);
        assertThatThrownBy(() -> service.handle(event(SETTLED))).hasMessageContaining("simulated DB failure");
        assertThat(row().getReconcileNote()).isNull();
        verify(audit, never()).log(eq("RECONCILE_REQUIRED"), any(), any(), any(), any(), any());
        service.handle(event(SETTLED));
        assertThat(row().getReconcileNote()).contains("HOLD_CONFLICT");
    }

    @ParameterizedTest
    @ValueSource(strings = {"INTERNAL", "BECS"})
    void settlementRailMustMatchStoredExternalRail(Rail orderRail) {
        PaymentOrder order = row();
        order.setRail(orderRail);
        store.save(order);
        service.handle(event(SETTLED));
        assertThat(row().getReconcileNote()).contains("NPP", orderRail.name());
        assertThat(row().getRailResult()).isNull();
        verifyNoInteractions(ledger, accounts, events);
    }

    @ParameterizedTest
    @ValueSource(strings = {"COMPLETED", "FAILED", "PROCESSING", "CANCELLING"})
    void unexpectedStatusWithoutAClaimRequiresReconciliation(PaymentStatus status) {
        seed(status, null);
        service.handle(event(SETTLED));
        assertThat(row().getStatus()).isEqualTo(status);
        assertThat(row().getReconcileNote()).contains(status.name());
        verifyNoInteractions(ledger, accounts, events);
    }

    @Test
    void consumerSignalsTheRunningWorkflowInsteadOfTouchingTheOrder() throws Exception {
        consumer.onSettlement(record(ID, "{\"payment_id\":\"PAY-1\",\"rail\":\"NPP\",\"result\":\"SETTLED\","
                + "\"network_reference\":\"ref-1\"}"));

        verify(workflow).railSettled(new RailSettlement(ID, Rail.NPP, SETTLED, "ref-1", null));
        verifyNoInteractions(orders, locks, accounts, ledger, events);
    }

    @Test
    void consumerAllowsAnAbsentReferenceAndBoundsTheStoredReason() throws Exception {
        noRunningWorkflow();
        String payload = "{\"payment_id\":\"PAY-1\",\"rail\":\"NPP\",\"result\":\"REJECTED\",\"reason\":\""
                + "x".repeat(300) + "\"}";
        consumer.onSettlement(record(ID, payload));
        assertThat(row().getStatus()).isEqualTo(FAILED);
        assertThat(row().getRailReference()).isNull();
        assertThat(row().getRailResultReason()).isEqualTo("x".repeat(256));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"payment_id\":\"other\",\"rail\":\"NPP\",\"result\":\"SETTLED\"}",
            "{\"payment_id\":\"PAY-1\",\"rail\":\"INTERNAL\",\"result\":\"SETTLED\"}",
            "{\"payment_id\":\"PAY-1\",\"rail\":\"OTHER\",\"result\":\"SETTLED\"}",
            "{\"payment_id\":\"PAY-1\",\"rail\":\"NPP\",\"result\":\"other\"}",
            "{\"payment_id\":\"PAY-1\",\"rail\":\"NPP\",\"result\":\"SETTLED\",\"network_reference\":3}",
            "{\"payment_id\":\"PAY-1\",\"rail\":\"NPP\",\"result\":\"SETTLED\",\"network_reference\":"
                    + "\"12345678901234567890123456789012345678901234567890123456789012345\"}"
    })
    void malformedEventsNeverReachTheOrder(String payload) {
        assertThatThrownBy(() -> consumer.onSettlement(record(ID, payload))).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(workflows, orders, locks, accounts, ledger, events);
    }

    /** 工作流已经结束: consumer 直接交给 RailSettlementService */
    private void noRunningWorkflow() {
        doThrow(new WorkflowNotFoundException(WorkflowExecution.newBuilder().setWorkflowId(PaymentWorkflowIds.of(ID))
                .build(), "PaymentWorkflow", null)).when(workflow).railSettled(any());
    }

    private ConsumerRecord<String, String> record(String key, String payload) {
        return new ConsumerRecord<>("rail.settlement", 0, 0L, key, payload);
    }

    private void seed(PaymentStatus status, RailSettlement.Result result) {
        PaymentOrder order = new PaymentOrder();
        order.setPaymentId(ID);
        order.setFromAccount(FROM);
        order.setToAccount("payee-directory-id");
        order.setAmount(AMOUNT);
        order.setRail(Rail.NPP);
        order.setStatus(status);
        if (result != null) {
            order.setRailResult(result.name());
            order.setRailReference("original");
        }
        store.insert(order);
    }

    private PaymentOrder row() {
        return store.find(ID).orElseThrow();
    }

    private RailSettlement event(RailSettlement.Result result) {
        return new RailSettlement(ID, Rail.NPP, result, "ref-1", result == REJECTED ? "AC04" : null);
    }

    private FeignException upstream(int status, String body) {
        FeignException failure = mock(FeignException.class);
        when(failure.status()).thenReturn(status);
        when(failure.contentUTF8()).thenReturn(body);
        return failure;
    }
}
