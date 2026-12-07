package com.payflow.payment.mq;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payflow.payment.config.TraceFilter;
import com.payflow.payment.routing.Rail;
import com.payflow.payment.service.RailSettlementService;
import com.payflow.payment.workflow.PaymentWorkflow;
import com.payflow.payment.workflow.PaymentWorkflowIds;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowNotFoundException;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * 校验 rail.settlement 上的结算结果, 用 signal 交给订单的 PaymentWorkflow, 由工作流里的 Activity 认领并动账。
 *
 * 工作流已经结束 (或从未启动) 时直接交给 RailSettlementService: 重复的结果不产生副作用,
 * 相反的结果写入对账备注。投递失败时抛出, 由 Kafka 的错误处理重试后进入 rail.settlement.DLT;
 * 之后工作流的定时检查会重新发布提交, 模拟器重放同一个结果。
 */
@Component
public class RailSettlementConsumer {
    private static final Logger log = LoggerFactory.getLogger(RailSettlementConsumer.class);
    private final ObjectMapper mapper;
    private final RailSettlementService settlements;
    private final WorkflowClient workflows;

    public RailSettlementConsumer(ObjectMapper mapper, RailSettlementService settlements, WorkflowClient workflows) {
        this.mapper = mapper;
        this.settlements = settlements;
        this.workflows = workflows;
    }

    @KafkaListener(topics = "rail.settlement", groupId = "payment-settlement",
            properties = "auto.offset.reset=earliest")
    public void onSettlement(ConsumerRecord<String, String> record) throws JsonProcessingException {
        KafkaTraceHeaders.restoreTraceId(record);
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
            deliver(new RailSettlement(id, rail, result, text(event, "network_reference"), text(event, "reason")));
        } finally {
            MDC.remove(TraceFilter.MDC_TRACE_KEY);
        }
    }

    private void deliver(RailSettlement settlement) {
        try {
            workflows.newWorkflowStub(PaymentWorkflow.class, PaymentWorkflowIds.of(settlement.paymentId()))
                    .railSettled(settlement);
        } catch (WorkflowNotFoundException closed) {
            log.info("No running workflow for payment {}; handling the {} settlement directly",
                    settlement.paymentId(), settlement.result());
            settlements.handle(settlement);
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
