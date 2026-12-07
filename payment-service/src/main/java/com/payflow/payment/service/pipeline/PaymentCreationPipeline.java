package com.payflow.payment.service.pipeline;

import com.payflow.payment.controller.PaymentController.CreatePaymentRequest;
import com.payflow.payment.domain.PaymentOrder;
import com.payflow.payment.service.pipeline.step.IdempotencyStep;
import com.payflow.payment.service.pipeline.step.OrderPersistStep;
import com.payflow.payment.service.pipeline.step.RequestValidationStep;
import com.payflow.payment.service.pipeline.step.RiskCheckStep;
import com.payflow.payment.service.pipeline.step.RoutingStep;
import com.payflow.payment.service.pipeline.step.WorkflowStartStep;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 支付创建流水线编排器
 *
 * 执行顺序:
 *   RequestValidationStep → 请求校验 (在占用幂等键之前)
 *   RoutingStep      → 选择清算渠道
 *   IdempotencyStep  → 幂等占位 / 重复请求短路返回
 *   OrderPersistStep → 构建并持久化订单
 *   RiskCheckStep    → 风控审核，拒绝则抛出异常
 *   WorkflowStartStep → 启动 Temporal Workflow (INTERNAL: 冻结→记账→转账; 外部渠道: 提交清算)
 *
 * 任意 Step 将 ctx.shortCircuit() 置为 true 后，后续 Step 均跳过。
 */
@Component
public class PaymentCreationPipeline {

    private final List<PaymentCreationStep> steps;

    public PaymentCreationPipeline(
            RequestValidationStep requestValidationStep,
            RoutingStep routingStep,
            IdempotencyStep idempotencyStep,
            OrderPersistStep orderPersistStep,
            RiskCheckStep riskCheckStep,
            WorkflowStartStep workflowStartStep) {
        this.steps = List.of(requestValidationStep, routingStep, idempotencyStep, orderPersistStep,
                riskCheckStep, workflowStartStep);
    }

    public PaymentOrder execute(String idempotencyKey, CreatePaymentRequest request) {
        PaymentCreationContext ctx = new PaymentCreationContext(idempotencyKey, request);
        for (PaymentCreationStep step : steps) {
            if (ctx.isShortCircuit()) break;
            step.execute(ctx);
        }
        return ctx.getOrder();
    }
}
