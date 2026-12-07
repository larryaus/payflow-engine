package com.payflow.account.exception;

public class HoldConflictException extends RuntimeException {
    public HoldConflictException(String referenceId) {
        super("Conflicting hold operation for reference: " + referenceId);
    }
}
