package com.payflow.payment.service.pipeline.step;

import com.payflow.payment.config.IdempotencyFilter;
import com.payflow.payment.controller.PaymentController.CreatePaymentRequest;
import com.payflow.payment.domain.PaymentOrder;
import com.payflow.payment.repository.PaymentOrderRepository;
import com.payflow.payment.routing.Rail;
import com.payflow.payment.routing.RoutingDecision;
import com.payflow.payment.service.pipeline.PaymentCreationContext;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OrderPersistStepTest {

    private final PaymentOrderRepository repository = mock(PaymentOrderRepository.class);
    private final IdempotencyFilter idempotencyFilter = mock(IdempotencyFilter.class);
    private final OrderPersistStep step = new OrderPersistStep(repository, idempotencyFilter);

    @Test
    void persistsTheRoutingDecisionOnTheOrder() {
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        String reason = "Domestic payee (BSB 062-000): real-time via NPP";
        PaymentCreationContext ctx = new PaymentCreationContext("key-1", new CreatePaymentRequest(
                "acc001", "PAYEE_CBA_01", 25_000L, "AUD", "BANK_TRANSFER", null, null));
        ctx.setRoutingDecision(new RoutingDecision(Rail.NPP, reason));

        step.execute(ctx);

        ArgumentCaptor<PaymentOrder> saved = ArgumentCaptor.forClass(PaymentOrder.class);
        verify(repository).save(saved.capture());
        assertThat(saved.getValue().getRail()).isEqualTo(Rail.NPP);
        assertThat(saved.getValue().getRoutingReason()).isEqualTo(reason);
        assertThat(ctx.getOrder()).isSameAs(saved.getValue());
        verify(idempotencyFilter).markCompleted("key-1", saved.getValue().getPaymentId());
    }
}
