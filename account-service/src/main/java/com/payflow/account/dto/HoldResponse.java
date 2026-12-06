package com.payflow.account.dto;

import com.payflow.account.domain.AccountHold;

public record HoldResponse(String reference_id, String account_id, Long amount,
                           AccountHold.Status status, String captured_to) {}
