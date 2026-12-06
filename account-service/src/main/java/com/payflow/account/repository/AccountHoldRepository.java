package com.payflow.account.repository;

import com.payflow.account.domain.AccountHold;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;

public interface AccountHoldRepository extends JpaRepository<AccountHold, Long> {
    Optional<AccountHold> findByReferenceId(String referenceId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT h FROM AccountHold h WHERE h.referenceId = ?1")
    Optional<AccountHold> findByReferenceIdForUpdate(String referenceId);

    @Modifying
    @Query(value = """
            INSERT INTO account_hold (reference_id, account_id, amount, status)
            VALUES (?1, ?2, ?3, ?4)
            ON CONFLICT (reference_id) DO NOTHING
            """, nativeQuery = true)
    int insertIfAbsent(String referenceId, String accountId, Long amount, String status);
}
