#!/usr/bin/env bash
# Walks one trade through the full lifecycle against a running service (sbt run).
set -euo pipefail
API=${API:-http://localhost:8080}

echo "--- 1. Book a trade from a FIX ExecutionReport (35=8)"
curl -s -X POST "$API/fix" -H "Content-Type: text/plain" --data-binary @examples/execution-report.fix; echo

echo "--- 2. Send the confirmation"
curl -s -X POST "$API/trades/EXEC-20261215-0001/confirmations" -H 'Content-Type: application/json' -d '{"channel":"Fix"}'; echo

echo "--- 3. Outbound 35=AK Confirmation"
curl -s "$API/trades/EXEC-20261215-0001/confirmation.fix"; echo

echo "--- 4. Broker rejects: missing settlement instructions (35=AU, 940=2, 774=2)"
curl -s -X POST "$API/fix" -H "Content-Type: text/plain" --data-binary @examples/confirmation-ack-rejected.fix; echo

echo "--- 5. Ops amend the account and re-send (ConfirmTransType becomes Replace)"
curl -s -X POST "$API/trades/EXEC-20261215-0001/amend" -H 'Content-Type: application/json' -d '{"account":"FUND-A-CUSTODY-2"}'; echo
curl -s -X POST "$API/trades/EXEC-20261215-0001/confirmations" -H 'Content-Type: application/json' -d '{"channel":"Fix"}'; echo

echo "--- 6. Broker affirms (35=AU, 940=3)"
curl -s -X POST "$API/fix" -H "Content-Type: text/plain" --data-binary @examples/confirmation-ack-affirmed.fix; echo

echo "--- 7. Audit trail and dashboard"
curl -s "$API/trades/EXEC-20261215-0001/events"; echo
curl -s "$API/dashboard"; echo
