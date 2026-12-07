package com.payflow.payment.service;

/**
 * {@link PaymentService#startProcessing} 的分派结果, 决定 PaymentWorkflow 的后续步骤。
 */
public enum ProcessingRoute {
    /** 订单已不是 PENDING 或已标记对账: 不做任何资金操作 */
    SKIP,
    /** 外部清算渠道: 订单仍是 PENDING, 由工作流通过 RailProcessing 提交, 再等待 rail.settlement 的结算信号 */
    EXTERNAL,
    /** 内部转账: 订单已在账户锁内从 PENDING 推进到 PROCESSING, 由工作流执行 冻结 → 记账 → 转账 */
    INTERNAL,
    /** 付款账户锁繁忙: 订单仍是 PENDING, 没有冻结任何资金, 工作流直接标记 FAILED */
    ACCOUNT_BUSY
}
