package com.payflow.payment.workflow;

import com.payflow.payment.service.ProcessingRoute;
import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.failure.ApplicationFailure;
import io.temporal.failure.TemporalFailure;
import io.temporal.workflow.Saga;
import io.temporal.workflow.Workflow;
import org.slf4j.Logger;

import java.time.Duration;

/**
 * 支付异步处理工作流。
 *
 * 只有转账之前的失败才走 Saga 补偿 (逆序: 冲销记账 → 解冻)。转账一旦成功, 资金已经移动,
 * 之后的任何失败 (保存 COMPLETED / 发布 payment.completed) 只记录 RECONCILE_REQUIRED
 * 并尽力把订单改为 COMPLETED, 绝不补偿。
 */
public class PaymentWorkflowImpl implements PaymentWorkflow {

    private static final Logger log = Workflow.getLogger(PaymentWorkflowImpl.class);

    static final String ACCOUNT_BUSY_REASON = "账户繁忙,请稍后重试";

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
    public void processPayment(PaymentWorkflowInput input) {
        String paymentId = input.getPaymentId();

        ProcessingRoute route = activities.startProcessing(paymentId);
        switch (route) {
            case INTERNAL -> processInternal(input);
            case ACCOUNT_BUSY -> fail(paymentId, ACCOUNT_BUSY_REASON);
            case EXTERNAL -> log.info("Payment {} handed to its external rail", paymentId);
            case SKIP -> log.info("Payment {} skipped: already claimed or marked for reconciliation", paymentId);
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
