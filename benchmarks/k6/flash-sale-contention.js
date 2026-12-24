import http from "k6/http";
import { check } from "k6";

// Scenario A: Flash-sale contention (100 VUs hammering the exact same room-type + stay-date)
// Expected invariant: total 201 responses <= available inventory; zero 5xx errors; remaining get 409 Conflict.
export const options = {
  scenarios: {
    flash_sale: {
      executor: "per-vu-iterations",
      vus: 100,
      iterations: 1,
      maxDuration: "30s",
    },
  },
  thresholds: {
    http_req_duration: ["p(95)<500"],
  },
};

const BASE = __ENV.CORE_BASE_URL || "http://localhost:8080";
const PROPERTY_ID = "11111111-1111-1111-1111-111111111111";
const ROOM_TYPE_ID = "aaaaaaaa-0000-0000-0000-000000000001";
const STAY_DATE = __ENV.STAY_DATE || new Date(Date.now() + 14 * 86400_000).toISOString().slice(0, 10);

export default function () {
  const payload = JSON.stringify({
    propertyId: PROPERTY_ID,
    guestRef: `K6-VU-${__VU}`,
    currency: "INR",
    lines: [{ roomTypeId: ROOM_TYPE_ID, stayDate: STAY_DATE, qty: 1, unitPriceMinor: 850000, currency: "INR" }],
  });

  const res = http.post(`${BASE}/v1/reservations`, payload, {
    headers: {
      "Content-Type": "application/json",
      "Idempotency-Key": `k6-flash-${__VU}-${Date.now()}`,
    },
  });

  check(res, {
    "status is 201 (booked) or 409 (sold out)": (r) => r.status === 201 || r.status === 409,
    "no 5xx server error": (r) => r.status < 500,
  });
}
