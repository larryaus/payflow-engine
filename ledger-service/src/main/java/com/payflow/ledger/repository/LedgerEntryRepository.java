package com.payflow.ledger.repository;

import com.payflow.ledger.domain.LedgerEntry;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, Long> {

    List<LedgerEntry> findByPaymentId(String paymentId);

    Optional<LedgerEntry> findByPaymentIdAndEntryType(String paymentId, String entryType);

    @Modifying
    @Query(value = """
            INSERT INTO ledger_entry (entry_id, payment_id, debit_account, credit_account, amount, entry_type, status)
            VALUES (?1, ?2, ?3, ?4, ?5, ?6, 'COMPLETED')
            ON CONFLICT (payment_id, entry_type) DO NOTHING
            """, nativeQuery = true)
    int insertIfAbsent(String entryId, String paymentId, String debitAccount, String creditAccount,
                       Long amount, String entryType);

    @Query("SELECT SUM(e.amount) FROM LedgerEntry e WHERE e.entryType = 'DEBIT' AND e.status = 'COMPLETED'")
    Long sumAllDebits();

    @Query("SELECT SUM(e.amount) FROM LedgerEntry e WHERE e.entryType = 'CREDIT' AND e.status = 'COMPLETED'")
    Long sumAllCredits();
}
