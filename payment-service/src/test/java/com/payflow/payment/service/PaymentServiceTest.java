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
 * startProcessing 的去重与分派 (内部转账在账户锁内认领), 以及外部渠道的提交 (RailProcessing.submit)。
 * 内部转账的 Saga 路径见 PaymentWorkflowTest, 外部渠道在工作流里的结算与定时检查见 RailWorkflowTest。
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
    private RailProcessing rails;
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
        RailAccountLock accountLock = new RailAccountLock(redisson);
        RailReconciliation reconciliation = new RailReconciliation(repository, auditService, new ObjectMapper());
        submission = new RailSubmissionService(repository, payees, accountClient, eventProducer, accountLock,
                reconciliation, auditService);
        RailSettlementService settlement = new RailSettlementService(repository, accountClient, ledgerClient,
                eventProducer, accountLock, reconciliation, auditService);
        rails = new RailProcessing(repository, submission, settlement, accountLock, auditService);
        service = new PaymentService(repository, mock(PaymentCreationPipeline.class), accountLock);

        store.insert(order(PaymentStatus.PENDING));
    }

    @Test
    void internalOrderIsClaimedUnderTheAccountLockWithoutMoneyCalls() throws Exception {
        assertThat(service.startProcessing(PAYMENT_ID)).isEqualTo(ProcessingRoute.INTERNAL);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.PROCESSING);
        InOrder claim = inOrder(lock, repository);
        claim.verify(lock).tryLock(anyLong(), anyLong(), any(TimeUnit.class));
        claim.verify(repository).save(any());
        claim.verify(lock).unlock();
        verifyNoInteractions(accountClient, ledgerClient, eventProducer);
    }

    @Test
    void busyAccountLockLeavesThePendingOrderForTheWorkflowToFail() throws Exception {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(false);
        when(lock.isHeldByCurrentThread()).thenReturn(false);

        assertThat(service.startProcessing(PAYMENT_ID)).isEqualTo(ProcessingRoute.ACCOUNT_BUSY);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.PENDING);
        verifyNoInteractions(accountClient, ledgerClient, eventProducer);
        verify(lock, never()).unlock();
    }

    @Test
    void internalClaimRechecksPendingAfterAcquiringLock() throws Exception {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenAnswer(inv -> {
            anotherWorkerClaimsProcessing();
            return true;
        });

        assertThat(service.startProcessing(PAYMENT_ID)).isEqualTo(ProcessingRoute.SKIP);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.PROCESSING);
        verifyNoInteractions(accountClient, ledgerClient, eventProducer);
        verify(lock).unlock();
    }

    @Test
    void redeliveredStartForNonPendingOrderIsSkipped() {
        store.insert(order(PaymentStatus.PROCESSING));

        assertThat(service.startProcessing(PAYMENT_ID)).isEqualTo(ProcessingRoute.SKIP);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.PROCESSING);
        verifyNoInteractions(accountClient, ledgerClient, eventProducer);
    }

    @Test
    void orderMarkedForReconciliationIsSkipped() {
        PaymentOrder marked = order(PaymentStatus.PENDING);
        marked.setReconcileNote("manual investigation");
        store.insert(marked);

        assertThat(service.startProcessing(PAYMENT_ID)).isEqualTo(ProcessingRoute.SKIP);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.PENDING);
        verifyNoInteractions(accountClient, ledgerClient, eventProducer);
    }

    @Test
    void externalOrderIsOnlyDispatchedForTheWorkflowToSubmit() throws Exception {
        insertExternalPending();

        assertThat(service.startProcessing(PAYMENT_ID)).isEqualTo(ProcessingRoute.EXTERNAL);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.PENDING);
        verify(lock, never()).tryLock(anyLong(), anyLong(), any(TimeUnit.class));
        verify(repository, never()).save(any());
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

        assertThat(rails.submit(PAYMENT_ID)).isEqualTo(RailProgress.IN_FLIGHT);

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

        rails.submit(PAYMENT_ID);

        assertThat(held.get()).isFalse();
        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.FAILED);
        verify(accountClient).createHold(PAYMENT_ID, PAYER, AMOUNT);
        verify(accountClient).releaseHold(PAYMENT_ID, PAYER);
        verify(eventProducer).sendPaymentFailed(any(), anyString());
        verifyNoMoreInteractions(accountClient, eventProducer);
        verifyNoInteractions(ledgerClient);
    }

    @Test
    void ambiguousSubmittedCommitLeavesHoldAndSubmissionForTheRecheck() {
        insertExternalPending();
        store.loseNextSaveReplyOf(PaymentStatus.SUBMITTED);

        rails.submit(PAYMENT_ID);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.SUBMITTED);
        verify(accountClient).createHold(PAYMENT_ID, PAYER, AMOUNT);
        verifyNoMoreInteractions(accountClient);
        verifyNoInteractions(ledgerClient, eventProducer);
        verifyAudited("RAIL_SUBMIT_FAILED", times(1));
    }

    @Test
    void publishFailureLeavesCommittedSubmissionForTheRecheck() {
        insertExternalPending();
        doThrow(new IllegalStateException("lost Kafka acknowledgement"))
                .when(eventProducer).sendRailSubmission(any(), eq(externalPayee));

        rails.submit(PAYMENT_ID);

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

        rails.submit(PAYMENT_ID);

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

        rails.submit(PAYMENT_ID);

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

        assertThatThrownBy(() -> rails.submit(PAYMENT_ID)).isSameAs(databaseUnavailable);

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

        rails.submit(PAYMENT_ID);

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

        rails.submit(PAYMENT_ID);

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

        rails.submit(PAYMENT_ID);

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

        rails.submit(PAYMENT_ID);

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

        rails.submit(PAYMENT_ID);

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.PENDING);
        verifyNoInteractions(accountClient, ledgerClient, eventProducer);
    }

    @Test
    void permanentHoldConflictMarksProcessingOrderForReconciliation() {
        insertExternalPending();
        doThrow(conflict("HOLD_CONFLICT")).when(accountClient).createHold(PAYMENT_ID, PAYER, AMOUNT);

        rails.submit(PAYMENT_ID);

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

        assertThatThrownBy(() -> rails.submit(PAYMENT_ID)).isSameAs(contention);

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
