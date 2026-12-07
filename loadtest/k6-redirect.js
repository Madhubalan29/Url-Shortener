// k6 benchmark for the cached redirect hot path.
//
// Setup (one-time, by hand):
//   1. `docker compose up -d` and wait for /actuator/health to report UP.
//   2. Create one API key.
//   3. Shorten ONE URL; record the short code.
//   4. Hit it once so Redis is warm.
//
// Run:
//   SHORT_CODE=abc1234 BASE_URL=http://localhost k6 run loadtest/k6-redirect.js
//
// What this measures:
//   Only the redirect lookup — NOT the full 302 follow. We don't want to
//   also measure the destination server's response. `redirects: 0` keeps
//   k6 from chasing the Location header, so each iteration is one request
//   to our Nginx → shortener-service hop.
//
// Thresholds fail the run if the hot path regresses. If/when a real run
// happens, paste the output into the README verbatim — do not hand-edit.

import http from 'k6/http';
import { check } from 'k6';

const BASE_URL = __ENV.BASE_URL || 'http://localhost';
const SHORT_CODE = __ENV.SHORT_CODE;
if (!SHORT_CODE) {
  throw new Error('SHORT_CODE env var required (create a URL first and pass its short code)');
}

export const options = {
  scenarios: {
    constant_vus: {
      executor: 'constant-vus',
      vus: Number(__ENV.VUS || 50),
      duration: __ENV.DURATION || '1m',
    },
  },
  thresholds: {
    // 302 counts as a success; anything else is an error.
    'http_req_failed': ['rate<0.01'],
    // Keep the cached-redirect p95 under 50ms. Tighten once we have a
    // measured baseline on your actual hardware; the previous README
    // claim of "<10ms" was never backed by numbers and has been removed.
    'http_req_duration': ['p(95)<50', 'p(99)<150'],
  },
};

export default function () {
  const res = http.get(`${BASE_URL}/${SHORT_CODE}`, { redirects: 0 });
  check(res, {
    'is 302': (r) => r.status === 302,
    'has Location header': (r) => !!r.headers['Location'],
  });
}
