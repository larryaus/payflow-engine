package com.payflow.payment.workflow;

/** 每笔支付对应一个工作流, ID 固定为 payment-{paymentId}: 启动时拒绝复用, 结算信号也按它投递 */
public final class PaymentWorkflowIds {

    private PaymentWorkflowIds() {
    }

    public static String of(String paymentId) {
        return "payment-" + paymentId;
    }
}
