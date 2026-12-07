package com.payflow.payment.mq;

import com.payflow.payment.routing.Rail;

public record RailSettlement(String paymentId, Rail rail, Result result, String networkReference, String reason) {
    public RailSettlement {
        if (paymentId == null || paymentId.isBlank() || rail == null || !rail.isExternal() || result == null) {
            throw new IllegalArgumentException("Settlement requires payment_id, an external rail and a result");
        }
        if (networkReference != null && networkReference.length() > 64) {
            throw new IllegalArgumentException("network_reference exceeds 64 characters");
        }
        if (reason != null && reason.length() > 256) {
            reason = reason.substring(0, 256);
        }
    }

    public enum Result { SETTLED, REJECTED }
}
