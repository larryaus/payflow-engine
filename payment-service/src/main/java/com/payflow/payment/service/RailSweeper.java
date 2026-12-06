package com.payflow.payment.service;

import com.payflow.payment.audit.AuditService;
import com.payflow.payment.config.TraceFilter;
import com.payflow.payment.domain.PaymentOrder;
import com.payflow.payment.domain.PaymentStatus;
import com.payflow.payment.repository.PaymentOrderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Component
class RailSweeper {
    private static final Logger log = LoggerFactory.getLogger(RailSweeper.class);
    private static final List<PaymentStatus> STATUSES =
            List.of(PaymentStatus.SUBMITTED, PaymentStatus.PROCESSING, PaymentStatus.CANCELLING);
    private final PaymentOrderRepository orders;
    private final RailSubmissionService submission;
    private final RailSettlementService settlement;
    private final RailAccountLock locks;
    private final AuditService audit;
    private final Duration staleAge;

    RailSweeper(PaymentOrderRepository orders, RailSubmissionService submission, RailSettlementService settlement,
                RailAccountLock locks, AuditService audit,
                @Value("${payflow.rails.resubmit-after:PT2M}") Duration staleAge) {
        this.orders = orders;
        this.submission = submission;
        this.settlement = settlement;
        this.locks = locks;
        this.audit = audit;
        this.staleAge = staleAge;
    }

    @Scheduled(fixedDelayString = "${payflow.rails.sweep-interval-ms:30000}")
    void sweep() {
        Instant cutoff = Instant.now().minus(staleAge);
        for (PaymentOrder candidate : orders.findByStatusInAndUpdatedAtBefore(STATUSES, cutoff)) {
            if (!candidate.getRail().isExternal() || candidate.getReconcileNote() != null) {
                continue;
            }
            MDC.put(TraceFilter.MDC_TRACE_KEY, "sweep-" + UUID.randomUUID());
            try {
                locks.run(candidate.getFromAccount(), () -> recover(candidate, cutoff));
            } catch (RuntimeException ex) {
                log.error("Rail recovery failed for {}", candidate.getPaymentId(), ex);
            } finally {
                MDC.remove(TraceFilter.MDC_TRACE_KEY);
            }
        }
    }

    private void recover(PaymentOrder candidate, Instant cutoff) {
        PaymentOrder order = orders.findByPaymentId(candidate.getPaymentId()).orElse(null);
        if (order == null || !Objects.equals(order.getVersion(), candidate.getVersion())
                || order.getStatus() != candidate.getStatus() || !order.getRail().isExternal()
                || order.getReconcileNote() != null || !order.getUpdatedAt().isBefore(cutoff)) {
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
                    audit.log("RAIL_RESUBMITTED", "PAYMENT", order.getPaymentId(), null, "SUCCESS", null);
                }
            }
            case PROCESSING -> submission.cancelBeforeSubmission(order, "not submitted within " + staleAge);
            case CANCELLING -> submission.finishCancellation(order, "stale cancellation finished by sweeper");
            default -> throw new IllegalStateException("Unexpected recovery status " + order.getStatus());
        }
    }
}
