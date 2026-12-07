package com.payflow.ledger.exception;

public class LedgerConflictException extends RuntimeException {
    public LedgerConflictException(String referenceId) {
        super("Conflicting ledger posting for reference: " + referenceId);
    }
}
