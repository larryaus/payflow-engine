#!/usr/bin/env bash
set -euo pipefail

api="${GATEWAY:-http://localhost:8080}/api/v1"
accounts=(acc001 acc002 SETTLE_NPP SETTLE_BECS SETTLE_RITS SETTLE_SWIFT)
deltas=(-15650000 5000 25000 120000 15000000 500000)
payees=(acc002 PAYEE_CBA_01 PAYEE_WBC_01 PAYEE_CBA_01 PAYEE_HSBC_HK PAYEE_CBA_CLOSED)
rails=(INTERNAL NPP RITS BECS SWIFT NPP)
credits=(acc002 SETTLE_NPP SETTLE_RITS SETTLE_BECS SETTLE_SWIFT)
amounts=(5000 25000 15000000 120000 500000 10000)
before=() ids=() orders=()
run="$(date +%s)-$$-$RANDOM-$RANDOM"

# Pace even the initial and final reads, which can otherwise exceed the gateway rate limit.
request() {
  sleep 0.12
  curl --max-time 8 -fsS "$@"
}
fail() {
  echo "$*" >&2
  exit 1
}
balance() {
  request "$api/accounts/$1/balance" | jq -ec '
    select([.available_balance,.frozen_balance,.held_balance] | all(type == "number"))'
}
for account in "${accounts[@]}"; do
  before+=("$(balance "$account")")
done
for i in "${!payees[@]}"; do
  method=BANK_TRANSFER
  memo=""
  if [[ ${rails[i]} == BECS ]]; then
    method=BATCH
    memo=Payroll
  fi
  body=$(jq -nc --arg payee "${payees[i]}" --argjson amount "${amounts[i]}" \
    --arg method "$method" --arg memo "$memo" \
    '{from_account:"acc001",to_account:$payee,amount:$amount,currency:"AUD",payment_method:$method,memo:$memo}')
  order=$(request -H "Content-Type: application/json" -H "Idempotency-Key: demo-$run-$i" \
    -d "$body" "$api/payments")
  id=$(jq -er '.payment_id | strings | select(length > 0)' <<<"$order")
  ids+=("$id")
  jq -er '[.payment_id,.rail,.routing_reason] | @tsv' <<<"$order"
done

deadline=$((SECONDS + 150))
while true; do
  terminal=0
  for i in "${!ids[@]}"; do
    (( SECONDS < deadline )) || fail "Timed out waiting for settlements"
    orders[i]=$(request "$api/payments/${ids[i]}")
    case $(jq -er '.status' <<<"${orders[i]}") in
      COMPLETED|FAILED|REJECTED|REFUNDED) terminal=$((terminal + 1)) ;;
    esac
  done
  [[ $terminal == "${#ids[@]}" ]] && break
  sleep 3
done

printf '%s\t%s\t%s\t%s\n' PAYMENT_ID RAIL STATUS REASON
for order in "${orders[@]}"; do
  jq -r '[.payment_id,.rail,.status,(.rail_result_reason // "")] | @tsv' <<<"$order"
done
for i in "${!ids[@]}"; do
  order=${orders[i]}
  entries=$(request "$api/ledger/entries?payment_id=${ids[i]}")
  if [[ ${payees[i]} == PAYEE_CBA_CLOSED ]]; then
    jq -e '.rail == "NPP" and .status == "FAILED" and (.rail_result_reason | contains("AC04"))' \
      <<<"$order" >/dev/null || fail "Expected AC04 rejection for ${ids[i]}"
    jq -e '. == []' <<<"$entries" >/dev/null || fail "Rejected payment has a ledger entry"
  else
    jq -e --arg rail "${rails[i]}" '.rail == $rail and .status == "COMPLETED"' \
      <<<"$order" >/dev/null || fail "Unexpected outcome for ${ids[i]}"
    jq -e --arg credit "${credits[i]}" 'length == 1 and .[0].creditAccount == $credit' \
      <<<"$entries" >/dev/null || fail "Unexpected ledger entries for ${ids[i]}: $entries"
  fi
done

for i in "${!accounts[@]}"; do
  after=$(balance "${accounts[i]}")
  jq -e --argjson before "${before[i]}" --argjson delta "${deltas[i]}" '
    .available_balance == $before.available_balance + $delta and
    .frozen_balance == $before.frozen_balance and .held_balance == $before.held_balance' \
    <<<"$after" >/dev/null || fail "Balance mismatch for ${accounts[i]}: ${before[i]} -> $after"
done
echo "Verified six payments, ledger entries and account balance deltas."
