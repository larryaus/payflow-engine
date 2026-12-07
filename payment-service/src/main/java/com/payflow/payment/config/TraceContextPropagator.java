package com.payflow.payment.config;

import io.temporal.api.common.v1.Payload;
import io.temporal.common.context.ContextPropagator;
import io.temporal.common.converter.DefaultDataConverter;
import org.slf4j.MDC;

import java.util.Map;

/**
 * Carries the MDC trace ID from the thread that starts a workflow into the workflow and every
 * activity it schedules, so Feign calls (FeignTraceInterceptor), Kafka events (PaymentEventProducer)
 * and audit rows written by activities keep the request's X-Trace-Id.
 */
public class TraceContextPropagator implements ContextPropagator {

    @Override
    public String getName() {
        return TraceFilter.TRACE_HEADER;
    }

    @Override
    public Map<String, Payload> serializeContext(Object context) {
        if (context == null) {
            return Map.of();
        }
        return Map.of(TraceFilter.TRACE_HEADER,
                DefaultDataConverter.STANDARD_INSTANCE.toPayload(context).orElseThrow());
    }

    @Override
    public Object deserializeContext(Map<String, Payload> context) {
        Payload payload = context.get(TraceFilter.TRACE_HEADER);
        return payload == null ? null
                : DefaultDataConverter.STANDARD_INSTANCE.fromPayload(payload, String.class, String.class);
    }

    @Override
    public Object getCurrentContext() {
        return MDC.get(TraceFilter.MDC_TRACE_KEY);
    }

    @Override
    public void setCurrentContext(Object context) {
        if (context == null) {
            MDC.remove(TraceFilter.MDC_TRACE_KEY);
        } else {
            MDC.put(TraceFilter.MDC_TRACE_KEY, (String) context);
        }
    }
}
