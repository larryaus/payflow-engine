package com.payflow.payment.service;

import com.payflow.payment.controller.PaymentController.CreatePaymentRequest;
import com.payflow.payment.domain.PaymentOrder;
import com.payflow.payment.domain.PaymentStatus;
import com.payflow.payment.exception.PaymentException;
import com.payflow.payment.repository.PaymentOrderRepository;
import com.payflow.payment.service.pipeline.PaymentCreationPipeline;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

import java.util.concurrent.atomic.AtomicReference;

@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final PaymentOrderRepository paymentOrderRepository;
    private final PaymentCreationPipeline paymentCreationPipeline;
    private final RailSubmissionService railSubmission;
    private final RailAccountLock accountLock;

    public PaymentService(
            PaymentOrderRepository paymentOrderRepository,
            PaymentCreationPipeline paymentCreationPipeline,
            RailSubmissionService railSubmission,
            RailAccountLock accountLock) {
        this.paymentOrderRepository = paymentOrderRepository;
        this.paymentCreationPipeline = paymentCreationPipeline;
        this.railSubmission = railSubmission;
        this.accountLock = accountLock;
    }

    /**
     * 创建支付订单 — 委托给 PaymentCreationPipeline 执行
     *
     * 流水线顺序: 请求校验 → 路由 → 幂等占位 → 订单持久化 → 风控检查 → 启动 Temporal Workflow
     * 后续处理由 PaymentWorkflowImpl 异步编排
     */
    @Transactional
    public PaymentOrder createPayment(String idempotencyKey, CreatePaymentRequest request) {
        try {
            return paymentCreationPipeline.execute(idempotencyKey, request);
        } catch (Exception e) {
            log.error("Payment creation failed for idempotencyKey={}: {}", idempotencyKey, e.getMessage());
            throw e;
        }
    }

    /**
     * 异步处理的入口 — PaymentWorkflow 的第一个 Activity。
     *
     * 只处理 PENDING 且未标记对账的订单: Activity 重试或重复启动时, 已推进的订单直接跳过,
     * 避免对 COMPLETED 订单重复扣款。外部渠道交给 RailSubmissionService (它自己加锁并重新读取订单);
     * 内部转账在账户锁内重新读取 PENDING 并保存 PROCESSING, 由 @Version 仲裁并发认领。
     *
     * Redisson 锁与线程绑定, 无法跨越多个 Activity, 所以这里只保护认领这一步;
     * 冻结 → 记账 → 转账 由工作流逐个 Activity 执行。
     */
    public ProcessingRoute startProcessing(String paymentId) {
        PaymentOrder order = getPayment(paymentId);
        if (!isUnclaimed(order)) {
            log.info("Payment {} already in status {}, skipping async processing (duplicate delivery)",
                    paymentId, order.getStatus());
            return ProcessingRoute.SKIP;
        }

        if (order.getRail().isExternal()) {
            railSubmission.submit(order);
            return ProcessingRoute.EXTERNAL;
        }

        AtomicReference<ProcessingRoute> route = new AtomicReference<>(ProcessingRoute.SKIP);
        if (!accountLock.run(order.getFromAccount(), () -> route.set(claimInternal(paymentId)))) {
            log.warn("Payment {} account lock busy for {}", paymentId, order.getFromAccount());
            return ProcessingRoute.ACCOUNT_BUSY;
        }
        return route.get();
    }

    private ProcessingRoute claimInternal(String paymentId) {
        PaymentOrder order = getPayment(paymentId);
        if (!isUnclaimed(order)) {
            log.info("Payment {} claimed while waiting for the account lock (status {})",
                    paymentId, order.getStatus());
            return ProcessingRoute.SKIP;
        }
        order.transitTo(PaymentStatus.PROCESSING);
        try {
            paymentOrderRepository.save(order);
        } catch (OptimisticLockingFailureException lostClaim) {
            log.info("Payment {} claimed by another worker before PROCESSING: {}", paymentId, lostClaim.getMessage());
            return ProcessingRoute.SKIP;
        }
        return ProcessingRoute.INTERNAL;
    }

    private static boolean isUnclaimed(PaymentOrder order) {
        return order.getStatus() == PaymentStatus.PENDING && order.getReconcileNote() == null;
    }

    public Page<PaymentOrder> listPayments(int page, int size) {
        // page param is 1-based from frontend, Spring Pageable is 0-based
        PageRequest pageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        return paymentOrderRepository.findAll(pageable);
    }

    public PaymentOrder getPayment(String paymentId) {
        return paymentOrderRepository.findByPaymentId(paymentId)
                .orElseThrow(() -> new PaymentException("NOT_FOUND", "Payment not found: " + paymentId));
    }
}
