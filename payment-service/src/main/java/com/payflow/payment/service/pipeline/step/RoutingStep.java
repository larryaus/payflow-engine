package com.payflow.payment.service.pipeline.step;

import com.payflow.payment.routing.PaymentRouter;
import com.payflow.payment.service.pipeline.PaymentCreationContext;
import com.payflow.payment.service.pipeline.PaymentCreationStep;
import org.springframework.stereotype.Component;

@Component
public class RoutingStep implements PaymentCreationStep {
    private final PaymentRouter router;

    public RoutingStep(PaymentRouter router) {
        this.router = router;
    }

    @Override
    public void execute(PaymentCreationContext ctx) {
        ctx.setRoutingDecision(router.route(ctx.getRequest()));
    }
}
