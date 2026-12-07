package com.payflow.payment.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payflow.payment.audit.AuditService;
import com.payflow.payment.client.AccountClient;
import com.payflow.payment.client.LedgerClient;
import com.payflow.payment.domain.PaymentOrder;
import com.payflow.payment.domain.PaymentStatus;
import com.payflow.payment.exception.PaymentException;
import com.payflow.payment.mq.PaymentEventProducer;
import com.payflow.payment.repository.PaymentOrderRepository;
import com.payflow.payment.routing.Payee;
import com.payflow.payment.routing.PayeeRepository;
import com.payflow.payment.routing.Rail;
import com.payflow.payment.service.pipeline.PaymentCreationPipeline;
import feign.FeignException;
import feign.Request;
import feign.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * processPaymentAsync 的 Saga 路径。
 *
 * 仓库用一个按 @Version 校验的内存实现代替: 与 JPA 对游离实体的 merge 一样,
 * save() 返回带新版本号的副本, 用旧版本号再次保存会抛乐观锁异常。
 */
class PaymentServiceTest {

    private static final String PAYMENT_ID = "PAY_TEST_1";
    private static final String PAYER = "acc001";
    private static final String PAYEE = "acc002";
    private static final String EXTERNAL_PAYEE = "PAYEE_CBA_01";
    private static final long AMOUNT = 1_000L;

    private VersionedOrderStore store;
    private PaymentOrderRepository repository;
    private AccountClient accountClient;
    private LedgerClient ledgerClient;
    private PaymentEventProducer eventProducer;
    private AuditService auditService;
    private RLock lock;
    private Payee externalPayee;
    private RailSubmissionService submission;
    private PaymentService service;

    @BeforeEach
    void setUp() throws Exception {
        store = new VersionedOrderStore();
        repository = mock(PaymentOrderRepository.class);
        when(repository.findByPaymentId(anyString())).thenAnswer(inv -> store.find(inv.getArgument(0)));
        when(repository.save(any())).thenAnswer(inv -> store.save(inv.getArgument(0)));

        accountClient = mock(AccountClient.class);
        ledgerClient = mock(LedgerClient.class);
        eventProducer = mock(PaymentEventProducer.class);
        auditService = mock(AuditService.class);

        lock = mock(RLock.class);
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        RedissonClient redisson = mock(RedissonClient.class);
        when(redisson.getLock("account:lock:" + PAYER)).thenReturn(lock);

        externalPayee = new Payee();
        PayeeRepository payees = mock(PayeeRepository.class);
        when(payees.findByPayeeId(EXTERNAL_PAYEE)).thenReturn(Optional.of(externalPayee));
        submission = new RailSubmissionService(repository, payees, accountClient, eventProducer,
                new RailAccountLock(redisson), new RailReconciliation(repository, auditService, new ObjectMapper()),
                auditService);
        service = new PaymentService(repository, mock(PaymentCreationPipeline.class), accountClient,
                ledgerClient, eventProducer, redisson, auditService, submission);

        store.insert(order(PaymentStatus.PENDING));
    }

    @Test
    void happyPathCompletesWithoutFallingIntoReconciliation() {
        service.processPaymentAsync(PAYMENT_ID);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.COMPLETED);
        InOrder flow = inOrder(accountClient, ledgerClient);
        flow.verify(accountClient).freezeAmount(PAYER, AMOUNT);
        flow.verify(ledgerClient).createEntry(PAYMENT_ID, PAYER, PAYEE, AMOUNT);
        flow.verify(accountClient).transfer(PAYER, PAYEE, AMOUNT);
        verify(eventProducer, times(1)).sendPaymentCompleted(any());
        verifyAudited("RECONCILE_REQUIRED", never());
        verifyAudited("PAYMENT_COMPLETED", times(1));
        verify(lock).unlock();
    }

    @Test
    void freezeFailureMarksFailedWithNothingToCompensate() {
        doThrow(new PaymentException("SERVICE_UNAVAILABLE", "down")).when(accountClient).freezeAmount(PAYER, AMOUNT);

        service.processPaymentAsync(PAYMENT_ID);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.FAILED);
        verify(ledgerClient, never()).createEntry(anyString(), anyString(), anyString(), anyLong());
        verify(ledgerClient, never()).reverseEntry(anyString(), anyString(), anyString(), anyLong());
        verify(accountClient, never()).unfreezeAmount(anyString(), anyLong());
        verify(accountClient, never()).transfer(anyString(), anyString(), anyLong());
        verify(eventProducer).sendPaymentFailed(any(), eq("down"));
    }

    @Test
    void ledgerFailureUnfreezes() {
        doThrow(new PaymentException("SERVICE_UNAVAILABLE", "ledger down"))
                .when(ledgerClient).createEntry(PAYMENT_ID, PAYER, PAYEE, AMOUNT);

        service.processPaymentAsync(PAYMENT_ID);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.FAILED);
        verify(accountClient).unfreezeAmount(PAYER, AMOUNT);
        verify(ledgerClient, never()).reverseEntry(anyString(), anyString(), anyString(), anyLong());
        verify(accountClient, never()).transfer(anyString(), anyString(), anyLong());
    }

    @Test
    void transferFailureReversesLedgerThenUnfreezes() {
        doThrow(new PaymentException("SERVICE_UNAVAILABLE", "transfer down"))
                .when(accountClient).transfer(PAYER, PAYEE, AMOUNT);

        service.processPaymentAsync(PAYMENT_ID);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.FAILED);
        InOrder compensation = inOrder(ledgerClient, accountClient);
        compensation.verify(ledgerClient).reverseEntry(PAYMENT_ID, PAYER, PAYEE, AMOUNT);
        compensation.verify(accountClient).unfreezeAmount(PAYER, AMOUNT);
        verify(eventProducer).sendPaymentFailed(any(), eq("transfer down"));
    }

    @Test
    void unfreezeStillRunsWhenLedgerReversalFails() {
        doThrow(new PaymentException("SERVICE_UNAVAILABLE", "transfer down"))
                .when(accountClient).transfer(PAYER, PAYEE, AMOUNT);
        doThrow(new PaymentException("SERVICE_UNAVAILABLE", "ledger down"))
                .when(ledgerClient).reverseEntry(PAYMENT_ID, PAYER, PAYEE, AMOUNT);

        service.processPaymentAsync(PAYMENT_ID);

        verify(accountClient).unfreezeAmount(PAYER, AMOUNT);
        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.FAILED);
    }

    @Test
    void failureAfterTransferNeverCompensates() {
        doThrow(new RuntimeException("kafka metadata timeout"))
                .when(eventProducer).sendPaymentCompleted(any());

        service.processPaymentAsync(PAYMENT_ID);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.COMPLETED);
        verify(ledgerClient, never()).reverseEntry(anyString(), anyString(), anyString(), anyLong());
        verify(accountClient, never()).unfreezeAmount(anyString(), anyLong());
        verifyAudited("RECONCILE_REQUIRED", times(1));
    }

    @Test
    void failedCompletedSaveIsFinalizedFromAFreshRead() {
        store.failNextSaveOf(PaymentStatus.COMPLETED);

        service.processPaymentAsync(PAYMENT_ID);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.COMPLETED);
        verify(accountClient, never()).unfreezeAmount(anyString(), anyLong());
        verify(ledgerClient, never()).reverseEntry(anyString(), anyString(), anyString(), anyLong());
        verifyAudited("RECONCILE_REQUIRED", times(1));
        verify(eventProducer, times(1)).sendPaymentCompleted(any());
    }

    @Test
    void busyAccountLockFailsThePendingOrder() throws Exception {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(false);
        when(lock.isHeldByCurrentThread()).thenReturn(false);

        service.processPaymentAsync(PAYMENT_ID);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.FAILED);
        verifyNoInteractions(accountClient, ledgerClient);
        verify(eventProducer).sendPaymentFailed(any(), anyString());
        verify(lock, never()).unlock();
    }

    @Test
    void redeliveredMessageForNonPendingOrderIsSkipped() {
        store.insert(order(PaymentStatus.PROCESSING));

        service.processPaymentAsync(PAYMENT_ID);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.PROCESSING);
        verifyNoInteractions(accountClient, ledgerClient, eventProducer);
    }

    @Test
    void externalSubmissionPersistsProcessingBeforeHoldAndSubmittedBeforePublish() {
        insertExternalPending();
        doAnswer(inv -> {
            assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.PROCESSING);
            return null;
        }).when(accountClient).createHold(PAYMENT_ID, PAYER, AMOUNT);
        doAnswer(inv -> {
            assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.SUBMITTED);
            return null;
        }).when(eventProducer).sendRailSubmission(any(), eq(externalPayee));

        service.processPaymentAsync(PAYMENT_ID);

        InOrder flow = inOrder(accountClient, eventProducer);
        flow.verify(accountClient).createHold(PAYMENT_ID, PAYER, AMOUNT);
        flow.verify(eventProducer).sendRailSubmission(any(), eq(externalPayee));
        verifyNoMoreInteractions(accountClient, eventProducer);
        verifyNoInteractions(ledgerClient);
        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.SUBMITTED);
    }

    @Test
    void ambiguousHoldCommitIsReleasedOnlyAfterCancellationClaim() {
        insertExternalPending();
        AtomicBoolean held = new AtomicBoolean();
        doAnswer(inv -> {
            held.set(true);
            throw new IllegalStateException("lost hold response");
        }).when(accountClient).createHold(PAYMENT_ID, PAYER, AMOUNT);
        doAnswer(inv -> {
            assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.CANCELLING);
            assertThat(held.getAndSet(false)).isTrue();
            return null;
        }).when(accountClient).releaseHold(PAYMENT_ID, PAYER);

        service.processPaymentAsync(PAYMENT_ID);

        assertThat(held.get()).isFalse();
        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.FAILED);
        verify(accountClient).createHold(PAYMENT_ID, PAYER, AMOUNT);
        verify(accountClient).releaseHold(PAYMENT_ID, PAYER);
        verify(eventProducer).sendPaymentFailed(any(), anyString());
        verifyNoMoreInteractions(accountClient, eventProducer);
        verifyNoInteractions(ledgerClient);
    }

    @Test
    void ambiguousSubmittedCommitLeavesHoldAndSubmissionForSweeper() {
        insertExternalPending();
        store.loseNextSaveReplyOf(PaymentStatus.SUBMITTED);

        service.processPaymentAsync(PAYMENT_ID);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.SUBMITTED);
        verify(accountClient).createHold(PAYMENT_ID, PAYER, AMOUNT);
        verifyNoMoreInteractions(accountClient);
        verifyNoInteractions(ledgerClient, eventProducer);
        verifyAudited("RAIL_SUBMIT_FAILED", times(1));
    }

    @Test
    void publishFailureLeavesCommittedSubmissionForSweeper() {
        insertExternalPending();
        doThrow(new IllegalStateException("lost Kafka acknowledgement"))
                .when(eventProducer).sendRailSubmission(any(), eq(externalPayee));

        service.processPaymentAsync(PAYMENT_ID);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.SUBMITTED);
        verify(accountClient).createHold(PAYMENT_ID, PAYER, AMOUNT);
        verify(eventProducer).sendRailSubmission(any(), eq(externalPayee));
        verifyNoMoreInteractions(accountClient, eventProducer);
        verifyNoInteractions(ledgerClient);
        verifyAudited("RAIL_SUBMIT_FAILED", times(1));
    }

    @Test
    void externalSubmissionRechecksPendingAfterAcquiringLock() throws Exception {
        insertExternalPending();
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenAnswer(inv -> {
            anotherWorkerClaimsProcessing();
            return true;
        });

        service.processPaymentAsync(PAYMENT_ID);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.PROCESSING);
        verifyNoInteractions(accountClient, ledgerClient, eventProducer);
        verify(lock).unlock();
    }

    @Test
    void busyExternalPayerLeavesConcurrentProcessingClaimUntouched() throws Exception {
        insertExternalPending();
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenAnswer(inv -> {
            anotherWorkerClaimsProcessing();
            return false;
        });

        service.processPaymentAsync(PAYMENT_ID);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.PROCESSING);
        verifyNoInteractions(accountClient, ledgerClient, eventProducer);
        verify(lock, never()).unlock();
    }

    @Test
    void unavailableRecoveryReadPropagatesWithoutReleasingOrFailing() {
        insertExternalPending();
        IllegalStateException databaseUnavailable = new IllegalStateException("recovery read unavailable");
        doAnswer(inv -> {
            doThrow(databaseUnavailable).when(repository).findByPaymentId(PAYMENT_ID);
            throw new IllegalStateException("hold acknowledgement lost");
        }).when(accountClient).createHold(PAYMENT_ID, PAYER, AMOUNT);

        assertThatThrownBy(() -> service.processPaymentAsync(PAYMENT_ID)).isSameAs(databaseUnavailable);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.PROCESSING);
        verify(accountClient).createHold(PAYMENT_ID, PAYER, AMOUNT);
        verifyNoMoreInteractions(accountClient);
        verifyNoInteractions(ledgerClient, eventProducer);
    }

    @Test
    void cancellationWinsVersionRaceAfterHoldAndPreventsSubmission() {
        insertExternalPending();
        doAnswer(inv -> {
            PaymentOrder updating = inv.getArgument(0);
            if (updating.getStatus() == PaymentStatus.SUBMITTED) {
                // The hold has returned. A canceller claims the stored PROCESSING version
                // before this worker's detached SUBMITTED update reaches the database.
                submission.cancelBeforeSubmission(store.find(PAYMENT_ID).orElseThrow(), "concurrent canceller");
            }
            return store.save(updating);
        }).when(repository).save(any());

        service.processPaymentAsync(PAYMENT_ID);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.FAILED);
        InOrder flow = inOrder(accountClient, eventProducer);
        flow.verify(accountClient).createHold(PAYMENT_ID, PAYER, AMOUNT);
        flow.verify(accountClient).releaseHold(PAYMENT_ID, PAYER);
        flow.verify(eventProducer).sendPaymentFailed(any(), anyString());
        verifyNoMoreInteractions(accountClient, eventProducer);
        verifyNoInteractions(ledgerClient);
    }

    @Test
    void busyExternalPayerFailsStillPendingOrderWithoutMoneyCalls() throws Exception {
        insertExternalPending();
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(false);
        when(lock.isHeldByCurrentThread()).thenReturn(false);

        service.processPaymentAsync(PAYMENT_ID);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.FAILED);
        verifyNoInteractions(accountClient, ledgerClient);
        verify(eventProducer, never()).sendRailSubmission(any(), any());
        verify(eventProducer).sendPaymentFailed(any(), eq("Account lock busy"));
        verify(lock, never()).unlock();
    }

    @Test
    void holdRejectionReasonReachesCancellationAuditAndFailedEvent() {
        insertExternalPending();
        doThrow(badRequest("{\"error_code\":\"INVALID_STATE\",\"message\":\"Insufficient available balance for freeze\"}"))
                .when(accountClient).createHold(PAYMENT_ID, PAYER, AMOUNT);

        service.processPaymentAsync(PAYMENT_ID);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.FAILED);
        verify(accountClient).releaseHold(PAYMENT_ID, PAYER);
        ArgumentCaptor<String> reason = ArgumentCaptor.forClass(String.class);
        verify(eventProducer).sendPaymentFailed(any(), reason.capture());
        assertThat(reason.getValue()).startsWith("Cancelled before rail submission: ")
                .contains("Insufficient available balance for freeze");
        verify(auditService).log(eq("CANCEL_BEFORE_SUBMIT"), eq("PAYMENT"), eq(PAYMENT_ID),
                contains("Insufficient available balance for freeze"), eq("FAILED"), isNull());
        verify(auditService).log(eq("PAYMENT_FAILED"), eq("PAYMENT"), eq(PAYMENT_ID),
                eq(reason.getValue()), eq("FAILED"), isNull());
        verifyNoInteractions(ledgerClient);
    }

    @Test
    void failureWithoutMessageIsReportedByExceptionType() {
        insertExternalPending();
        doThrow(new IllegalStateException()).when(accountClient).createHold(PAYMENT_ID, PAYER, AMOUNT);

        service.processPaymentAsync(PAYMENT_ID);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.FAILED);
        verify(eventProducer).sendPaymentFailed(any(), eq("Cancelled before rail submission: IllegalStateException"));
        verify(auditService).log(eq("CANCEL_BEFORE_SUBMIT"), eq("PAYMENT"), eq(PAYMENT_ID),
                eq("IllegalStateException"), eq("FAILED"), isNull());
    }

    @Test
    void reconciliationNoteAddedWhileWaitingForLockStopsSubmission() throws Exception {
        insertExternalPending();
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenAnswer(inv -> {
            PaymentOrder order = store.find(PAYMENT_ID).orElseThrow();
            order.setReconcileNote("manual investigation");
            store.save(order);
            return true;
        });

        service.processPaymentAsync(PAYMENT_ID);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.PENDING);
        verifyNoInteractions(accountClient, ledgerClient, eventProducer);
    }

    @Test
    void permanentHoldConflictMarksProcessingOrderForReconciliation() {
        insertExternalPending();
        doThrow(conflict("HOLD_CONFLICT")).when(accountClient).createHold(PAYMENT_ID, PAYER, AMOUNT);

        service.processPaymentAsync(PAYMENT_ID);

        PaymentOrder order = store.find(PAYMENT_ID).orElseThrow();
        assertThat(order.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
        assertThat(order.getReconcileNote()).contains("HOLD_CONFLICT");
        verifyAudited("RECONCILE_REQUIRED", times(1));
        verify(accountClient).createHold(PAYMENT_ID, PAYER, AMOUNT);
        verifyNoMoreInteractions(accountClient);
        verifyNoInteractions(ledgerClient, eventProducer);
    }

    @Test
    void transientReleaseConflictLeavesCancellationRetryable() {
        insertExternalPending();
        doThrow(new IllegalStateException("lost hold response"))
                .when(accountClient).createHold(PAYMENT_ID, PAYER, AMOUNT);
        FeignException contention = conflict("CONCURRENT_MODIFICATION");
        doThrow(contention).when(accountClient).releaseHold(PAYMENT_ID, PAYER);

        assertThatThrownBy(() -> service.processPaymentAsync(PAYMENT_ID)).isSameAs(contention);

        PaymentOrder order = store.find(PAYMENT_ID).orElseThrow();
        assertThat(order.getStatus()).isEqualTo(PaymentStatus.CANCELLING);
        assertThat(order.getReconcileNote()).isNull();
        verifyNoInteractions(ledgerClient, eventProducer);
    }

    // --- helpers ---

    private static FeignException badRequest(String body) {
        Request request = Request.create(Request.HttpMethod.POST, "http://account-service/api/v1/accounts/holds",
                Map.of(), null, StandardCharsets.UTF_8, null);
        return FeignException.errorStatus("AccountClient#createHold(String,String,Long)", Response.builder()
                .status(400).reason("Bad Request").request(request).headers(Map.of())
                .body(body, StandardCharsets.UTF_8).build());
    }

    private FeignException conflict(String code) {
        FeignException ex = mock(FeignException.class);
        when(ex.status()).thenReturn(409);
        when(ex.contentUTF8()).thenReturn("{\"error_code\":\"" + code + "\"}");
        return ex;
    }

    private void insertExternalPending() {
        PaymentOrder order = order(PaymentStatus.PENDING);
        order.setToAccount(EXTERNAL_PAYEE);
        order.setRail(Rail.NPP);
        store.insert(order);
    }

    private void anotherWorkerClaimsProcessing() {
        PaymentOrder fresh = store.find(PAYMENT_ID).orElseThrow();
        fresh.transitTo(PaymentStatus.PROCESSING);
        store.save(fresh);
    }

    private void verifyAudited(String action, org.mockito.verification.VerificationMode mode) {
        verify(auditService, mode).log(eq(action), any(), any(), any(), any(), any());
    }

    private static PaymentOrder order(PaymentStatus status) {
        PaymentOrder order = new PaymentOrder();
        order.setPaymentId(PAYMENT_ID);
        order.setIdempotencyKey("key-1");
        order.setFromAccount(PAYER);
        order.setToAccount(PAYEE);
        order.setAmount(AMOUNT);
        order.setPaymentMethod("BANK_TRANSFER");
        order.setStatus(status);
        return order;
    }

    /** 按 @Version 做乐观锁校验的内存"表" */
    static final class VersionedOrderStore {
        private final Map<String, PaymentOrder> rows = new HashMap<>();
        private PaymentStatus failNextSaveOf;
        private PaymentStatus loseNextSaveReplyOf;

        void insert(PaymentOrder order) {
            PaymentOrder row = copy(order);
            ReflectionTestUtils.setField(row, "version", 0L);
            rows.put(order.getPaymentId(), row);
        }

        Optional<PaymentOrder> find(String paymentId) {
            return Optional.ofNullable(rows.get(paymentId)).map(VersionedOrderStore::copy);
        }

        PaymentOrder save(PaymentOrder order) {
            if (order.getStatus() == failNextSaveOf) {
                failNextSaveOf = null;
                throw new RuntimeException("simulated DB failure saving " + order.getStatus());
            }
            PaymentOrder current = rows.get(order.getPaymentId());
            if (!Objects.equals(current.getVersion(), order.getVersion())) {
                throw new ObjectOptimisticLockingFailureException(PaymentOrder.class, order.getPaymentId());
            }
            PaymentOrder row = copy(order);
            ReflectionTestUtils.setField(row, "version", order.getVersion() + 1);
            rows.put(order.getPaymentId(), row);
            if (row.getStatus() == loseNextSaveReplyOf) {
                loseNextSaveReplyOf = null;
                throw new IllegalStateException("simulated lost commit acknowledgement for " + row.getStatus());
            }
            return copy(row);
        }

        void failNextSaveOf(PaymentStatus status) {
            this.failNextSaveOf = status;
        }

        void loseNextSaveReplyOf(PaymentStatus status) {
            this.loseNextSaveReplyOf = status;
        }

        PaymentStatus status(String paymentId) {
            return rows.get(paymentId).getStatus();
        }

        private static PaymentOrder copy(PaymentOrder source) {
            PaymentOrder target = new PaymentOrder();
            for (Field field : PaymentOrder.class.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                field.setAccessible(true);
                try {
                    field.set(target, field.get(source));
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException(e);
                }
            }
            return target;
        }
    }
}
