package com.payflow.account.domain;

import com.payflow.account.exception.InvalidAmountException;
import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "account")
public class Account {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "account_id", nullable = false, unique = true)
    private String accountId;

    @Column(name = "account_name", nullable = false)
    private String accountName;

    @Column(name = "available_balance", nullable = false)
    private Long availableBalance = 0L;

    @Column(name = "frozen_balance", nullable = false)
    private Long frozenBalance = 0L;

    @Column(name = "held_balance", nullable = false)
    private Long heldBalance = 0L;

    @Column(nullable = false)
    private String currency = "AUD";

    @Column(nullable = false)
    private String status = "ACTIVE";

    // 不要初始化: 非 null 的 @Version 会让 Spring Data 把新实体当成已存在, save() 走 merge
    @Version
    private Long version;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    public Long getId() { return id; }
    public String getAccountId() { return accountId; }
    public void setAccountId(String accountId) { this.accountId = accountId; }
    public String getAccountName() { return accountName; }
    public void setAccountName(String accountName) { this.accountName = accountName; }
    public Long getAvailableBalance() { return availableBalance; }
    public Long getFrozenBalance() { return frozenBalance; }
    public Long getHeldBalance() { return heldBalance; }
    public String getCurrency() { return currency; }
    public String getStatus() { return status; }
    public Instant getUpdatedAt() { return updatedAt; }

    /** 冻结金额: 从可用余额转移到冻结余额 */
    public void freeze(Long amount) {
        requirePositive(amount);
        if (availableBalance < amount) {
            throw new IllegalStateException("Insufficient available balance for freeze");
        }
        this.availableBalance -= amount;
        this.frozenBalance += amount;
        this.updatedAt = Instant.now();
    }

    /** 解冻金额: 从冻结余额转回可用余额 */
    public void unfreeze(Long amount) {
        requirePositive(amount);
        if (frozenBalance - heldBalance < amount) {
            throw new IllegalStateException("Insufficient frozen balance for unfreeze");
        }
        this.frozenBalance -= amount;
        this.availableBalance += amount;
        this.updatedAt = Instant.now();
    }

    /** 扣款: 从冻结余额中扣除(已冻结的资金) */
    public void debit(Long amount) {
        requirePositive(amount);
        if (frozenBalance - heldBalance < amount) {
            throw new IllegalStateException("Insufficient frozen balance for debit");
        }
        this.frozenBalance -= amount;
        this.updatedAt = Instant.now();
    }

    /** 按支付单冻结的资金只能通过对应的 hold 释放或结算 */
    public void hold(Long amount) {
        freeze(amount);
        heldBalance += amount;
    }

    public void captureHold(Long amount) {
        requirePositive(amount);
        if (heldBalance < amount) {
            throw new IllegalStateException("Insufficient held balance for capture");
        }
        heldBalance -= amount;
        frozenBalance -= amount;
        updatedAt = Instant.now();
    }

    public void releaseHold(Long amount) {
        captureHold(amount);
        availableBalance += amount;
    }

    /** 入账: 增加可用余额 */
    public void credit(Long amount) {
        requirePositive(amount);
        this.availableBalance += amount;
        this.updatedAt = Instant.now();
    }

    /** 所有余额操作只接受正数 — 负数会把冻结/扣款/入账变成反向资金流动 */
    private static void requirePositive(Long amount) {
        if (amount == null || amount <= 0) {
            throw new InvalidAmountException("Amount must be a positive number of cents: " + amount);
        }
    }
}
