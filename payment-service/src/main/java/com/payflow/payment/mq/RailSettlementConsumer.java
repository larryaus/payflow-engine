package com.payflow.payment.mq;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payflow.payment.config.TraceFilter;
import com.payflow.payment.routing.Rail;
import com.payflow.payment.service.RailSettlementService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.MDC;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
public class RailSettlementConsumer {
    private final ObjectMapper mapper;
    private final RailSettlementService settlements;

    public RailSettlementConsumer(ObjectMapper mapper, RailSettlementService settlements) {
        this.mapper = mapper;
        this.settlements = settlements;
    }

    @KafkaListener(topics = "rail.settlement", groupId = "payment-settlement",
            properties = "auto.offset.reset=earliest")
    public void onSettlement(ConsumerRecord<String, String> record) throws JsonProcessingException {
        PaymentEventConsumer.restoreTraceId(record);
        try {
            JsonNode event = mapper.readTree(record.value());
            if (event == null || !event.isObject()) {
                throw new IllegalArgumentException("Expected a settlement object");
            }
            String id = text(event, "payment_id");
            if (id == null || !id.equals(record.key())) {
                throw new IllegalArgumentException("payment_id must match the settlement key");
            }
            Rail rail = Rail.valueOf(event.path("rail").asText());
            RailSettlement.Result result = RailSettlement.Result.valueOf(event.path("result").asText());
            settlements.handle(new RailSettlement(id, rail, result, text(event, "network_reference"),
                    text(event, "reason")));
        } finally {
            MDC.remove(TraceFilter.MDC_TRACE_KEY);
        }
    }

    private static String text(JsonNode event, String field) {
        JsonNode value = event.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw new IllegalArgumentException("Expected string: " + field);
        }
        return value.textValue();
    }
}
