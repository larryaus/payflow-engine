package com.payflow.payment.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payflow.payment.audit.AuditService;
import com.payflow.payment.client.AccountClient;
import com.payflow.payment.client.LedgerClient;
import com.payflow.payment.config.TemporalConfig;
import com.payflow.payment.config.TraceFilter;
import com.payflow.payment.domain.PaymentOrder;
import com.payflow.payment.domain.PaymentStatus;
import com.payflow.payment.mq.PaymentEventProducer;
import com.payflow.payment.mq.RailSettlementConsumer;
import com.payflow.payment.repository.PaymentOrderRepository;
import com.payflow.payment.routing.Payee;
import com.payflow.payment.routing.PayeeRepository;
import com.payflow.payment.routing.Rail;
import com.payflow.payment.service.PaymentServiceTest.VersionedOrderStore;
import com.payflow.payment.service.pipeline.PaymentCreationPipeline;
import com.payflow.payment.workflow.PaymentActivitiesImpl;
import com.payflow.payment.workflow.PaymentWorkflow;
import com.payflow.payment.workflow.PaymentWorkflowIds;
import com.payflow.payment.workflow.PaymentWorkflowImpl;
import com.payflow.payment.workflow.PaymentWorkflowInput;
import feign.FeignException;
import feign.Request;
import feign.Response;
import io.temporal.api.history.v1.HistoryEvent;
import io.temporal.client.WorkflowOptions;
import io.temporal.testing.TestEnvironmentOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.InOrder;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.MDC;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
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
 * 外部渠道在 PaymentWorkflow 里的完整路径, 在 Temporal 内存测试服务里运行:
 * 提交 → 结算信号 → 动账, 以及取代 RailSweeper 的定时检查 (重新发布、继续已认领的结果、取消没提交完的订单)。
 *
 * 模拟器由 sendRailSubmission 的 mock 扮演: 每次提交按顺序取一个回应, 通过真实的 RailSettlementConsumer
 * 送回 rail.settlement, 所以结算结果和生产环境一样经 signal 到达工作流。测试服务会在工作流只剩计时器时快进时间。
 */
@Timeout(60)
class RailWorkflowTest {

    private static final String TASK_QUEUE = "rail-workflow-test";
    private static final String ID = "PAY_RAIL_1";
    private static final String PAYER = "acc001";
    private static final String PAYEE = "PAYEE_CBA_01";
    private static final String CREDIT = "SETTLE_NPP";
    private static final long AMOUNT = 1_000L;
    private static final Duration RECHECK = Duration.ofMinutes(2);
    private static final String SILENT = "SILENT";

    private final Queue<String> simulator = new ConcurrentLinkedQueue<>();
    private VersionedOrderStore store;
    private PaymentOrderRepository repository;
    private AccountClient accountClient;
    private LedgerClient ledgerClient;
    private PaymentEventProducer eventProducer;
    private AuditService auditService;
    private RLock lock;
    private TestWorkflowEnvironment env;
    private RailSettlementConsumer consumer;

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

        PayeeRepository payees = mock(PayeeRepository.class);
        when(payees.findByPayeeId(PAYEE)).thenReturn(Optional.of(new Payee()));
        RailAccountLock accountLock = new RailAccountLock(redisson);
        RailReconciliation reconciliation = new RailReconciliation(repository, auditService, new ObjectMapper());
        RailSubmissionService submission = new RailSubmissionService(repository, payees, accountClient,
                eventProducer, accountLock, reconciliation, auditService);
        RailSettlementService settlement = new RailSettlementService(repository, accountClient, ledgerClient,
                eventProducer, accountLock, reconciliation, auditService);
        RailProcessing rails = new RailProcessing(repository, submission, settlement, accountLock, auditService);
        PaymentService service = new PaymentService(repository, mock(PaymentCreationPipeline.class), accountLock);
        PaymentActivitiesImpl activities = new PaymentActivitiesImpl(service, rails, accountClient, ledgerClient,
                repository, eventProducer, auditService);

        env = TestWorkflowEnvironment.newInstance(TestEnvironmentOptions.newBuilder()
                .setWorkflowClientOptions(TemporalConfig.clientOptions())
                .build());
        Worker worker = env.newWorker(TASK_QUEUE);
        worker.registerWorkflowImplementationTypes(PaymentWorkflowImpl.class);
        worker.registerActivitiesImplementations(activities);
        env.start();
        consumer = new RailSettlementConsumer(new ObjectMapper(), settlement, env.getWorkflowClient());

        doAnswer(inv -> {
            String reply = simulator.poll();
            if (reply != null && !SILENT.equals(reply)) {
                settle(reply);
            }
            return null;
        }).when(eventProducer).sendRailSubmission(any(), any());

        PaymentOrder order = new PaymentOrder();
        order.setPaymentId(ID);
        order.setIdempotencyKey("key-rail-1");
        order.setFromAccount(PAYER);
        order.setToAccount(PAYEE);
        order.setAmount(AMOUNT);
        order.setPaymentMethod("BANK_TRANSFER");
        order.setRail(Rail.NPP);
        order.setStatus(PaymentStatus.PENDING);
        store.insert(order);
    }

    @AfterEach
    void tearDown() {
        env.close();
        MDC.clear();
    }

    @Test
    void settledSignalCapturesTheHoldWithoutWaitingForTheRecheck() {
        simulator.add("SETTLED");
        long startedAt = env.currentTimeMillis();

        runWorkflow();

        assertThat(env.currentTimeMillis() - startedAt).isLessThan(RECHECK.toMillis());
        PaymentOrder order = row();
        assertThat(order.getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(order.getRailResult()).isEqualTo("SETTLED");
        assertThat(order.getRailReference()).isEqualTo("NPP-" + ID);
        InOrder flow = inOrder(accountClient, eventProducer, ledgerClient);
        flow.verify(accountClient).createHold(ID, PAYER, AMOUNT);
        flow.verify(eventProducer).sendRailSubmission(any(), any());
        flow.verify(ledgerClient).createEntry(ID, PAYER, CREDIT, AMOUNT);
        flow.verify(accountClient).captureHold(ID, CREDIT);
        flow.verify(eventProducer).sendPaymentCompleted(any());
        verify(eventProducer, times(1)).sendRailSubmission(any(), any());
        verify(accountClient, never()).freezeAmount(anyString(), anyLong());
        verify(accountClient, never()).transfer(anyString(), anyString(), anyLong());
        verifyAudited("RAIL_RESUBMITTED", never());
    }

    @Test
    void rejectedSignalReleasesTheHoldAndFails() {
        simulator.add("REJECTED");

        runWorkflow();

        assertThat(row().getStatus()).isEqualTo(PaymentStatus.FAILED);
        InOrder flow = inOrder(accountClient, eventProducer);
        flow.verify(accountClient).createHold(ID, PAYER, AMOUNT);
        flow.verify(accountClient).releaseHold(ID, PAYER);
        flow.verify(eventProducer).sendPaymentFailed(any(), eq("NPP rejected: AC04 closed account"));
        verify(accountClient, never()).captureHold(anyString(), anyString());
        verifyNoInteractions(ledgerClient);
    }

    @Test
    void silentRailIsRepublishedWhenTheRecheckTimerFires() {
        simulator.add(SILENT);
        simulator.add("SETTLED");

        runWorkflow();

        assertThat(row().getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        verify(eventProducer, times(2)).sendRailSubmission(any(), any());
        verify(accountClient, times(1)).createHold(ID, PAYER, AMOUNT);
        verify(accountClient, times(1)).captureHold(ID, CREDIT);
        verifyAudited("RAIL_RESUBMITTED", times(1));
    }

    @Test
    void failedPublishIsRepublishedByTheRecheck() {
        simulator.add("SETTLED");
        doThrow(new IllegalStateException("lost Kafka acknowledgement"))
                .doAnswer(inv -> {
                    settle(simulator.poll());
                    return null;
                })
                .when(eventProducer).sendRailSubmission(any(), any());

        runWorkflow();

        assertThat(row().getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        verify(accountClient, times(1)).createHold(ID, PAYER, AMOUNT);
        verifyAudited("RAIL_SUBMIT_FAILED", times(1));
        verifyAudited("RAIL_RESUBMITTED", times(1));
    }

    @Test
    void submissionInterruptedAfterTheHoldIsCancelledByTheRecheck() {
        doAnswer(inv -> {
            // 预留的应答丢失, 恢复读取也失败: Activity 失败, 订单停在 PROCESSING
            doThrow(new IllegalStateException("database unavailable"))
                    .doAnswer(read -> store.find(read.getArgument(0)))
                    .when(repository).findByPaymentId(ID);
            throw new IllegalStateException("hold acknowledgement lost");
        }).when(accountClient).createHold(ID, PAYER, AMOUNT);

        runWorkflow();

        assertThat(row().getStatus()).isEqualTo(PaymentStatus.FAILED);
        InOrder flow = inOrder(accountClient, repository, eventProducer);
        flow.verify(accountClient).createHold(ID, PAYER, AMOUNT);
        flow.verify(repository).save(argThat(o -> o.getStatus() == PaymentStatus.CANCELLING));
        flow.verify(accountClient).releaseHold(ID, PAYER);
        flow.verify(eventProducer).sendPaymentFailed(any(), contains(RailProcessing.UNFINISHED_SUBMISSION));
        verify(eventProducer, never()).sendRailSubmission(any(), any());
        verifyNoInteractions(ledgerClient);
    }

    @Test
    void cancellationThatCouldNotReleaseIsFinishedByTheRecheck() {
        doThrow(new IllegalStateException("hold acknowledgement lost"))
                .when(accountClient).createHold(ID, PAYER, AMOUNT);
        doThrow(accountConflict("CONCURRENT_MODIFICATION")).doNothing()
                .when(accountClient).releaseHold(ID, PAYER);

        runWorkflow();

        assertThat(row().getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(row().getReconcileNote()).isNull();
        verify(accountClient, times(2)).releaseHold(ID, PAYER);
        verify(eventProducer, times(1)).sendPaymentFailed(any(), anyString());
        verify(eventProducer, never()).sendRailSubmission(any(), any());
        verifyNoInteractions(ledgerClient);
    }

    @Test
    void claimedResultThatKeepsFailingIsResumedByTheRecheckWithoutResubmitting() {
        simulator.add("SETTLED");
        IllegalStateException unavailable = new IllegalStateException("account-service unavailable");
        doThrow(unavailable).doThrow(unavailable).doThrow(unavailable).doNothing()
                .when(accountClient).captureHold(ID, CREDIT);

        runWorkflow();

        assertThat(row().getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        verify(accountClient, times(4)).captureHold(ID, CREDIT);
        verify(ledgerClient, times(4)).createEntry(ID, PAYER, CREDIT, AMOUNT); // idempotent by payment_id
        verify(eventProducer, times(1)).sendRailSubmission(any(), any());
        verify(eventProducer, times(1)).sendPaymentCompleted(any());
        verifyAudited("RAIL_RESUBMITTED", never());
    }

    @Test
    void duplicateSignalWhileTheWorkflowRunsHasNoSideEffects() {
        doAnswer(inv -> {
            settle("SETTLED");
            settle("SETTLED");
            return null;
        }).when(eventProducer).sendRailSubmission(any(), any());

        runWorkflow();

        assertThat(row().getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(row().getReconcileNote()).isNull();
        verify(ledgerClient, times(1)).createEntry(ID, PAYER, CREDIT, AMOUNT);
        verify(accountClient, times(1)).captureHold(ID, CREDIT);
        verify(eventProducer, times(1)).sendPaymentCompleted(any());
    }

    @Test
    void opposingSignalWhileTheWorkflowRunsIsRecordedForReconciliation() {
        doAnswer(inv -> {
            settle("SETTLED");
            settle("REJECTED");
            return null;
        }).when(eventProducer).sendRailSubmission(any(), any());

        runWorkflow();

        assertThat(row().getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(row().getReconcileNote()).contains("Received REJECTED after claiming SETTLED");
        verify(accountClient, never()).releaseHold(anyString(), anyString());
        verifyAudited("RECONCILE_REQUIRED", times(1));
    }

    @Test
    void resultsAfterTheWorkflowEndsAreHandledWithoutIt() {
        simulator.add("SETTLED");
        runWorkflow();

        settle("SETTLED");
        assertThat(row().getReconcileNote()).isNull();
        settle("REJECTED");

        assertThat(row().getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(row().getReconcileNote()).contains("Received REJECTED after claiming SETTLED");
        verify(accountClient, times(1)).captureHold(ID, CREDIT);
        verify(ledgerClient, times(1)).createEntry(ID, PAYER, CREDIT, AMOUNT);
        verify(accountClient, never()).releaseHold(anyString(), anyString());
    }

    @Test
    void longWaitContinuesAsNewAndStillSettles() {
        int recheckRuns = PaymentWorkflowImpl.RAIL_RECHECKS_PER_RUN;
        for (int i = 0; i <= recheckRuns; i++) {
            simulator.add(SILENT); // 首次提交 + 第一轮的全部重新发布
        }
        simulator.add("SETTLED"); // 第二轮的第一次重新发布

        runWorkflow();

        assertThat(row().getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        verify(eventProducer, times(recheckRuns + 2)).sendRailSubmission(any(), any());
        verify(accountClient, times(1)).createHold(ID, PAYER, AMOUNT);
        HistoryEvent started = env.getWorkflowClient().fetchHistory(PaymentWorkflowIds.of(ID)).getEvents().get(0);
        assertThat(started.getWorkflowExecutionStartedEventAttributes().getContinuedExecutionRunId()).isNotEmpty();
    }

    @Test
    void busyPayerLockFailsTheOrderWithoutHoldingOrSubmitting() throws Exception {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(false);
        when(lock.isHeldByCurrentThread()).thenReturn(false);

        runWorkflow();

        assertThat(row().getStatus()).isEqualTo(PaymentStatus.FAILED);
        verify(eventProducer).sendPaymentFailed(any(), eq("Account lock busy"));
        verify(eventProducer, never()).sendRailSubmission(any(), any());
        verifyNoInteractions(accountClient, ledgerClient);
    }

    @Test
    void holdConflictMarksTheOrderForReconciliationAndEndsTheWorkflow() {
        doThrow(accountConflict("HOLD_CONFLICT")).when(accountClient).createHold(ID, PAYER, AMOUNT);

        runWorkflow();

        PaymentOrder order = row();
        assertThat(order.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
        assertThat(order.getReconcileNote()).contains("HOLD_CONFLICT");
        verify(accountClient, never()).releaseHold(anyString(), anyString());
        verify(eventProducer, never()).sendRailSubmission(any(), any());
        verifyNoInteractions(ledgerClient);
    }

    @Test
    void requestTraceReachesTheSettlementActivity() {
        simulator.add("SETTLED");
        AtomicReference<String> traceAtCapture = new AtomicReference<>();
        doAnswer(inv -> {
            traceAtCapture.set(MDC.get(TraceFilter.MDC_TRACE_KEY));
            return null;
        }).when(accountClient).captureHold(ID, CREDIT);
        MDC.put(TraceFilter.MDC_TRACE_KEY, "trace-from-request");

        runWorkflow();

        assertThat(traceAtCapture.get()).isEqualTo("trace-from-request");
    }

    // --- helpers ---

    private void runWorkflow() {
        PaymentWorkflow workflow = env.getWorkflowClient().newWorkflowStub(PaymentWorkflow.class,
                WorkflowOptions.newBuilder()
                        .setWorkflowId(PaymentWorkflowIds.of(ID))
                        .setTaskQueue(TASK_QUEUE)
                        .build());
        PaymentWorkflowInput input = new PaymentWorkflowInput(ID, PAYER, PAYEE, AMOUNT, null);
        input.setRailRecheckInterval(RECHECK);
        workflow.processPayment(input);
    }

    /** 模拟器经 rail.settlement 送回结果 (带着提交时的 X-Trace-Id), 由真实的 consumer 投递 */
    private void settle(String result) {
        String reason = "REJECTED".equals(result) ? ",\"reason\":\"AC04 closed account\"" : "";
        String payload = "{\"payment_id\":\"" + ID + "\",\"rail\":\"NPP\",\"result\":\"" + result
                + "\",\"network_reference\":\"NPP-" + ID + "\"" + reason + "}";
        ConsumerRecord<String, String> record = new ConsumerRecord<>("rail.settlement", 0, 0L, ID, payload);
        String trace = MDC.get(TraceFilter.MDC_TRACE_KEY);
        if (trace != null) {
            record.headers().add(new RecordHeader(TraceFilter.TRACE_HEADER, trace.getBytes(StandardCharsets.UTF_8)));
        }
        Map<String, String> context = MDC.getCopyOfContextMap();
        try {
            consumer.onSettlement(record);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            MDC.setContextMap(context == null ? Collections.emptyMap() : context);
        }
    }

    private static FeignException accountConflict(String code) {
        Request request = Request.create(Request.HttpMethod.POST, "http://account-service/api/v1/accounts/holds",
                Map.of(), null, StandardCharsets.UTF_8, null);
        return FeignException.errorStatus("AccountClient#hold", Response.builder()
                .status(409).reason("Conflict").request(request).headers(Map.of())
                .body("{\"error_code\":\"" + code + "\"}", StandardCharsets.UTF_8).build());
    }

    private PaymentOrder row() {
        return store.find(ID).orElseThrow();
    }

    private void verifyAudited(String action, org.mockito.verification.VerificationMode mode) {
        verify(auditService, mode).log(eq(action), any(), any(), any(), any(), any());
    }
}
