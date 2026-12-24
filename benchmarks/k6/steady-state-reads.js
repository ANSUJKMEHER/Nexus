import http from "k6/http";
import { check, sleep } from "k6";

// Mixed read-heavy ARI availability workload (steady-state baseline)
export const options = {
  stages: [
    { duration: "15s", target: 20 },
    { duration: "45s", target: 50 },
    { duration: "15s", target: 0 },
  ],
  thresholds: {
    http_req_failed: ["rate<0.01"],
    http_req_duration: ["p(95)<150", "p(99)<300"],
  },
};

const BASE = __ENV.CORE_BASE_URL || "http://localhost:8080";
const PROPERTY_ID = "11111111-1111-1111-1111-111111111111";

export default function () {
  const from = new Date().toISOString().slice(0, 10);
  const to = new Date(Date.now() + 14 * 86400_000).toISOString().slice(0, 10);
  const res = http.get(`${BASE}/v1/properties/${PROPERTY_ID}/availability?from=${from}&to=${to}`);
  check(res, { "availability 200": (r) => r.status === 200 });
  sleep(0.2);
}
