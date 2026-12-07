package com.payflow.payment.workflow;

import com.payflow.payment.mq.RailSettlement;
import com.payflow.payment.service.ProcessingRoute;
import com.payflow.payment.service.RailProgress;
import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;

@ActivityInterface
public interface PaymentActivities {

    /** 去重 + 分派: 外部渠道返回 EXTERNAL, 内部转账认领 PENDING → PROCESSING */
    @ActivityMethod
    ProcessingRoute startProcessing(String paymentId);

    /** 外部渠道: 认领 PENDING → PROCESSING, 预留资金, 保存 SUBMITTED 后发布 rail.submission */
    @ActivityMethod
    RailProgress submitToRail(String paymentId);

    /** 外部渠道: 先认领结算结果, 再记账 + 扣划预留 (SETTLED) 或释放预留 (REJECTED) */
    @ActivityMethod
    RailProgress applySettlement(RailSettlement settlement);

    /** 外部渠道: 计时器到期仍未结束 — 重新发布 / 继续已认领的结果 / 取消没提交完的订单 */
    @ActivityMethod
    RailProgress recheckRail(String paymentId);

    @ActivityMethod
    void freezeAmount(String paymentId, String accountId, Long amount);

    @ActivityMethod
    void createLedgerEntry(String paymentId, String fromAccount, String toAccount, Long amount);

    @ActivityMethod
    void transfer(String paymentId, String fromAccount, String toAccount, Long amount);

    @ActivityMethod
    void startCompensation(String paymentId, String reason);

    /** 补偿: 失败只记录日志和审计, 不抛出, 后续补偿照常执行 */
    @ActivityMethod
    void reverseLedgerEntry(String paymentId, String fromAccount, String toAccount, Long amount);

    /** 补偿: 失败只记录日志和审计, 不抛出 */
    @ActivityMethod
    void unfreezeAmount(String paymentId, String accountId, Long amount);

    @ActivityMethod
    void markCompleted(String paymentId);

    @ActivityMethod
    void markFailed(String paymentId, String reason);

    /** 转账已成功但收尾失败: 审计 RECONCILE_REQUIRED, 尽力把订单改为 COMPLETED, 绝不补偿 */
    @ActivityMethod
    void markReconcileRequired(String paymentId, String reason);

    @ActivityMethod
    void sendCompletedNotification(String paymentId);

    @ActivityMethod
    void sendFailedNotification(String paymentId, String reason);
}
