package com.payflow.payment.domain;

import com.payflow.payment.routing.Rail;
import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "payment_order")
public class PaymentOrder {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "payment_id", nullable = false, unique = true)
    private String paymentId;

    @Column(name = "idempotency_key", nullable = false, unique = true)
    private String idempotencyKey;

    @Column(name = "from_account", nullable = false)
    private String fromAccount;

    @Column(name = "to_account", nullable = false)
    private String toAccount;

    @Column(nullable = false)
    private Long amount;

    @Column(nullable = false)
    private String currency = "AUD";

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private PaymentStatus status = PaymentStatus.CREATED;

    @Column(name = "payment_method", nullable = false)
    private String paymentMethod;

    @Enumerated(EnumType.STRING)
    @Column(name = "rail", length = 16, nullable = false)
    private Rail rail = Rail.INTERNAL;

    @Column(name = "routing_reason", length = 255)
    private String routingReason;

    @Column(name = "rail_reference", length = 64)
    private String railReference;

    @Column(name = "rail_result", length = 16)
    private String railResult;

    @Column(name = "rail_result_reason", length = 256)
    private String railResultReason;

    @Column(name = "reconcile_note", length = 512)
    private String reconcileNote;

    private String memo;

    @Column(name = "callback_url")
    private String callbackUrl;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    @Version
    private Long version;

    @Column(name = "completed_at")
    private Instant completedAt;

    // Getters and setters
    public Long getId() { return id; }
    public String getPaymentId() { return paymentId; }
    public void setPaymentId(String paymentId) { this.paymentId = paymentId; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public void setIdempotencyKey(String idempotencyKey) { this.idempotencyKey = idempotencyKey; }
    public String getFromAccount() { return fromAccount; }
    public void setFromAccount(String fromAccount) { this.fromAccount = fromAccount; }
    public String getToAccount() { return toAccount; }
    public void setToAccount(String toAccount) { this.toAccount = toAccount; }
    public Long getAmount() { return amount; }
    public void setAmount(Long amount) { this.amount = amount; }
    public String getCurrency() { return currency; }
    public void setCurrency(String currency) { this.currency = currency; }
    public PaymentStatus getStatus() { return status; }
    public void setStatus(PaymentStatus status) { this.status = status; }
    public String getPaymentMethod() { return paymentMethod; }
    public void setPaymentMethod(String paymentMethod) { this.paymentMethod = paymentMethod; }
    public Rail getRail() { return rail; }
    public void setRail(Rail rail) { this.rail = rail; }
    public String getRoutingReason() { return routingReason; }
    public void setRoutingReason(String routingReason) { this.routingReason = routingReason; }
    public String getRailReference() { return railReference; }
    public void setRailReference(String railReference) { this.railReference = railReference; }
    public String getRailResult() { return railResult; }
    public void setRailResult(String railResult) { this.railResult = railResult; }
    public String getRailResultReason() { return railResultReason; }
    public void setRailResultReason(String railResultReason) { this.railResultReason = railResultReason; }
    public String getReconcileNote() { return reconcileNote; }
    public void setReconcileNote(String reconcileNote) { this.reconcileNote = reconcileNote; }
    public String getMemo() { return memo; }
    public void setMemo(String memo) { this.memo = memo; }
    public String getCallbackUrl() { return callbackUrl; }
    public void setCallbackUrl(String callbackUrl) { this.callbackUrl = callbackUrl; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
    public Long getVersion() { return version; }
    public Instant getCompletedAt() { return completedAt; }
    public void setCompletedAt(Instant completedAt) { this.completedAt = completedAt; }

    public void transitTo(PaymentStatus target) {
        if (!this.status.canTransitTo(target)) {
            throw new IllegalStateException(
                "Cannot transit from " + this.status + " to " + target);
        }
        this.status = target;
        this.updatedAt = Instant.now();
        if (target == PaymentStatus.COMPLETED) {
            this.completedAt = Instant.now();
        }
    }
}
