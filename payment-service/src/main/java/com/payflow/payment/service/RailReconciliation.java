package com.payflow.payment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payflow.payment.audit.AuditService;
import com.payflow.payment.domain.PaymentOrder;
import com.payflow.payment.repository.PaymentOrderRepository;
import feign.FeignException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;

@Service
class RailReconciliation {
    private static final Logger log = LoggerFactory.getLogger(RailReconciliation.class);
    private final PaymentOrderRepository orders;
    private final AuditService audit;
    private final ObjectMapper mapper;

    RailReconciliation(PaymentOrderRepository orders, AuditService audit, ObjectMapper mapper) {
        this.orders = orders;
        this.audit = audit;
        this.mapper = mapper;
    }

    boolean recordBusinessConflict(PaymentOrder order, FeignException ex) {
        if (ex.status() != 409) {
            return false;
        }
        String code;
        try {
            JsonNode body = mapper.readTree(ex.contentUTF8());
            code = body == null ? null : body.path("error_code").textValue();
        } catch (JsonProcessingException malformed) {
            return false;
        }
        if ("HOLD_CONFLICT".equals(code) || "LEDGER_CONFLICT".equals(code)) {
            reconcile(order.getPaymentId(), code + ": " + ex.contentUTF8());
            return true;
        }
        return false;
    }

    void reconcile(String id, String note) {
        PaymentOrder order = orders.findByPaymentId(id).orElseThrow();
        if (order.getReconcileNote() != null) {
            return;
        }
        order.setReconcileNote(note.substring(0, Math.min(512, note.length())));
        order.setUpdatedAt(Instant.now());
        order = orders.save(order);
        audit.log("RECONCILE_REQUIRED", "PAYMENT", id, order.getReconcileNote(), "FAILED", null);
        log.error("Payment {} requires reconciliation: {}", id, order.getReconcileNote());
    }
}
