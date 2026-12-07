package com.payflow.payment.mq;

import com.payflow.payment.config.TraceFilter;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.slf4j.MDC;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Restores the X-Trace-Id header of a consumed record into MDC, or starts a new trace. */
final class KafkaTraceHeaders {

    private KafkaTraceHeaders() {
    }

    static void restoreTraceId(ConsumerRecord<String, String> record) {
        Header header = record.headers().lastHeader(TraceFilter.TRACE_HEADER);
        String traceId = (header != null)
                ? new String(header.value(), StandardCharsets.UTF_8)
                : UUID.randomUUID().toString().replace("-", "");
        MDC.put(TraceFilter.MDC_TRACE_KEY, traceId);
    }
}
