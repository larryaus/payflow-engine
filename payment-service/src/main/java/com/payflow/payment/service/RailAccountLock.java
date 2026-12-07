package com.payflow.payment.service;

import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

@Component
class RailAccountLock {
    private final RedissonClient redisson;

    RailAccountLock(RedissonClient redisson) {
        this.redisson = redisson;
    }

    boolean run(String accountId, Runnable action) {
        RLock lock = redisson.getLock("account:lock:" + accountId);
        try {
            if (!lock.tryLock(5, 30, TimeUnit.SECONDS)) {
                return false;
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for account lock", ex);
        }

        try {
            action.run();
            return true;
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }
}
