package com.payflow.payment.workflow;

import java.io.Serializable;
import java.time.Duration;

public class PaymentWorkflowInput implements Serializable {

    private String paymentId;
    private String fromAccount;
    private String toAccount;
    private Long amount;
    private String callbackUrl;
    /** 外部渠道多久没有结算结果就重新检查一次 (payflow.rails.resubmit-after), 随输入固定, 保证重放确定 */
    private Duration railRecheckInterval;
    /** continue-as-new 之后的新一轮: 订单已交给外部渠道, 直接继续等待结算 */
    private boolean awaitingRail;

    public PaymentWorkflowInput() {}

    public PaymentWorkflowInput(String paymentId, String fromAccount, String toAccount,
                                Long amount, String callbackUrl) {
        this.paymentId = paymentId;
        this.fromAccount = fromAccount;
        this.toAccount = toAccount;
        this.amount = amount;
        this.callbackUrl = callbackUrl;
    }

    /** continue-as-new 用的副本: 同一笔支付, 标记为已在等待外部渠道 */
    PaymentWorkflowInput continueAwaitingRail() {
        PaymentWorkflowInput next = new PaymentWorkflowInput(paymentId, fromAccount, toAccount, amount, callbackUrl);
        next.railRecheckInterval = railRecheckInterval;
        next.awaitingRail = true;
        return next;
    }

    public String getPaymentId() { return paymentId; }
    public void setPaymentId(String paymentId) { this.paymentId = paymentId; }
    public String getFromAccount() { return fromAccount; }
    public void setFromAccount(String fromAccount) { this.fromAccount = fromAccount; }
    public String getToAccount() { return toAccount; }
    public void setToAccount(String toAccount) { this.toAccount = toAccount; }
    public Long getAmount() { return amount; }
    public void setAmount(Long amount) { this.amount = amount; }
    public String getCallbackUrl() { return callbackUrl; }
    public void setCallbackUrl(String callbackUrl) { this.callbackUrl = callbackUrl; }
    public Duration getRailRecheckInterval() { return railRecheckInterval; }
    public void setRailRecheckInterval(Duration railRecheckInterval) { this.railRecheckInterval = railRecheckInterval; }
    public boolean isAwaitingRail() { return awaitingRail; }
    public void setAwaitingRail(boolean awaitingRail) { this.awaitingRail = awaitingRail; }
}
