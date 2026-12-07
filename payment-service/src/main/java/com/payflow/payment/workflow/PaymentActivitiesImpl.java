package com.payflow.payment.workflow;

import com.payflow.payment.audit.AuditService;
import com.payflow.payment.client.AccountClient;
import com.payflow.payment.client.LedgerClient;
import com.payflow.payment.domain.PaymentOrder;
import com.payflow.payment.domain.PaymentStatus;
import com.payflow.payment.mq.PaymentEventProducer;
import com.payflow.payment.mq.RailSettlement;
import com.payflow.payment.repository.PaymentOrderRepository;
import com.payflow.payment.service.PaymentService;
import com.payflow.payment.service.ProcessingRoute;
import com.payflow.payment.service.RailProcessing;
import com.payflow.payment.service.RailProgress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class PaymentActivitiesImpl implements PaymentActivities {

    private static final Logger log = LoggerFactory.getLogger(PaymentActivitiesImpl.class);

    private final PaymentService paymentService;
    private final RailProcessing railProcessing;
    private final AccountClient accountClient;
    private final LedgerClient ledgerClient;
    private final PaymentOrderRepository paymentOrderRepository;
    private final PaymentEventProducer eventProducer;
    private final AuditService auditService;

    public PaymentActivitiesImpl(PaymentService paymentService,
                                 RailProcessing railProcessing,
                                 AccountClient accountClient,
                                 LedgerClient ledgerClient,
                                 PaymentOrderRepository paymentOrderRepository,
                                 PaymentEventProducer eventProducer,
                                 AuditService auditService) {
        this.paymentService = paymentService;
        this.railProcessing = railProcessing;
        this.accountClient = accountClient;
        this.ledgerClient = ledgerClient;
        this.paymentOrderRepository = paymentOrderRepository;
        this.eventProducer = eventProducer;
        this.auditService = auditService;
    }

    @Override
    public ProcessingRoute startProcessing(String paymentId) {
        return paymentService.startProcessing(paymentId);
    }

    @Override
    public RailProgress submitToRail(String paymentId) {
        return railProcessing.submit(paymentId);
    }

    @Override
    public RailProgress applySettlement(RailSettlement settlement) {
        return railProcessing.settle(settlement);
    }

    @Override
    public RailProgress recheckRail(String paymentId) {
        return railProcessing.recheck(paymentId);
    }

    @Override
    public void freezeAmount(String paymentId, String accountId, Long amount) {
        log.info("Freezing amount {} for account {}", amount, accountId);
        accountClient.freezeAmount(accountId, amount);
        auditService.log("FREEZE_AMOUNT", "PAYMENT", paymentId,
                "account=" + accountId + " amount=" + amount, "SUCCESS", null);
    }

    @Override
    public void createLedgerEntry(String paymentId, String fromAccount, String toAccount, Long amount) {
        log.info("Creating ledger entry for payment {}", paymentId);
        ledgerClient.createEntry(paymentId, fromAccount, toAccount, amount);
        auditService.log("CREATE_LEDGER_ENTRY", "PAYMENT", paymentId,
                "debit=" + fromAccount + " credit=" + toAccount, "SUCCESS", null);
    }

    @Override
    public void transfer(String paymentId, String fromAccount, String toAccount, Long amount) {
        log.info("Executing transfer from {} to {} amount {}", fromAccount, toAccount, amount);
        accountClient.transfer(fromAccount, toAccount, amount);
        auditService.log("TRANSFER", "PAYMENT", paymentId,
                "from=" + fromAccount + " to=" + toAccount + " amount=" + amount, "SUCCESS", null);
    }

    @Override
    public void startCompensation(String paymentId, String reason) {
        auditService.log("COMPENSATION_START", "PAYMENT", paymentId, reason, "INFO", null);
    }

    @Override
    public void reverseLedgerEntry(String paymentId, String fromAccount, String toAccount, Long amount) {
        try {
            ledgerClient.reverseEntry(paymentId, fromAccount, toAccount, amount);
            auditService.log("REVERSE_LEDGER", "PAYMENT", paymentId, null, "SUCCESS", null);
        } catch (Exception ex) {
            log.error("Payment {} compensation: ledger reversal failed — manual intervention required: {}",
                    paymentId, ex.getMessage());
            auditService.log("REVERSE_LEDGER", "PAYMENT", paymentId, ex.getMessage(), "FAILED", null);
        }
    }

    @Override
    public void unfreezeAmount(String paymentId, String accountId, Long amount) {
        try {
            accountClient.unfreezeAmount(accountId, amount);
            auditService.log("UNFREEZE_AMOUNT", "PAYMENT", paymentId, null, "SUCCESS", null);
        } catch (Exception ex) {
            log.error("Payment {} compensation: unfreeze failed — manual intervention required: {}",
                    paymentId, ex.getMessage());
            auditService.log("UNFREEZE_AMOUNT", "PAYMENT", paymentId, ex.getMessage(), "FAILED", null);
        }
    }

    @Override
    public void markCompleted(String paymentId) {
        PaymentOrder order = findOrder(paymentId);
        if (order.getStatus() == PaymentStatus.COMPLETED) {
            return; // Activity 重试: 上次已成功写入
        }
        order.transitTo(PaymentStatus.COMPLETED);
        paymentOrderRepository.save(order);
        auditService.log("PAYMENT_COMPLETED", "PAYMENT", paymentId, null, "SUCCESS", null);
        log.info("Payment {} completed", paymentId);
    }

    @Override
    public void markFailed(String paymentId, String reason) {
        PaymentOrder order = findOrder(paymentId);
        if (order.getStatus() == PaymentStatus.FAILED) {
            return; // Activity 重试: 上次已成功写入
        }
        order.transitTo(PaymentStatus.FAILED);
        paymentOrderRepository.save(order);
        auditService.log("PAYMENT_FAILED", "PAYMENT", paymentId, reason, "FAILED", null);
        log.error("Payment {} failed: {}", paymentId, reason);
    }

    /**
     * 转账已成功的订单, 尝试把状态改成 COMPLETED.
     * 失败也只是记录日志 — 由对账作业兜底, 不能再触发补偿.
     */
    @Override
    public void markReconcileRequired(String paymentId, String reason) {
        log.error("Payment {} post-transfer state update failed — manual reconciliation required: {}",
                paymentId, reason);
        auditService.log("RECONCILE_REQUIRED", "PAYMENT", paymentId,
                "transfer succeeded but state save failed: " + reason, "FAILED", null);
        try {
            PaymentOrder fresh = findOrder(paymentId);
            if (fresh.getStatus() == PaymentStatus.COMPLETED) {
                return;
            }
            if (fresh.getStatus().canTransitTo(PaymentStatus.COMPLETED)) {
                fresh.transitTo(PaymentStatus.COMPLETED);
                fresh = paymentOrderRepository.save(fresh);
                eventProducer.sendPaymentCompleted(fresh);
                auditService.log("PAYMENT_COMPLETED", "PAYMENT", paymentId,
                        "finalized after post-transfer recovery", "SUCCESS", null);
            } else {
                log.error("Payment {} stuck in {} after successful transfer — manual intervention required",
                        paymentId, fresh.getStatus());
            }
        } catch (Exception ex) {
            log.error("Payment {} finalize attempt failed: {}", paymentId, ex.getMessage());
        }
    }

    @Override
    public void sendCompletedNotification(String paymentId) {
        eventProducer.sendPaymentCompleted(findOrder(paymentId));
    }

    @Override
    public void sendFailedNotification(String paymentId, String reason) {
        eventProducer.sendPaymentFailed(findOrder(paymentId), reason);
    }

    private PaymentOrder findOrder(String paymentId) {
        return paymentService.getPayment(paymentId);
    }
}
