package com.payflow.payment.routing;

import com.payflow.payment.controller.PaymentController.CreatePaymentRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.text.NumberFormat;
import java.util.Locale;

@Component
public class PaymentRouter {
    private final PayeeRepository payees;
    private final long highValueThreshold;

    public PaymentRouter(PayeeRepository payees,
                         @Value("${payflow.rails.high-value-threshold-cents:10000000}") long highValueThreshold) {
        this.payees = payees;
        this.highValueThreshold = highValueThreshold;
    }

    public RoutingDecision route(CreatePaymentRequest request) {
        Payee payee = payees.findByPayeeId(request.to_account()).orElse(null);
        if (payee == null) {
            return new RoutingDecision(Rail.INTERNAL, "Payee account is held at this bank");
        }
        if (!"AU".equals(payee.getCountry())) {
            return new RoutingDecision(Rail.SWIFT,
                    "International payee (" + payee.getBankName() + ", BIC " + payee.getBic() + ")");
        }
        if ("BATCH".equalsIgnoreCase(request.payment_method())) {
            return new RoutingDecision(Rail.BECS, "Batch payment: BECS direct entry, settled in batches");
        }
        if (request.amount() >= highValueThreshold) {
            NumberFormat format = NumberFormat.getNumberInstance(Locale.US);
            format.setMinimumFractionDigits(2);
            return new RoutingDecision(Rail.RITS, "Amount ≥ AUD "
                    + format.format(BigDecimal.valueOf(highValueThreshold, 2)) + ": high-value RTGS via RITS");
        }
        return new RoutingDecision(Rail.NPP,
                "Domestic payee (BSB " + payee.getBsb() + "): real-time via NPP");
    }
}
