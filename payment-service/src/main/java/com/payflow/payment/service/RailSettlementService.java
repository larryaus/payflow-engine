package com.payflow.payment.service;

import com.payflow.payment.audit.AuditService;
import com.payflow.payment.client.AccountClient;
import com.payflow.payment.client.LedgerClient;
import com.payflow.payment.domain.PaymentOrder;
import com.payflow.payment.domain.PaymentStatus;
import com.payflow.payment.mq.PaymentEventProducer;
import com.payflow.payment.mq.RailSettlement;
import com.payflow.payment.repository.PaymentOrderRepository;
import feign.FeignException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;

@Service
public class RailSettlementService {
    private static final Logger log = LoggerFactory.getLogger(RailSettlementService.class);
    private final PaymentOrderRepository orders;
    private final AccountClient accounts;
    private final LedgerClient ledger;
    private final PaymentEventProducer events;
    private final RailAccountLock locks;
    private final RailReconciliation reconciliation;
    private final AuditService audit;

    RailSettlementService(PaymentOrderRepository orders, AccountClient accounts, LedgerClient ledger,
                          PaymentEventProducer events, RailAccountLock locks, RailReconciliation reconciliation,
                          AuditService audit) {
        this.orders = orders;
        this.accounts = accounts;
        this.ledger = ledger;
        this.events = events;
        this.locks = locks;
        this.reconciliation = reconciliation;
        this.audit = audit;
    }

    public void handle(RailSettlement event) {
        String id = event.paymentId();
        PaymentOrder candidate = orders.findByPaymentId(id).orElse(null);
        if (candidate == null) {
            log.warn("Settlement for unknown payment {}", id);
            return;
        }
        if (!locks.run(candidate.getFromAccount(), () -> claimAndSettle(event))) {
            throw new IllegalStateException("Account lock busy for settlement " + id);
        }
    }

    private void claimAndSettle(RailSettlement event) {
        String id = event.paymentId();
        PaymentOrder order = orders.findByPaymentId(id).orElse(null);
        if (order == null) {
            log.warn("Settlement for missing payment {}", id);
            return;
        }
        if (order.getReconcileNote() != null) {
            log.info("Skipping settlement for payment {} pending reconciliation", id);
            return;
        }
        if (!order.getRail().isExternal() || order.getRail() != event.rail()) {
            reconciliation.reconcile(id, "Settlement rail " + event.rail() + " conflicts with " + order.getRail());
            return;
        }
        String result = event.result().name();
        if (order.getRailResult() != null && !result.equals(order.getRailResult())) {
            reconciliation.reconcile(id, "Received " + result + " after claiming " + order.getRailResult());
            return;
        }
        if (order.getStatus() != PaymentStatus.SUBMITTED) {
            if ((order.getStatus() == PaymentStatus.COMPLETED || order.getStatus() == PaymentStatus.FAILED)
                    && result.equals(order.getRailResult())) {
                return;
            }
            reconciliation.reconcile(id, "Unexpected settlement for order in " + order.getStatus());
            return;
        }
        if (order.getRailResult() == null) {
            order.setRailResult(result);
            order.setRailReference(event.networkReference());
            order.setRailResultReason(event.reason());
            order.setUpdatedAt(Instant.now());
            order = orders.save(order);
            audit.log("RAIL_" + result, "PAYMENT", id, event.networkReference(), "SUCCESS", null);
        }
        resume(order);
    }

    // Caller holds the payer lock and has freshly read the claimed SUBMITTED order.
    void resume(PaymentOrder order) {
        String id = order.getPaymentId();
        String from = order.getFromAccount();
        String to = order.getRail().getSettlementAccount();
        try {
            switch (RailSettlement.Result.valueOf(order.getRailResult())) {
                case SETTLED -> {
                    ledger.createEntry(id, from, to, order.getAmount());
                    audit.log("CREATE_LEDGER_ENTRY", "PAYMENT", id, "credit=" + to, "SUCCESS", null);
                    accounts.captureHold(id, to);
                    audit.log("CAPTURE_HOLD", "PAYMENT", id, "credit=" + to, "SUCCESS", null);
                    order.transitTo(PaymentStatus.COMPLETED);
                    order = orders.save(order);
                    events.sendPaymentCompleted(order);
                    audit.log("PAYMENT_COMPLETED", "PAYMENT", id, null, "SUCCESS", null);
                }
                case REJECTED -> {
                    accounts.releaseHold(id, from);
                    audit.log("RELEASE_HOLD", "PAYMENT", id, null, "SUCCESS", null);
                    order.transitTo(PaymentStatus.FAILED);
                    order = orders.save(order);
                    String networkReason = order.getRailResultReason();
                    String reason = order.getRail() + " rejected: "
                            + (networkReason == null || networkReason.isBlank() ? "no reason given" : networkReason);
                    events.sendPaymentFailed(order, reason);
                    audit.log("PAYMENT_FAILED", "PAYMENT", id, reason, "FAILED", null);
                }
            }
        } catch (FeignException ex) {
            if (!reconciliation.recordBusinessConflict(order, ex)) {
                throw ex;
            }
        }
    }
}
