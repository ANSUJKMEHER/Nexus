#!/usr/bin/env bash
set -euo pipefail

CORE="http://localhost:8080"
DIST="http://localhost:8081"
SIM="http://localhost:8082"
PROP="11111111-1111-1111-1111-111111111111"
ROOM_DLX="aaaaaaaa-0000-0000-0000-000000000001"
ROOM_STE="aaaaaaaa-0000-0000-0000-000000000002"
RATE_BAR="bbbbbbbb-0000-0000-0000-000000000001"

wait_healthy() {
  local name="$1"
  local url="$2"
  echo "Waiting for ${name} (${url})..."
  for i in $(seq 1 60); do
    if curl -fsS "${url}" | grep -q '"status":"UP"'; then
      echo "✓ ${name} is UP"
      return 0
    fi
    sleep 2
  done
  echo "✗ ${name} failed to become healthy" >&2
  return 1
}

wait_healthy "core" "${CORE}/actuator/health"
wait_healthy "distribution" "${DIST}/actuator/health"
wait_healthy "channel-simulator" "${SIM}/actuator/health"

D_CONC=$(date -u -d "+12 days" +%Y-%m-%d)
D_DRIFT=$(date -u -d "+1 day" +%Y-%m-%d)
D_RATE=$(date -u -d "+3 days" +%Y-%m-%d)

echo "--- [1/5] Scenario A: 12 concurrent direct bookings vs 5 Executive Suites ---"
TMP_CODES=$(mktemp)
for i in $(seq 1 12); do
  (
    code=$(curl -sS -o /dev/null -w "%{http_code}" \
      -X POST "${CORE}/v1/reservations" \
      -H "Content-Type: application/json" \
      -H "Idempotency-Key: e2e-conc-${i}-${RANDOM}" \
      -d "{\"propertyId\":\"${PROP}\",\"guestRef\":\"E2E-${i}\",\"currency\":\"INR\",\"lines\":[{\"roomTypeId\":\"${ROOM_STE}\",\"stayDate\":\"${D_CONC}\",\"qty\":1,\"unitPriceMinor\":1550000,\"currency\":\"INR\"}]}")
    echo "${code}" >> "${TMP_CODES}"
  ) &
done
wait
BOOKED=$(grep -c '^201$' "${TMP_CODES}" || true)
CONFLICTS=$(grep -c '^409$' "${TMP_CODES}" || true)
ERRORS=$(grep -vcE '^(201|409)$' "${TMP_CODES}" || true)
echo "Concurrency results -> 201=${BOOKED}, 409=${CONFLICTS}, other=${ERRORS}"
rm -f "${TMP_CODES}"
test "${BOOKED}" -eq 5
test "${CONFLICTS}" -eq 7
test "${ERRORS}" -eq 0

echo "--- [2/5] Scenario B: Duplicate signed webhook via Channel Simulator ---"
curl -fsS -X POST "${SIM}/v1/sim/webhooks/scenario" \
  -H "Content-Type: application/json" \
  -d "{\"channelCode\":\"CHANNEL_A\",\"scenario\":\"DUPLICATE\",\"qty\":1}" | grep -q "externalReservationId"

echo "--- [3/5] Scenario C: Out-of-order CANCEL(rev=3) before CREATE(rev=1) ---"
curl -fsS -X POST "${SIM}/v1/sim/webhooks/scenario" \
  -H "Content-Type: application/json" \
  -d "{\"channelCode\":\"CHANNEL_A\",\"scenario\":\"OUT_OF_ORDER_CANCEL_FIRST\",\"qty\":1}" | grep -q "externalReservationId"
sleep 3
curl -fsS "${CORE}/v1/ops/inbound-messages" | grep -q "STALE_IGNORED"
echo "✓ Cancel-before-create tombstone verified (STALE_IGNORED present)"

echo "--- [4/5] Scenario F: Drift injection & fenced reconciliation repair ---"
curl -fsS -X POST "${SIM}/v1/sim/drift" \
  -H "Content-Type: application/json" \
  -d "{\"channelCode\":\"CHANNEL_B\",\"roomTypeId\":\"${ROOM_DLX}\",\"stayDate\":\"${D_DRIFT}\",\"corruptAvailable\":99}" > /dev/null
RECON_JSON=$(curl -fsS -X POST "${DIST}/v1/reconciliations/trigger?channelCode=CHANNEL_B")
echo "Reconciliation output: ${RECON_JSON}"
echo "${RECON_JSON}" | grep -q '"status":"COMPLETED"'
echo "${RECON_JSON}" | grep -qE '"repairedCount":[1-9]'

echo "--- [5/5] Rates API & Oversell force-accept check ---"
curl -fsS -X PUT "${CORE}/v1/room-types/${ROOM_DLX}/rates" \
  -H "Content-Type: application/json" \
  -d "{\"ratePlanId\":\"${RATE_BAR}\",\"from\":\"${D_RATE}\",\"to\":\"${D_RATE}\",\"priceMinor\":1199000,\"currency\":\"INR\"}" | grep -q "1199000"

curl -fsS -X POST "${SIM}/v1/sim/webhooks/scenario" \
  -H "Content-Type: application/json" \
  -d "{\"channelCode\":\"CHANNEL_B\",\"scenario\":\"CREATE\",\"qty\":20}" > /dev/null
sleep 3
curl -fsS "${CORE}/v1/incidents" | grep -q '"incidentType":"OVERSELL"'
echo "✓ Force-accept oversell incident created cleanly"

echo "--- [6/7] Scenario D: Single-channel outage isolation & recovery ---"
curl -fsS -X PUT "${SIM}/v1/sim/faults/CHANNEL_A" -H "Content-Type: application/json" -d '{"offline":true}' > /dev/null
D_OUTAGE=$(date -u -d "+16 days" +%Y-%m-%d)
curl -fsS -X POST "${CORE}/v1/reservations" -H "Content-Type: application/json" -H "Idempotency-Key: e2e-outage-${RANDOM}" \
  -d "{\"propertyId\":\"${PROP}\",\"guestRef\":\"E2E-OUTAGE\",\"currency\":\"INR\",\"lines\":[{\"roomTypeId\":\"${ROOM_DLX}\",\"stayDate\":\"${D_OUTAGE}\",\"qty\":1,\"unitPriceMinor\":850000,\"currency\":\"INR\"}]}" > /dev/null
curl -fsS -X PUT "${SIM}/v1/sim/faults/CHANNEL_A" -H "Content-Type: application/json" -d '{"offline":false}' > /dev/null
echo "✓ Core booking succeeded during Channel A outage; Channel A restored"

echo "--- [7/7] Scenario E: Kafka outage durability (outbox stays PENDING, drains on restore) ---"
if command -v docker >/dev/null 2>&1; then
  docker compose stop kafka
  D_KAFKA=$(date -u -d "+19 days" +%Y-%m-%d)
  curl -fsS -X POST "${CORE}/v1/reservations" -H "Content-Type: application/json" -H "Idempotency-Key: e2e-kafka-${RANDOM}" \
    -d "{\"propertyId\":\"${PROP}\",\"guestRef\":\"E2E-KAFKA-DOWN\",\"currency\":\"INR\",\"lines\":[{\"roomTypeId\":\"${ROOM_DLX}\",\"stayDate\":\"${D_KAFKA}\",\"qty\":1,\"unitPriceMinor\":850000,\"currency\":\"INR\"}]}" > /dev/null
  PENDING_DOWN=$(curl -fsS "${CORE}/v1/ops/summary" | sed -n 's/.*"pendingOutboxEvents":\([0-9]*\).*/\1/p')
  echo "Pending outbox while Kafka stopped: ${PENDING_DOWN}"
  test "${PENDING_DOWN}" -ge 1
  docker compose start kafka
  for i in $(seq 1 30); do
    PENDING_UP=$(curl -fsS "${CORE}/v1/ops/summary" | sed -n 's/.*"pendingOutboxEvents":\([0-9]*\).*/\1/p')
    if [ "${PENDING_UP}" -eq 0 ]; then
      echo "✓ Kafka restored and outbox drained cleanly to 0 pending events"
      break
    fi
    sleep 2
  done
  test "${PENDING_UP}" -eq 0
fi

echo "=== ALL LIVE DOCKER COMPOSE E2E SMOKE SCENARIOS PASSED ==="
