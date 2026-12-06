package com.payflow.account.service;

import com.payflow.account.domain.Account;
import com.payflow.account.domain.AccountHold;
import com.payflow.account.domain.AccountHold.Status;
import com.payflow.account.exception.HoldConflictException;
import com.payflow.account.exception.InvalidAmountException;
import com.payflow.account.repository.AccountHoldRepository;
import com.payflow.account.repository.AccountRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

@Service
public class AccountService {

    private static final Logger log = LoggerFactory.getLogger(AccountService.class);
    private static final int MAX_RETRIES = 3;

    private final AccountRepository accountRepository;
    private final AccountHoldRepository holdRepository;
    private final TransactionTemplate transactionTemplate;

    public AccountService(AccountRepository accountRepository, AccountHoldRepository holdRepository,
                          PlatformTransactionManager txManager) {
        this.accountRepository = accountRepository;
        this.holdRepository = holdRepository;
        this.transactionTemplate = new TransactionTemplate(txManager);
    }

    public List<Account> listAccounts() {
        return accountRepository.findAll();
    }

    public Account getAccount(String accountId) {
        return accountRepository.findByAccountId(accountId)
                .orElseThrow(() -> new IllegalArgumentException("Account not found: " + accountId));
    }

    public void freezeAmount(String accountId, Long amount) {
        retryOnOptimisticLock(() -> transactionTemplate.executeWithoutResult(status -> {
            Account account = getAccount(accountId);
            account.freeze(amount);
            accountRepository.save(account);
        }));
    }

    public void unfreezeAmount(String accountId, Long amount) {
        retryOnOptimisticLock(() -> transactionTemplate.executeWithoutResult(status -> {
            Account account = getAccount(accountId);
            account.unfreeze(amount);
            accountRepository.save(account);
        }));
    }

    /**
     * 执行转账: 付款方扣款(从冻结金额) + 收款方入账
     * 使用 @Version 乐观锁 + 重试保证并发安全
     */
    public void transfer(String fromAccountId, String toAccountId, Long amount) {
        retryOnOptimisticLock(() -> transactionTemplate.executeWithoutResult(status -> {
            Account from = getAccount(fromAccountId);
            Account to = getAccount(toAccountId);

            from.debit(amount);
            to.credit(amount);

            accountRepository.save(from);
            accountRepository.save(to);
        }));
    }

    public AccountHold getHold(String referenceId) {
        return holdRepository.findByReferenceId(referenceId)
                .orElseThrow(() -> new IllegalArgumentException("Hold not found: " + referenceId));
    }

    private AccountHold lockHold(String referenceId) {
        return holdRepository.findByReferenceIdForUpdate(referenceId)
                .orElseThrow(() -> new IllegalArgumentException("Hold not found: " + referenceId));
    }

    public void createHold(String referenceId, String accountId, Long amount) {
        if (amount == null || amount <= 0) {
            throw new InvalidAmountException("Amount must be a positive number of cents: " + amount);
        }
        retryOnOptimisticLock(() -> transactionTemplate.executeWithoutResult(status -> {
            if (holdRepository.insertIfAbsent(referenceId, accountId, amount, Status.HELD.name()) == 1) {
                getAccount(accountId).hold(amount);
                return;
            }
            AccountHold hold = lockHold(referenceId);
            if (hold.getStatus() == Status.RELEASED || !accountId.equals(hold.getAccountId())
                    || !amount.equals(hold.getAmount())) {
                throw new HoldConflictException(referenceId);
            }
        }));
    }

    public void captureHold(String referenceId, String toAccountId) {
        retryOnOptimisticLock(() -> transactionTemplate.executeWithoutResult(status -> {
            AccountHold hold = lockHold(referenceId);
            if (hold.getStatus() == Status.CAPTURED && toAccountId.equals(hold.getCapturedTo())) {
                return;
            }
            if (hold.getStatus() != Status.HELD) {
                throw new HoldConflictException(referenceId);
            }
            Account from = getAccount(hold.getAccountId());
            Account to = getAccount(toAccountId);
            from.captureHold(hold.getAmount());
            to.credit(hold.getAmount());
            hold.capture(toAccountId);
        }));
    }

    public void releaseHold(String referenceId, String accountId) {
        retryOnOptimisticLock(() -> transactionTemplate.executeWithoutResult(status -> {
            // 先写入释放记录, 防止延迟到达的冻结请求再次占用余额
            if (holdRepository.insertIfAbsent(referenceId, accountId, 0L, Status.RELEASED.name()) == 1) {
                return;
            }
            AccountHold hold = lockHold(referenceId);
            if (!accountId.equals(hold.getAccountId()) || hold.getStatus() == Status.CAPTURED) {
                throw new HoldConflictException(referenceId);
            }
            if (hold.getStatus() == Status.HELD) {
                getAccount(accountId).releaseHold(hold.getAmount());
                hold.release();
            }
        }));
    }

    private void retryOnOptimisticLock(Runnable operation) {
        for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
            try {
                operation.run();
                return;
            } catch (ObjectOptimisticLockingFailureException e) {
                if (attempt == MAX_RETRIES) {
                    log.error("Optimistic lock failed after {} attempts", MAX_RETRIES);
                    throw e;
                }
                log.warn("Optimistic lock conflict on attempt {}, retrying...", attempt);
            }
        }
    }
}
