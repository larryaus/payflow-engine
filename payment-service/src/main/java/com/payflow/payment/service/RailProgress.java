package com.payflow.payment.service;

/**
 * 外部渠道订单在 {@link RailProcessing} 每一步之后的状态, 决定 PaymentWorkflow 是否继续等待。
 */
public enum RailProgress {
    /** 订单仍是 PENDING / PROCESSING / SUBMITTED / CANCELLING: 工作流继续等待结算信号或下一次计时检查 */
    IN_FLIGHT,
    /** 订单已是终态, 或已标记对账: 工作流不再做任何自动处理 */
    FINISHED
}
