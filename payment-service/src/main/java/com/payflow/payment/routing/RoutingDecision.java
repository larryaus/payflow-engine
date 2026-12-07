package com.payflow.payment.routing;

public record RoutingDecision(Rail rail, String reason) {
    public RoutingDecision {
        if (reason.length() > 255) {
            reason = reason.substring(0, 255);
        }
    }
}
