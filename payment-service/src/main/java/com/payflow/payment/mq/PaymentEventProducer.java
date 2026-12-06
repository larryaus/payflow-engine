package com.payflow.payment.mq;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payflow.payment.config.TraceFilter;
import com.payflow.payment.domain.PaymentOrder;
import com.payflow.payment.routing.Payee;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
public class PaymentEventProducer {

    private static final Logger log = LoggerFactory.getLogger(PaymentEventProducer.class);

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;

    public PaymentEventProducer(KafkaTemplate<String, String> kafkaTemplate, ObjectMapper objectMapper) {
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
    }

    public void sendPaymentCreated(PaymentOrder order) {
        log.info("Publishing payment.created event for {}", order.getPaymentId());
        sendWithTrace("payment.created", order.getFromAccount(), toJson(Map.of(
                "payment_id", order.getPaymentId(),
                "from_account", order.getFromAccount(),
                "to_account", order.getToAccount(),
                "amount", order.getAmount(),
                "event", "CREATED"
        )));
    }

    public void sendPaymentCompleted(PaymentOrder order) {
        log.info("Publishing payment.completed event for {}", order.getPaymentId());
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("payment_id", order.getPaymentId());
        event.put("from_account", order.getFromAccount());
        event.put("to_account", order.getToAccount());
        event.put("amount", order.getAmount());
        event.put("callback_url", order.getCallbackUrl() != null ? order.getCallbackUrl() : "");
        event.put("rail", order.getRail());
        event.put("event", "COMPLETED");
        sendWithTrace("payment.completed", order.getFromAccount(), toJson(event));
    }

    public void sendPaymentFailed(PaymentOrder order, String reason) {
        log.info("Publishing payment.failed event for {}", order.getPaymentId());
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("payment_id", order.getPaymentId());
        event.put("rail", order.getRail());
        event.put("reason", reason);
        event.put("event", "FAILED");
        sendWithTrace("payment.failed", order.getFromAccount(), toJson(event));
    }

    public void sendRailSubmission(PaymentOrder order, Payee payee) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("payment_id", order.getPaymentId());
        event.put("rail", order.getRail());
        event.put("amount", order.getAmount());
        event.put("currency", order.getCurrency());
        event.put("from_account", order.getFromAccount());
        event.put("payee_id", payee.getPayeeId());
        event.put("payee_name", payee.getPayeeName());
        event.put("bank_name", payee.getBankName());
        event.put("bsb", payee.getBsb());
        event.put("account_number", payee.getAccountNumber());
        event.put("bic", payee.getBic());
        event.put("country", payee.getCountry());
        try {
            kafkaTemplate.send(tracedRecord("rail.submission", order.getPaymentId(), toJson(event)))
                    .get(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while submitting payment", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Rail submission acknowledgement failed", e);
        }
    }

    private void sendWithTrace(String topic, String key, String value) {
        kafkaTemplate.send(tracedRecord(topic, key, value));
    }

    private ProducerRecord<String, String> tracedRecord(String topic, String key, String value) {
        ProducerRecord<String, String> record = new ProducerRecord<>(topic, key, value);
        String traceId = MDC.get(TraceFilter.MDC_TRACE_KEY);
        if (traceId != null) {
            record.headers().add(TraceFilter.TRACE_HEADER, traceId.getBytes(StandardCharsets.UTF_8));
        }
        return record;
    }

    private String toJson(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new RuntimeException("Failed to serialize Kafka event payload", e);
        }
    }
}
