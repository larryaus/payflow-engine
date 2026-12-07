package com.payflow.payment.workflow;

import com.payflow.payment.mq.RailSettlement;
import io.temporal.workflow.SignalMethod;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

@WorkflowInterface
public interface PaymentWorkflow {

    @WorkflowMethod
    void processPayment(PaymentWorkflowInput input);

    /** RailSettlementConsumer 把 rail.settlement 上的结算结果投递给订单的工作流 */
    @SignalMethod
    void railSettled(RailSettlement settlement);
}
