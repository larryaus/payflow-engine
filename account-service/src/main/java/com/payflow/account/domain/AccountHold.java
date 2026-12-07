package com.payflow.account.domain;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "account_hold")
public class AccountHold {

    public enum Status { HELD, CAPTURED, RELEASED }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "reference_id", nullable = false, unique = true)
    private String referenceId;

    @Column(name = "account_id", nullable = false)
    private String accountId;

    @Column(nullable = false)
    private Long amount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Status status;

    @Column(name = "captured_to")
    private String capturedTo;

    @Version
    private Long version;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public String getReferenceId() { return referenceId; }
    public String getAccountId() { return accountId; }
    public Long getAmount() { return amount; }
    public Status getStatus() { return status; }
    public String getCapturedTo() { return capturedTo; }

    public void capture(String toAccount) {
        status = Status.CAPTURED;
        capturedTo = toAccount;
        updatedAt = Instant.now();
    }

    public void release() {
        status = Status.RELEASED;
        updatedAt = Instant.now();
    }
}
