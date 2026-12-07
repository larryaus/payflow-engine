package com.payflow.payment.routing;

import com.payflow.payment.controller.PaymentController.CreatePaymentRequest;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PaymentRouterTest {
    private final PayeeRepository payees = mock(PayeeRepository.class);
    private final PaymentRouter router = new PaymentRouter(payees, 10_000_000L);

    private Payee givenPayee(String country) {
        Payee payee = mock(Payee.class);
        when(payee.getCountry()).thenReturn(country);
        when(payees.findByPayeeId("recipient")).thenReturn(Optional.of(payee));
        return payee;
    }

    private CreatePaymentRequest request(long amount, String method) {
        return new CreatePaymentRequest("acc001", "recipient", amount, "AUD", method, null, null);
    }

    @Test
    void unknownPayeeRoutesInternally() {
        assertThat(router.route(request(10_000_000, "BATCH")))
                .isEqualTo(new RoutingDecision(Rail.INTERNAL, "Payee account is held at this bank"));
    }

    @Test
    void internationalPrecedesBatchAndHighValue() {
        Payee payee = givenPayee("HK");
        when(payee.getBankName()).thenReturn("HSBC Hong Kong");
        when(payee.getBic()).thenReturn("HSBCHKHH");
        assertThat(router.route(request(10_000_000, "BATCH"))).isEqualTo(
                new RoutingDecision(Rail.SWIFT, "International payee (HSBC Hong Kong, BIC HSBCHKHH)"));
    }

    @Test
    void domesticBatchPrecedesHighValueRegardlessOfCase() {
        givenPayee("AU");
        assertThat(router.route(request(10_000_000, "batch"))).isEqualTo(
                new RoutingDecision(Rail.BECS, "Batch payment: BECS direct entry, settled in batches"));
    }

    @Test
    void thresholdIsInclusive() {
        Payee payee = givenPayee("AU");
        when(payee.getBsb()).thenReturn("062-000");
        assertThat(router.route(request(10_000_000, "BANK_TRANSFER"))).isEqualTo(
                new RoutingDecision(Rail.RITS, "Amount ≥ AUD 100,000.00: high-value RTGS via RITS"));
        assertThat(router.route(request(9_999_999, "BANK_TRANSFER"))).isEqualTo(
                new RoutingDecision(Rail.NPP, "Domestic payee (BSB 062-000): real-time via NPP"));
    }

    @Test
    void reasonIncludesConfiguredThresholdInDollarsAndCents() {
        givenPayee("AU");
        assertThat(new PaymentRouter(payees, 123_456L).route(request(123_456, "BANK_TRANSFER")).reason())
                .isEqualTo("Amount ≥ AUD 1,234.56: high-value RTGS via RITS");
    }

    @Test
    void failedLookupPropagates() {
        RuntimeException failure = new IllegalStateException("payee database unavailable");
        when(payees.findByPayeeId("recipient")).thenThrow(failure);
        assertThatThrownBy(() -> router.route(request(100, "BANK_TRANSFER"))).isSameAs(failure);
    }

    @Test
    void longReasonFitsTheOrderColumn() {
        Payee payee = givenPayee("HK");
        when(payee.getBankName()).thenReturn("b".repeat(300));
        assertThat(router.route(request(100, "BANK_TRANSFER")).reason()).hasSize(255);
    }
}
