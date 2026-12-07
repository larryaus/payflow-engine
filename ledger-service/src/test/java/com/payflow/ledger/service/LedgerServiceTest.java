package com.payflow.ledger.service;

import com.payflow.ledger.controller.LedgerController;
import com.payflow.ledger.domain.LedgerEntry;
import com.payflow.ledger.exception.GlobalExceptionHandler;
import com.payflow.ledger.exception.LedgerConflictException;
import com.payflow.ledger.repository.LedgerEntryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class LedgerServiceTest {

    private LedgerEntryRepository repository;
    private LedgerService service;
    private MockMvc http;
    private final Map<List<String>, LedgerEntry> entries = new HashMap<>();

    @BeforeEach
    void setUp() {
        repository = mock(LedgerEntryRepository.class);
        when(repository.insertIfAbsent(anyString(), anyString(), anyString(), anyString(), anyLong(), anyString()))
                .thenAnswer(inv -> {
                    LedgerEntry entry = new LedgerEntry();
                    entry.setEntryId(inv.getArgument(0));
                    entry.setPaymentId(inv.getArgument(1));
                    entry.setDebitAccount(inv.getArgument(2));
                    entry.setCreditAccount(inv.getArgument(3));
                    entry.setAmount(inv.getArgument(4));
                    entry.setEntryType(inv.getArgument(5));
                    entry.setStatus("COMPLETED");
                    return entries.putIfAbsent(List.of(entry.getPaymentId(), entry.getEntryType()), entry) == null ? 1 : 0;
                });
        when(repository.findByPaymentIdAndEntryType(anyString(), anyString())).thenAnswer(inv ->
                Optional.ofNullable(entries.get(List.of(inv.<String>getArgument(0), inv.<String>getArgument(1)))));
        service = new LedgerService(repository);
        http = MockMvcBuilders.standaloneSetup(new LedgerController(service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void createEntryRecordsBothSides() {
        LedgerEntry entry = service.createEntry("PAY_1", "acc001", "acc002", 500L);

        assertThat(entry.getPaymentId()).isEqualTo("PAY_1");
        assertThat(entry.getDebitAccount()).isEqualTo("acc001");
        assertThat(entry.getCreditAccount()).isEqualTo("acc002");
        assertThat(entry.getAmount()).isEqualTo(500L);
        assertThat(entry.getEntryType()).isEqualTo("PAYMENT");
        assertThat(entry.getCurrency()).isEqualTo("AUD");
        assertThat(entry.getStatus()).isEqualTo("COMPLETED");
    }

    @Test
    void reverseEntrySwapsDebitAndCredit() {
        LedgerEntry reversal = service.reverseEntry("PAY_1", "acc001", "acc002", 500L);

        assertThat(reversal.getDebitAccount()).isEqualTo("acc002");
        assertThat(reversal.getCreditAccount()).isEqualTo("acc001");
        assertThat(reversal.getAmount()).isEqualTo(500L);
        assertThat(reversal.getEntryType()).isEqualTo("REVERSAL");
    }

    @Test
    void identicalPostingReturnsStoredEntryAndMismatchConflicts() {
        LedgerEntry first = service.createEntry("PAY_1", "acc001", "acc002", 500L);
        assertThat(service.createEntry("PAY_1", "acc001", "acc002", 500L)).isSameAs(first);
        assertThatThrownBy(() -> service.createEntry("PAY_1", "acc001", "acc002", 501L))
                .isInstanceOf(LedgerConflictException.class);
        assertThat(entries).hasSize(1);
    }

    @Test
    void comparesReversalAgainstSwappedAccounts() {
        LedgerEntry first = service.reverseEntry("PAY_1", "acc001", "acc002", 500L);
        assertThat(service.reverseEntry("PAY_1", "acc001", "acc002", 500L)).isSameAs(first);
        assertThat(first.getPaymentId()).isEqualTo("REVERSAL_PAY_1");
        assertThatThrownBy(() -> service.reverseEntry("PAY_1", "acc002", "acc001", 500L))
                .isInstanceOf(LedgerConflictException.class);
        assertThat(entries).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({"acc003, acc002, 500", "acc001, acc003, 500", "acc001, acc002, 501"})
    void conflictingReplaysLeaveBothPostingsIntact(String debit, String credit, long amount) throws Exception {
        LedgerEntry payment = service.createEntry("PAY_1", "acc001", "acc002", 500L);
        LedgerEntry reversal = service.reverseEntry("PAY_1", "acc001", "acc002", 500L);

        for (String path : List.of("/api/v1/ledger/entries", "/api/v1/ledger/entries/reverse")) {
            http.perform(post(path).param("reference_id", "PAY_1")
                            .param("debit_account", debit).param("credit_account", credit)
                            .param("amount", Long.toString(amount)))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error_code").value("LEDGER_CONFLICT"));
        }

        assertThat(service.createEntry("PAY_1", "acc001", "acc002", 500L)).isSameAs(payment);
        assertThat(service.reverseEntry("PAY_1", "acc001", "acc002", 500L)).isSameAs(reversal);
        assertThat(entries).hasSize(2);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0L, -1L, -300_000L})
    void rejectsNonPositiveAmounts(Long amount) {
        assertThatThrownBy(() -> service.createEntry("PAY_1", "acc001", "acc002", amount))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.reverseEntry("PAY_1", "acc001", "acc002", amount))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(repository);
    }

    @Test
    void rejectsSameDebitAndCreditAccount() {
        assertThatThrownBy(() -> service.createEntry("PAY_1", "acc001", "acc001", 500L))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(repository);
    }
}
