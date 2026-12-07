package com.payflow.payment.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payflow.payment.audit.AuditService;
import com.payflow.payment.client.AccountClient;
import com.payflow.payment.client.LedgerClient;
import com.payflow.payment.config.TemporalConfig;
import com.payflow.payment.config.TraceFilter;
import com.payflow.payment.domain.PaymentOrder;
import com.payflow.payment.domain.PaymentStatus;
import com.payflow.payment.exception.PaymentException;
import com.payflow.payment.mq.PaymentEventProducer;
import com.payflow.payment.repository.PaymentOrderRepository;
import com.payflow.payment.routing.Payee;
import com.payflow.payment.routing.PayeeRepository;
import com.payflow.payment.routing.Rail;
import com.payflow.payment.service.PaymentServiceTest.VersionedOrderStore;
import com.payflow.payment.service.pipeline.PaymentCreationPipeline;
import com.payflow.payment.workflow.PaymentActivitiesImpl;
import com.payflow.payment.workflow.PaymentWorkflow;
import com.payflow.payment.workflow.PaymentWorkflowImpl;
import com.payflow.payment.workflow.PaymentWorkflowInput;
import io.temporal.client.WorkflowOptions;
import io.temporal.testing.TestEnvironmentOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.MDC;

import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * PaymentWorkflowImpl 的 Saga 路径, 在 Temporal 内存测试服务里端到端运行:
 * 真实的 PaymentService.startProcessing 与 PaymentActivitiesImpl, 只 mock 远程客户端。
 *
 * 放在 service 包里, 以便复用 PaymentServiceTest.VersionedOrderStore 和包级可见的
 * RailSubmissionService / RailAccountLock。
 */
class PaymentWorkflowTest {

    private static final String TASK_QUEUE = "payment-workflow-test";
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
    private TestWorkflowEnvironment env;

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
        RailSubmissionService submission = new RailSubmissionService(repository, payees, accountClient,
                eventProducer, accountLock, new RailReconciliation(repository, auditService, new ObjectMapper()),
                auditService);
        PaymentService service = new PaymentService(repository, mock(PaymentCreationPipeline.class), submission,
                accountLock);
        PaymentActivitiesImpl activities = new PaymentActivitiesImpl(service, accountClient, ledgerClient,
                repository, eventProducer, auditService);

        env = TestWorkflowEnvironment.newInstance(TestEnvironmentOptions.newBuilder()
                .setWorkflowClientOptions(TemporalConfig.clientOptions())
                .build());
        Worker worker = env.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(PaymentWorkflowImpl.class);
        worker.registerActivitiesImplementations(activities);
        env.start();

        store.insert(order(PaymentStatus.PENDING));
    }

    @AfterEach
    void tearDown() {
        env.close();
        MDC.clear();
    }

    @Test
    void happyPathCompletesWithoutFallingIntoReconciliation() {
        runWorkflow();

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.COMPLETED);
        InOrder flow = inOrder(accountClient, ledgerClient);
        flow.verify(accountClient).freezeAmount(PAYER, AMOUNT);
        flow.verify(ledgerClient).createEntry(PAYMENT_ID, PAYER, PAYEE, AMOUNT);
        flow.verify(accountClient).transfer(PAYER, PAYEE, AMOUNT);
        verify(eventProducer, times(1)).sendPaymentCompleted(any());
        verifyAudited("RECONCILE_REQUIRED", never());
        verifyAudited("COMPENSATION_START", never());
        verifyAudited("PAYMENT_COMPLETED", times(1));
        verify(lock).unlock();
    }

    @Test
    void freezeFailureMarksFailedWithNothingToCompensate() {
        doThrow(new PaymentException("SERVICE_UNAVAILABLE", "down")).when(accountClient).freezeAmount(PAYER, AMOUNT);

        runWorkflow();

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.FAILED);
        verify(accountClient, times(1)).freezeAmount(PAYER, AMOUNT); // not idempotent: never retried
        verify(ledgerClient, never()).createEntry(anyString(), anyString(), anyString(), anyLong());
        verify(ledgerClient, never()).reverseEntry(anyString(), anyString(), anyString(), anyLong());
        verify(accountClient, never()).unfreezeAmount(anyString(), anyLong());
        verify(accountClient, never()).transfer(anyString(), anyString(), anyLong());
        verify(eventProducer).sendPaymentFailed(any(), eq("down"));
    }

    @Test
    void ledgerFailureIsRetriedThenUnfreezes() {
        doThrow(new PaymentException("SERVICE_UNAVAILABLE", "ledger down"))
                .when(ledgerClient).createEntry(PAYMENT_ID, PAYER, PAYEE, AMOUNT);

        runWorkflow();

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.FAILED);
        verify(ledgerClient, times(3)).createEntry(PAYMENT_ID, PAYER, PAYEE, AMOUNT); // idempotent by payment_id
        verify(accountClient).unfreezeAmount(PAYER, AMOUNT);
        verify(ledgerClient, never()).reverseEntry(anyString(), anyString(), anyString(), anyLong());
        verify(accountClient, never()).transfer(anyString(), anyString(), anyLong());
        verify(eventProducer).sendPaymentFailed(any(), eq("ledger down"));
    }

    @Test
    void transferFailureReversesLedgerThenUnfreezes() {
        doThrow(new PaymentException("SERVICE_UNAVAILABLE", "transfer down"))
                .when(accountClient).transfer(PAYER, PAYEE, AMOUNT);

        runWorkflow();

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.FAILED);
        verify(accountClient, times(1)).transfer(PAYER, PAYEE, AMOUNT); // not idempotent: never retried
        InOrder compensation = inOrder(ledgerClient, accountClient);
        compensation.verify(ledgerClient).reverseEntry(PAYMENT_ID, PAYER, PAYEE, AMOUNT);
        compensation.verify(accountClient).unfreezeAmount(PAYER, AMOUNT);
        verifyAudited("COMPENSATION_START", times(1));
        verify(eventProducer).sendPaymentFailed(any(), eq("transfer down"));
    }

    @Test
    void unfreezeStillRunsWhenLedgerReversalFails() {
        doThrow(new PaymentException("SERVICE_UNAVAILABLE", "transfer down"))
                .when(accountClient).transfer(PAYER, PAYEE, AMOUNT);
        doThrow(new PaymentException("SERVICE_UNAVAILABLE", "ledger down"))
                .when(ledgerClient).reverseEntry(PAYMENT_ID, PAYER, PAYEE, AMOUNT);

        runWorkflow();

        verify(accountClient).unfreezeAmount(PAYER, AMOUNT);
        verify(auditService).log(eq("REVERSE_LEDGER"), eq("PAYMENT"), eq(PAYMENT_ID), eq("ledger down"),
                eq("FAILED"), any());
        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.FAILED);
    }

    @Test
    void failureAfterTransferNeverCompensates() {
        doThrow(new RuntimeException("kafka metadata timeout"))
                .when(eventProducer).sendPaymentCompleted(any());

        runWorkflow();

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.COMPLETED);
        verify(ledgerClient, never()).reverseEntry(anyString(), anyString(), anyString(), anyLong());
        verify(accountClient, never()).unfreezeAmount(anyString(), anyLong());
        verifyAudited("COMPENSATION_START", never());
        verifyAudited("RECONCILE_REQUIRED", times(1));
    }

    @Test
    void failedCompletedSaveIsRetriedWithoutCompensation() {
        store.failNextSaveOf(PaymentStatus.COMPLETED);

        runWorkflow();

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.COMPLETED);
        verify(accountClient, never()).unfreezeAmount(anyString(), anyLong());
        verify(ledgerClient, never()).reverseEntry(anyString(), anyString(), anyString(), anyLong());
        verifyAudited("RECONCILE_REQUIRED", never());
        verify(eventProducer, times(1)).sendPaymentCompleted(any());
    }

    @Test
    void completedSaveThatKeepsFailingIsFinalizedFromAFreshRead() {
        AtomicInteger failedCompletedSaves = new AtomicInteger();
        doAnswer(inv -> {
            PaymentOrder order = inv.getArgument(0);
            if (order.getStatus() == PaymentStatus.COMPLETED && failedCompletedSaves.getAndIncrement() < 3) {
                throw new IllegalStateException("simulated DB failure saving COMPLETED");
            }
            return store.save(order);
        }).when(repository).save(any());

        runWorkflow();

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

        runWorkflow();

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.FAILED);
        verifyNoInteractions(accountClient, ledgerClient);
        verify(eventProducer).sendPaymentFailed(any(), anyString());
        verify(lock, never()).unlock();
    }

    @Test
    void nonPendingOrderIsSkipped() {
        store.insert(order(PaymentStatus.PROCESSING));

        runWorkflow();

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.PROCESSING);
        verifyNoInteractions(accountClient, ledgerClient, eventProducer);
    }

    @Test
    void externalPaymentIsHandedToItsRailWithoutInternalMoneyCalls() {
        PaymentOrder order = order(PaymentStatus.PENDING);
        order.setToAccount(EXTERNAL_PAYEE);
        order.setRail(Rail.NPP);
        store.insert(order);

        runWorkflow();

        assertThat(store.status(PAYMENT_ID)).isEqualTo(PaymentStatus.SUBMITTED);
        verify(accountClient).createHold(PAYMENT_ID, PAYER, AMOUNT);
        verify(eventProducer).sendRailSubmission(any(), eq(externalPayee));
        verify(accountClient, never()).freezeAmount(anyString(), anyLong());
        verify(accountClient, never()).transfer(anyString(), anyString(), anyLong());
        verifyNoInteractions(ledgerClient);
    }

    @Test
    void traceIdReachesActivities() {
        AtomicReference<String> traceInActivity = new AtomicReference<>();
        doAnswer(inv -> {
            traceInActivity.set(MDC.get(TraceFilter.MDC_TRACE_KEY));
            return null;
        }).when(accountClient).freezeAmount(PAYER, AMOUNT);
        MDC.put(TraceFilter.MDC_TRACE_KEY, "trace-from-request");

        runWorkflow();

        assertThat(traceInActivity.get()).isEqualTo("trace-from-request");
    }

    // --- helpers ---

    private void runWorkflow() {
        PaymentWorkflow workflow = env.getWorkflowClient().newWorkflowStub(PaymentWorkflow.class,
                WorkflowOptions.newBuilder()
                        .setWorkflowId("payment-" + PAYMENT_ID)
                        .setTaskQueue(TASK_QUEUE)
                        .build());
        workflow.processPayment(new PaymentWorkflowInput(PAYMENT_ID, PAYER, PAYEE, AMOUNT, null));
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
}
