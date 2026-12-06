package com.payflow.payment.service;

import com.payflow.payment.audit.AuditService;
import com.payflow.payment.client.AccountClient;
import com.payflow.payment.domain.PaymentOrder;
import com.payflow.payment.domain.PaymentStatus;
import com.payflow.payment.mq.PaymentEventProducer;
import com.payflow.payment.repository.PaymentOrderRepository;
import com.payflow.payment.routing.Payee;
import com.payflow.payment.routing.PayeeRepository;
import feign.FeignException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;

@Service
class RailSubmissionService {
    private static final Logger log = LoggerFactory.getLogger(RailSubmissionService.class);
    private final PaymentOrderRepository orders;
    private final PayeeRepository payees;
    private final AccountClient accounts;
    private final PaymentEventProducer events;
    private final RailAccountLock locks;
    private final RailReconciliation reconciliation;
    private final AuditService audit;

    RailSubmissionService(PaymentOrderRepository orders, PayeeRepository payees, AccountClient accounts,
                          PaymentEventProducer events, RailAccountLock locks, RailReconciliation reconciliation,
                          AuditService audit) {
        this.orders = orders;
        this.payees = payees;
        this.accounts = accounts;
        this.events = events;
        this.locks = locks;
        this.reconciliation = reconciliation;
        this.audit = audit;
    }

    void submit(PaymentOrder candidate) {
        String id = candidate.getPaymentId();
        if (!locks.run(candidate.getFromAccount(), () -> submitUnderLock(id))) {
            PaymentOrder order = orders.findByPaymentId(id).orElseThrow();
            if (canStartSubmission(order)) {
                try {
                    fail(order, "Account lock busy");
                } catch (OptimisticLockingFailureException lostClaim) {
                    // A worker advanced the order after the lock-miss read.
                    log.info("Payment {} advanced by another worker after the lock miss: {}", id, lostClaim.getMessage());
                }
            }
        }
    }

    private boolean canStartSubmission(PaymentOrder order) {
        return order.getRail().isExternal() && order.getStatus() == PaymentStatus.PENDING
                && order.getReconcileNote() == null;
    }

    private void submitUnderLock(String id) {
        PaymentOrder order = orders.findByPaymentId(id).orElseThrow();
        if (!canStartSubmission(order)) {
            return;
        }
        try {
            order.transitTo(PaymentStatus.PROCESSING);
            try {
                order = orders.save(order);
            } catch (OptimisticLockingFailureException lostClaim) {
                log.info("Payment {} claimed by another worker before PROCESSING: {}", id, lostClaim.getMessage());
                return;
            }
            audit.log("PAYMENT_PROCESSING", "PAYMENT", id, null, "SUCCESS", null);
            accounts.createHold(id, order.getFromAccount(), order.getAmount());
            audit.log("HOLD_FUNDS", "PAYMENT", id, "amount=" + order.getAmount(), "SUCCESS", null);

            // This save arbitrates submission vs cancellation, even if our lock lease expired.
            order.transitTo(PaymentStatus.SUBMITTED);
            order = orders.save(order);
            publish(order);
            audit.log("SUBMITTED_TO_RAIL", "PAYMENT", id, order.getRail().name(), "SUCCESS", null);
        } catch (RuntimeException ex) {
            String reason = reasonOf(ex);
            log.warn("External submission of payment {} failed: {}", id, reason, ex);
            // Both a remote call and a database commit can succeed before their replies are lost.
            PaymentOrder fresh = orders.findByPaymentId(id).orElseThrow();
            if (fresh.getReconcileNote() != null) {
                log.warn("Payment {} is pending reconciliation; leaving it untouched", id);
                return;
            }
            switch (fresh.getStatus()) {
                case SUBMITTED -> audit.log("RAIL_SUBMIT_FAILED", "PAYMENT", id, reason, "FAILED", null);
                case PROCESSING -> {
                    if (!(ex instanceof FeignException feign && reconciliation.recordBusinessConflict(fresh, feign))) {
                        cancelBeforeSubmission(fresh, reason);
                    }
                }
                case PENDING -> fail(fresh, reason);
                default -> log.info("Payment {} is {}; cancellation or settlement already owns it", id, fresh.getStatus());
            }
        }
    }

    void publish(PaymentOrder order) {
        Payee payee = payees.findByPayeeId(order.getToAccount()).orElseThrow();
        events.sendRailSubmission(order, payee);
    }

    void cancelBeforeSubmission(PaymentOrder order, String reason) {
        order.transitTo(PaymentStatus.CANCELLING);
        try {
            order = orders.save(order);
        } catch (OptimisticLockingFailureException lostClaim) {
            log.info("Payment {} cancellation lost the claim to another worker: {}",
                    order.getPaymentId(), lostClaim.getMessage());
            return;
        }
        audit.log("CANCEL_BEFORE_SUBMIT", "PAYMENT", order.getPaymentId(), reason, "FAILED", null);
        finishCancellation(order, reason);
    }

    void finishCancellation(PaymentOrder order, String reason) {
        try {
            accounts.releaseHold(order.getPaymentId(), order.getFromAccount());
        } catch (FeignException ex) {
            if (reconciliation.recordBusinessConflict(order, ex)) {
                log.error("Releasing the hold for payment {} hit a business conflict", order.getPaymentId(), ex);
                return;
            }
            log.warn("Releasing the hold for payment {} failed; it stays CANCELLING for retry: {}",
                    order.getPaymentId(), reasonOf(ex), ex);
            throw ex;
        }
        audit.log("RELEASE_HOLD", "PAYMENT", order.getPaymentId(), null, "SUCCESS", null);
        fail(order, "Cancelled before rail submission: " + reason);
    }

    private static String reasonOf(Throwable ex) {
        String message = ex.getMessage();
        return message == null || message.isBlank() ? ex.getClass().getSimpleName() : message;
    }

    private void fail(PaymentOrder order, String reason) {
        order.transitTo(PaymentStatus.FAILED);
        order = orders.save(order);
        events.sendPaymentFailed(order, reason);
        audit.log("PAYMENT_FAILED", "PAYMENT", order.getPaymentId(), reason, "FAILED", null);
    }
}
