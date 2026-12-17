#!/usr/bin/env bash
# Weekend one demo: two balances, a 250 rupee transfer, the balances again, then the
# same call repeated with the same Idempotency-Key, which must return the same transfer id.
set -euo pipefail
BASE="${BASE:-http://localhost:8080}"

balance() {
  curl -sS "$BASE/api/v1/accounts/$1/balance" | python3 -c 'import json,sys; b=json.load(sys.stdin); print("  account", b["accountId"], ":", b["balanceMinor"], b["currency"], "(source", b["source"] + ")")'
}

echo "Balances before:"
balance 1
balance 2

KEY="demo-$(date +%s)"
echo
echo "Moving 25000 minor units (250.00 INR) from account 1 to account 2, key $KEY"
BODY='{"fromAccountId":1,"toAccountId":2,"amountMinor":25000,"currency":"INR"}'
FIRST=$(curl -sS -X POST "$BASE/api/v1/transfers" -H "Content-Type: application/json" -H "Idempotency-Key: $KEY" -d "$BODY")
echo "  $FIRST"

echo
echo "Balances after:"
balance 1
balance 2

echo
echo "Repeating the identical call with the same key (a client retry):"
SECOND=$(curl -sS -X POST "$BASE/api/v1/transfers" -H "Content-Type: application/json" -H "Idempotency-Key: $KEY" -d "$BODY")
echo "  $SECOND"

FIRST_ID=$(printf '%s' "$FIRST" | python3 -c 'import json,sys; print(json.load(sys.stdin)["id"])')
SECOND_ID=$(printf '%s' "$SECOND" | python3 -c 'import json,sys; print(json.load(sys.stdin)["id"])')
REPLAYED=$(printf '%s' "$SECOND" | python3 -c 'import json,sys; print(json.load(sys.stdin)["replayed"])')
if [ "$FIRST_ID" = "$SECOND_ID" ] && [ "$REPLAYED" = "True" ]; then
  echo
  echo "PASS: the retry returned the same transfer $FIRST_ID with replayed=true, and money moved once."
else
  echo
  echo "FAIL: retry produced a different transfer ($FIRST_ID vs $SECOND_ID, replayed=$REPLAYED)"
  exit 1
fi

echo
echo "Reconciler:"
curl -sS "$BASE/admin/reconcile" | python3 -m json.tool | head -20
