package com.payflow.payment.workflow;

import com.payflow.payment.mq.RailSettlement;
import com.payflow.payment.service.ProcessingRoute;
import com.payflow.payment.service.RailProgress;
import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.failure.ApplicationFailure;
import io.temporal.failure.TemporalFailure;
import io.temporal.workflow.Saga;
import io.temporal.workflow.Workflow;
import org.slf4j.Logger;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.function.Supplier;

/**
 * 支付异步处理工作流。
 *
 * INTERNAL: 只有转账之前的失败才走 Saga 补偿 (逆序: 冲销记账 → 解冻)。转账一旦成功, 资金已经移动,
 * 之后的任何失败 (保存 COMPLETED / 发布 payment.completed) 只记录 RECONCILE_REQUIRED
 * 并尽力把订单改为 COMPLETED, 绝不补偿。
 *
 * 外部渠道: 预留并提交后, 等待 rail.settlement 通过 {@link #railSettled} 送来的结算信号。
 * 每隔 railRecheckInterval 没有结果就做一次检查 (取代原来的 RailSweeper): 重新发布未认领的提交,
 * 继续已认领的结果, 取消没提交完的订单。每一步都可以安全重复, 失败只是等下一次检查。
 */
public class PaymentWorkflowImpl implements PaymentWorkflow {

    private static final Logger log = Workflow.getLogger(PaymentWorkflowImpl.class);

    static final String ACCOUNT_BUSY_REASON = "账户繁忙,请稍后重试";

    static final Duration DEFAULT_RAIL_RECHECK = Duration.ofMinutes(2);

    /** 每一轮最多检查这么多次就 continue-as-new, 让长时间没有结算的订单历史保持有界 */
    public static final int RAIL_RECHECKS_PER_RUN = 100;

    /** 信号处理和工作流方法在同一个确定性的工作流线程里执行, 普通队列即可 */
    private final Queue<RailSettlement> settlements = new ArrayDeque<>();

    /** 状态读写、通知、幂等的记账接口 (按 payment_id + entry_type 去重): 可以安全重试 */
    private final PaymentActivities activities = Workflow.newActivityStub(
            PaymentActivities.class,
            ActivityOptions.newBuilder()
                    .setStartToCloseTimeout(Duration.ofSeconds(30))
                    .setRetryOptions(RetryOptions.newBuilder()
                            .setInitialInterval(Duration.ofSeconds(1))
                            .setMaximumAttempts(3)
                            .build())
                    .build()
    );

    /** 冻结 / 转账 / 解冻不是幂等的: 重试可能重复动账, 所以只执行一次 */
    private final PaymentActivities moneyActivities = Workflow.newActivityStub(
            PaymentActivities.class,
            ActivityOptions.newBuilder()
                    .setStartToCloseTimeout(Duration.ofSeconds(30))
                    .setRetryOptions(RetryOptions.newBuilder()
                            .setMaximumAttempts(1)
                            .build())
                    .build()
    );

    @Override
    public void railSettled(RailSettlement settlement) {
        settlements.add(settlement);
    }

    @Override
    public void processPayment(PaymentWorkflowInput input) {
        String paymentId = input.getPaymentId();

        if (input.isAwaitingRail()) {
            // continue-as-new 之后的新一轮: 订单已经交给外部渠道
            awaitRail(input, RailProgress.IN_FLIGHT);
            return;
        }

        ProcessingRoute route = activities.startProcessing(paymentId);
        switch (route) {
            case INTERNAL -> processInternal(input);
            case EXTERNAL -> awaitRail(input, railStep(paymentId, "submission",
                    () -> activities.submitToRail(paymentId)));
            case ACCOUNT_BUSY -> fail(paymentId, ACCOUNT_BUSY_REASON);
            case SKIP -> log.info("Payment {} skipped: already claimed or marked for reconciliation", paymentId);
        }
    }

    /**
     * 外部渠道: 订单结束 (终态或标记对账) 之前, 结算信号到了就处理信号, 计时器到期就检查一次。
     */
    private void awaitRail(PaymentWorkflowInput input, RailProgress progress) {
        String paymentId = input.getPaymentId();
        Duration recheck = input.getRailRecheckInterval() != null
                ? input.getRailRecheckInterval() : DEFAULT_RAIL_RECHECK;
        int rechecks = 0;

        while (progress != RailProgress.FINISHED) {
            if (Workflow.await(recheck, () -> !settlements.isEmpty())) {
                RailSettlement settlement = settlements.poll();
                progress = railStep(paymentId, "settlement", () -> activities.applySettlement(settlement));
                continue;
            }
            progress = railStep(paymentId, "recheck", () -> activities.recheckRail(paymentId));
            if (progress != RailProgress.FINISHED && ++rechecks >= RAIL_RECHECKS_PER_RUN && settlements.isEmpty()) {
                log.info("Payment {} still awaiting its rail after {} rechecks, continuing as new", paymentId, rechecks);
                Workflow.continueAsNew(input.continueAwaitingRail());
            }
        }

        // 订单已经结束后才到的结果: 重复的不产生副作用, 相反的结果由 applySettlement 写入对账备注
        while (!settlements.isEmpty()) {
            RailSettlement late = settlements.poll();
            railStep(paymentId, "late settlement", () -> activities.applySettlement(late));
        }
        log.info("Payment {} finished on its external rail", paymentId);
    }

    /** 外部渠道的每一步都可以安全重复: 重试用尽后当作仍在途, 交给下一次检查 */
    private RailProgress railStep(String paymentId, String step, Supplier<RailProgress> activity) {
        try {
            return activity.get();
        } catch (ActivityFailure e) {
            log.warn("Payment {} rail {} failed, the next recheck takes over: {}", paymentId, step, reasonOf(e));
            return RailProgress.IN_FLIGHT;
        }
    }

    private void processInternal(PaymentWorkflowInput input) {
        String paymentId = input.getPaymentId();
        String from = input.getFromAccount();
        String to = input.getToAccount();
        Long amount = input.getAmount();

        Saga saga = new Saga(new Saga.Options.Builder()
                .setParallelCompensation(false)
                .setContinueWithError(true)
                .build());

        try {
            // 1. 冻结付款方金额
            moneyActivities.freezeAmount(paymentId, from, amount);
            saga.addCompensation(() -> moneyActivities.unfreezeAmount(paymentId, from, amount));

            // 2. 创建复式记账分录
            activities.createLedgerEntry(paymentId, from, to, amount);
            saga.addCompensation(() -> activities.reverseLedgerEntry(paymentId, from, to, amount));

            // 3. 转账 (从冻结余额扣款, 入账收款方) — 之后不再注册任何补偿
            moneyActivities.transfer(paymentId, from, to, amount);
        } catch (ActivityFailure e) {
            String reason = reasonOf(e);
            log.error("Payment workflow failed for {} before transfer: {}, starting compensation", paymentId, reason);
            activities.startCompensation(paymentId, reason);
            try {
                saga.compensate();
            } catch (Saga.CompensationException ce) {
                log.error("Payment {} compensation incomplete — manual intervention required: {}",
                        paymentId, ce.getMessage());
            }
            fail(paymentId, reason);
            return;
        }

        // 4. 资金已经移动: 收尾失败只能对账, 绝不补偿
        try {
            activities.markCompleted(paymentId);
            activities.sendCompletedNotification(paymentId);
        } catch (ActivityFailure e) {
            activities.markReconcileRequired(paymentId, reasonOf(e));
            return;
        }

        log.info("Payment workflow completed for {}", paymentId);
    }

    private void fail(String paymentId, String reason) {
        activities.markFailed(paymentId, reason);
        activities.sendFailedNotification(paymentId, reason);
    }

    /** 取 Activity 抛出的原始异常信息; 没有信息时用异常类型名 */
    static String reasonOf(ActivityFailure failure) {
        Throwable cause = failure.getCause();
        if (cause instanceof ApplicationFailure app) {
            String type = app.getType();
            return messageOr(app.getOriginalMessage(), type.substring(type.lastIndexOf('.') + 1));
        }
        if (cause instanceof TemporalFailure temporal) {
            return messageOr(temporal.getOriginalMessage(), cause.getClass().getSimpleName());
        }
        return messageOr(failure.getOriginalMessage(), failure.getClass().getSimpleName());
    }

    private static String messageOr(String message, String fallback) {
        return message == null || message.isBlank() ? fallback : message;
    }
}
