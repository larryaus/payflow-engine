package com.payflow.account.service;

import com.payflow.account.controller.AccountController;
import com.payflow.account.domain.Account;
import com.payflow.account.domain.AccountHold;
import com.payflow.account.exception.GlobalExceptionHandler;
import com.payflow.account.exception.HoldConflictException;
import com.payflow.account.repository.AccountHoldRepository;
import com.payflow.account.repository.AccountRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AccountServiceTest {

    private final Map<String, AccountHold> rows = new HashMap<>();
    private final AccountHoldRepository holds = mock(AccountHoldRepository.class);
    private final Account payer = new Account();
    private final Account target = new Account();
    private AccountService service;
    private MockMvc http;

    @BeforeEach
    void setUp() {
        payer.credit(1000L);
        AccountRepository accounts = mock(AccountRepository.class);
        when(accounts.findByAccountId("payer")).thenReturn(Optional.of(payer));
        when(accounts.findByAccountId("target")).thenReturn(Optional.of(target));
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        service = new AccountService(accounts, holds, transactions);
        http = MockMvcBuilders.standaloneSetup(new AccountController(service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        when(holds.insertIfAbsent(anyString(), anyString(), anyLong(), anyString())).thenAnswer(inv -> {
            String ref = inv.getArgument(0);
            AccountHold row = new AccountHold();
            ReflectionTestUtils.setField(row, "referenceId", ref);
            ReflectionTestUtils.setField(row, "accountId", inv.getArgument(1));
            ReflectionTestUtils.setField(row, "amount", inv.getArgument(2));
            ReflectionTestUtils.setField(row, "status", AccountHold.Status.valueOf(inv.getArgument(3)));
            return rows.putIfAbsent(ref, row) == null ? 1 : 0;
        });
        when(holds.findByReferenceIdForUpdate(anyString())).thenAnswer(inv ->
                Optional.ofNullable(rows.get(inv.getArgument(0))));
        when(holds.findByReferenceId(anyString())).thenAnswer(inv ->
                Optional.ofNullable(rows.get(inv.getArgument(0))));
    }

    private void assertBalances(long available, long frozen, long held, long credited) {
        assertThat(payer.getAvailableBalance()).as("payer available").isEqualTo(available);
        assertThat(payer.getFrozenBalance()).as("payer frozen").isEqualTo(frozen);
        assertThat(payer.getHeldBalance()).as("payer held").isEqualTo(held);
        assertThat(target.getAvailableBalance()).as("target available").isEqualTo(credited);
        assertThat(target.getFrozenBalance()).as("target frozen").isZero();
        assertThat(target.getHeldBalance()).as("target held").isZero();
        long total = payer.getAvailableBalance() + payer.getFrozenBalance()
                + target.getAvailableBalance() + target.getFrozenBalance();
        assertThat(total).as("total funds").isEqualTo(1000);
    }

    @Test
    void createAndCaptureAreIdempotent() {
        service.createHold("pay", "payer", 300L);
        assertBalances(700, 300, 300, 0);
        service.createHold("pay", "payer", 300L);
        assertBalances(700, 300, 300, 0);

        InOrder ordered = inOrder(holds);
        ordered.verify(holds, times(2)).insertIfAbsent("pay", "payer", 300L, "HELD");
        ordered.verify(holds).findByReferenceIdForUpdate("pay");
        service.captureHold("pay", "target");
        assertBalances(700, 0, 0, 300);
        assertThat(rows.get("pay").getStatus()).isEqualTo(AccountHold.Status.CAPTURED);
        assertThat(rows.get("pay").getCapturedTo()).isEqualTo("target");
        service.captureHold("pay", "target");
        assertBalances(700, 0, 0, 300);
        service.createHold("pay", "payer", 300L);
        assertBalances(700, 0, 0, 300);
        ordered.verify(holds, times(2)).findByReferenceIdForUpdate("pay");
        ordered.verify(holds).insertIfAbsent("pay", "payer", 300L, "HELD");
        ordered.verify(holds).findByReferenceIdForUpdate("pay");
        verify(holds, never()).findByReferenceId(anyString());
    }

    @Test
    void mismatchedCreateAndCaptureTargetConflictOverHttp() throws Exception {
        service.createHold("pay", "payer", 300L);
        http.perform(post("/api/v1/accounts/holds").param("reference_id", "pay")
                        .param("account_id", "payer").param("amount", "301"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error_code").value("HOLD_CONFLICT"));
        assertBalances(700, 300, 300, 0);
        http.perform(post("/api/v1/accounts/holds").param("reference_id", "pay")
                        .param("account_id", "target").param("amount", "300"))
                .andExpect(status().isConflict());
        assertBalances(700, 300, 300, 0);
        service.captureHold("pay", "target");
        assertBalances(700, 0, 0, 300);
        http.perform(post("/api/v1/accounts/holds/pay/capture").param("to_account", "other"))
                .andExpect(status().isConflict());
        assertBalances(700, 0, 0, 300);
        http.perform(post("/api/v1/accounts/holds/pay/release").param("account_id", "payer"))
                .andExpect(status().isConflict());
        assertBalances(700, 0, 0, 300);
    }

    @Test
    void releaseChecksOwnerAndIsIdempotent() throws Exception {
        service.createHold("pay", "payer", 300L);
        assertBalances(700, 300, 300, 0);
        http.perform(post("/api/v1/accounts/holds/pay/release").param("account_id", "target"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error_code").value("HOLD_CONFLICT"));
        assertBalances(700, 300, 300, 0);
        service.releaseHold("pay", "payer");
        assertThat(rows.get("pay").getStatus()).isEqualTo(AccountHold.Status.RELEASED);
        assertBalances(1000, 0, 0, 0);
        service.releaseHold("pay", "payer");
        assertBalances(1000, 0, 0, 0);
        http.perform(post("/api/v1/accounts/holds/pay/capture").param("to_account", "target"))
                .andExpect(status().isConflict());
        assertBalances(1000, 0, 0, 0);
        verify(holds, times(4)).findByReferenceIdForUpdate("pay");
        verify(holds, never()).findByReferenceId(anyString());
    }

    @Test
    void releaseBeforeCreateTombstonesReference() {
        service.releaseHold("pay", "payer");
        assertBalances(1000, 0, 0, 0);
        service.releaseHold("pay", "payer");
        assertBalances(1000, 0, 0, 0);
        AccountHold tombstone = rows.get("pay");
        assertThat(tombstone.getAmount()).isZero();
        assertThat(tombstone.getAccountId()).isEqualTo("payer");
        assertThat(tombstone.getStatus()).isEqualTo(AccountHold.Status.RELEASED);
        assertThatThrownBy(() -> service.createHold("pay", "payer", 300L)).isInstanceOf(HoldConflictException.class);
        assertBalances(1000, 0, 0, 0);
        assertThatThrownBy(() -> service.releaseHold("pay", "target")).isInstanceOf(HoldConflictException.class);
        assertBalances(1000, 0, 0, 0);
        verify(holds, times(3)).findByReferenceIdForUpdate("pay");
    }

    @Test
    void legacyOperationsPreserveMultipleActiveHolds() {
        service.freezeAmount("payer", 150L);
        assertBalances(850, 150, 0, 0);
        service.createHold("one", "payer", 300L);
        assertBalances(550, 450, 300, 0);
        service.createHold("two", "payer", 200L);
        assertBalances(350, 650, 500, 0);
        assertThatThrownBy(() -> service.transfer("payer", "target", 151L)).isInstanceOf(IllegalStateException.class);
        assertBalances(350, 650, 500, 0);
        assertThatThrownBy(() -> service.unfreezeAmount("payer", 151L)).isInstanceOf(IllegalStateException.class);
        assertBalances(350, 650, 500, 0);
        service.transfer("payer", "target", 100L);
        assertBalances(350, 550, 500, 100);
        service.unfreezeAmount("payer", 50L);
        assertBalances(400, 500, 500, 100);
        service.captureHold("two", "target");
        assertBalances(400, 300, 300, 300);
        service.releaseHold("one", "payer");
        assertBalances(700, 0, 0, 300);
    }

    @Test
    void holdLookupReportsOwnerAmountAndCaptureTarget() throws Exception {
        service.createHold("pay", "payer", 300L);
        http.perform(get("/api/v1/accounts/holds/pay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reference_id").value("pay"))
                .andExpect(jsonPath("$.account_id").value("payer"))
                .andExpect(jsonPath("$.amount").value(300))
                .andExpect(jsonPath("$.status").value("HELD"));
        service.captureHold("pay", "target");
        http.perform(get("/api/v1/accounts/holds/pay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CAPTURED"))
                .andExpect(jsonPath("$.captured_to").value("target"));
    }

    @Test
    void unknownReferenceIsMissing() throws Exception {
        assertThatThrownBy(() -> service.captureHold("missing", "target")).isInstanceOf(IllegalArgumentException.class);
        http.perform(get("/api/v1/accounts/holds/missing")).andExpect(status().isNotFound());
        assertBalances(1000, 0, 0, 0);
    }
}
