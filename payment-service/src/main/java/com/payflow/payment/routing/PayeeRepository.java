package com.payflow.payment.routing;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface PayeeRepository extends JpaRepository<Payee, Long> {
    Optional<Payee> findByPayeeId(String payeeId);
}
