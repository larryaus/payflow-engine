package com.payflow.payment.service;

import com.payflow.payment.audit.AuditService;
import com.payflow.payment.domain.PaymentOrder;
import com.payflow.payment.domain.PaymentStatus;
import com.payflow.payment.mq.RailSettlement;
import com.payflow.payment.repository.PaymentOrderRepository;
import org.springframework.stereotype.Service;

import java.time.Instant;

/**
 * 外部渠道 (NPP / BECS / RITS / SWIFT) 在 PaymentWorkflow 里的三个 Activity 入口。
 *
 * 每个入口都可以安全重复执行: 认领靠 @Version 仲裁, 预留 / 扣划 / 释放和记账按 payment_id 幂等,
 * 结算结果先认领再动账。每一步结束时重新读取订单, 告诉工作流是否还需要继续等待。
 */
@Service
public class RailProcessing {
    static final String UNFINISHED_SUBMISSION = "submission did not finish before the rail recheck";
    static final String RESUMED_CANCELLATION = "cancellation resumed by the rail recheck";

    private final PaymentOrderRepository orders;
    private final RailSubmissionService submission;
    private final RailSettlementService settlement;
    private final RailAccountLock locks;
    private final AuditService audit;

    RailProcessing(PaymentOrderRepository orders, RailSubmissionService submission, RailSettlementService settlement,
                   RailAccountLock locks, AuditService audit) {
        this.orders = orders;
        this.submission = submission;
        this.settlement = settlement;
        this.locks = locks;
        this.audit = audit;
    }

    /** 在付款账户锁内认领 PENDING → PROCESSING, 预留资金, 保存 SUBMITTED 后发布 rail.submission */
    public RailProgress submit(String paymentId) {
        PaymentOrder order = orders.findByPaymentId(paymentId).orElse(null);
        if (order != null) {
            submission.submit(order);
        }
        return progressOf(paymentId);
    }

    /** 处理工作流收到的结算信号: 先认领结果, 再记账 + 扣划预留 (SETTLED) 或释放预留 (REJECTED) */
    public RailProgress settle(RailSettlement event) {
        settlement.handle(event);
        return progressOf(event.paymentId());
    }

    /**
     * 计时器到期仍没有完成时由工作流调用 (取代原来的 RailSweeper):
     * 未认领的 SUBMITTED 重新发布, 已认领的结果继续动账, 没提交完的 PROCESSING 取消,
     * CANCELLING 继续释放预留; 在认领之前就失败的 PENDING 再提交一次。
     */
    public RailProgress recheck(String paymentId) {
        PaymentOrder candidate = orders.findByPaymentId(paymentId).orElse(null);
        if (isFinished(candidate)) {
            return RailProgress.FINISHED;
        }
        if (candidate.getStatus() == PaymentStatus.PENDING) {
            return submit(paymentId);
        }
        if (!locks.run(candidate.getFromAccount(), () -> recheckUnderLock(paymentId))) {
            throw new IllegalStateException("Account lock busy for rail recheck " + paymentId);
        }
        return progressOf(paymentId);
    }

    private void recheckUnderLock(String paymentId) {
        PaymentOrder order = orders.findByPaymentId(paymentId).orElse(null);
        if (isFinished(order)) {
            return;
        }
        switch (order.getStatus()) {
            case SUBMITTED -> {
                if (order.getRailResult() != null) {
                    settlement.resume(order);
                } else {
                    submission.publish(order);
                    order.setUpdatedAt(Instant.now());
                    order = orders.save(order);
                    audit.log("RAIL_RESUBMITTED", "PAYMENT", paymentId, null, "SUCCESS", null);
                }
            }
            case PROCESSING -> submission.cancelBeforeSubmission(order, UNFINISHED_SUBMISSION);
            case CANCELLING -> submission.finishCancellation(order, RESUMED_CANCELLATION);
            default -> {
                // PENDING: 下一次检查重新提交
            }
        }
    }

    private RailProgress progressOf(String paymentId) {
        return isFinished(orders.findByPaymentId(paymentId).orElse(null))
                ? RailProgress.FINISHED : RailProgress.IN_FLIGHT;
    }

    private static boolean isFinished(PaymentOrder order) {
        if (order == null || order.getReconcileNote() != null
                || order.getRail() == null || !order.getRail().isExternal()) {
            return true;
        }
        return switch (order.getStatus()) {
            case PENDING, PROCESSING, SUBMITTED, CANCELLING -> false;
            default -> true;
        };
    }
}
