package com.payflow.ledger.service;

import com.payflow.ledger.domain.LedgerEntry;
import com.payflow.ledger.exception.LedgerConflictException;
import com.payflow.ledger.repository.LedgerEntryRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * 复式记账服务
 * 核心原则: 每笔交易的借方总额 == 贷方总额
 */
@Service
public class LedgerService {

    private final LedgerEntryRepository repository;

    public LedgerService(LedgerEntryRepository repository) {
        this.repository = repository;
    }

    @Transactional
    public LedgerEntry createEntry(String referenceId, String debitAccount,
                                    String creditAccount, Long amount) {
        return post(referenceId, "PAYMENT", debitAccount, creditAccount, amount);
    }

    @Transactional
    public LedgerEntry reverseEntry(String originalReferenceId, String debitAccount,
                                     String creditAccount, Long amount) {
        return post("REVERSAL_" + originalReferenceId, "REVERSAL", creditAccount, debitAccount, amount);
    }

    private LedgerEntry post(String referenceId, String entryType, String debitAccount,
                             String creditAccount, Long amount) {
        validate(debitAccount, creditAccount, amount);
        String prefix = entryType.equals("REVERSAL") ? "LED_REV_" : "LED_";
        String entryId = prefix + UUID.randomUUID().toString().substring(0, 12);
        repository.insertIfAbsent(entryId, referenceId, debitAccount, creditAccount, amount, entryType);
        LedgerEntry stored = repository.findByPaymentIdAndEntryType(referenceId, entryType).orElseThrow();
        if (!debitAccount.equals(stored.getDebitAccount()) || !creditAccount.equals(stored.getCreditAccount())
                || !amount.equals(stored.getAmount())) {
            throw new LedgerConflictException(referenceId);
        }
        return stored;
    }

    public List<LedgerEntry> getEntriesByPaymentId(String paymentId) {
        return repository.findByPaymentId(paymentId);
    }

    /**
     * 验证记账平衡: 所有借方金额之和 == 所有贷方金额之和
     */
    public boolean verifyBalance() {
        Long totalDebit = repository.sumAllDebits();
        Long totalCredit = repository.sumAllCredits();
        return totalDebit != null && totalDebit.equals(totalCredit);
    }

    /** 分录金额必须为正, 借贷双方必须不同 — 负数分录会让借贷方向反转 */
    private static void validate(String debitAccount, String creditAccount, Long amount) {
        if (amount == null || amount <= 0) {
            throw new IllegalArgumentException("Amount must be a positive number of cents: " + amount);
        }
        if (debitAccount.equals(creditAccount)) {
            throw new IllegalArgumentException("Debit and credit account must differ");
        }
    }
}
