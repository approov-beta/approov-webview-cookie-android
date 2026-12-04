# Test evidence

[← Back to README](../README.md)

What has been verified with the 1.0 code: emulator runs against a local HTTPS API that enforces the JWT and the binding, the real Approov SDK, and live checks of both WAF rules on a Cloudflare zone. How to run them yourself: [Testing](../Testing/README.md). Raw results: [`Testing/Harness/results`](../Testing/Harness/results) ([summary](../Testing/Harness/results/SUMMARY.md)).

## At a glance (3 December 2026)

| Area | Result |
| --- | --- |
| Unit tests | 44 of 44 |
| Test backend rules (cookie and header binding) | 28 of 28 |
| Test backend ES256 verification | 9 of 9 |
| WebView harness, mock provider | Every mode passed on all six WebViews, 44 to 150 (table below) |
| WebView harness, real Approov SDK | 4 modes passed on API 36 / WebView 150, 102 checks |
| Attestation rejected | `mockRejected` 6 of 6 on API 36 and API 28. Real SDK without a development key: one `statusListener` call per attestation, none per request (below) |
| `getRequestHeaders()` shows page-set headers | 20 of 20 checks on each of the six WebViews |
| Cookie-binding WAF rule on a live Cloudflare zone | 30 of 30 cases |
| Header-binding WAF rule on a live Cloudflare zone | 19 of 19 cases |

In every run, every request carried a valid JWT. No request went out without the cookie or with an expired JWT, across renewals, with no backstop timer.

## WebView harness, mock provider

Mock Custom JWTs with a 20 s lifetime and a 45 s request loop, so every run crosses two renewals. Checks per run:

| Mode | API 23 / WV 44 | API 28 / WV 66 | API 31 / WV 91 | API 33 / WV 109 | API 34 / WV 113 | API 36 / WV 150 |
| --- | --- | --- | --- | --- | --- | --- |
| `mock` (unbound) | ✅ 12 | ✅ 26 | ✅ 26 | ✅ 26 | ✅ 26 | ✅ 26 |
| `mockFile` | ✅ 12 | ✅ 26 | ✅ 26 | ✅ 26 | ✅ 26 | ✅ 26 |
| `mockAsset` | ✅ 12 | ✅ 26 | ✅ 26 | ✅ 26 | ✅ 26 | ✅ 26 |
| `mockMulti` | ✅ 13 | ✅ 27 | ✅ 27 | ✅ 27 | ✅ 27 | ✅ 27 |
| `mockHeader` (header binding) | n/a | ✅ 10 | ✅ 10 | ✅ 10 | ✅ 10 | ✅ 10 |
| `mockBound` (cookie binding) | n/a | n/a | ✅ 41 | ✅ 41 | ✅ 41 | ✅ 41 |

WebView 44 runs the ES5 page with fewer checks and no binding suites. Cookie binding needs WebView 80 to read an `HttpOnly` session cookie.

Twice the app stopped during the first mode on a freshly booted image, with no crash in the log: API 33 without a settle time, and API 34 after 150 s. This is the harness problem described in [Testing](../Testing/README.md) (the image restarts Google Play services after boot, and Android kills the app). Both passed every mode after a longer settle (150 s and 300 s).

## WebView harness, real Approov SDK

API 36 / WebView 150, an Approov test account, Custom JWTs signed with the account's ES256 key set `exair-es256`. The test backend held only that key set's public key and verified every JWT. The account's token lifetime is shortened to 30 s (45 s with the grace period) for testing, so the runs cross real renewals.

| Mode | Checks | Requests | Custom JWTs fetched |
| --- | --- | --- | --- |
| `real` (unbound) | ✅ 26 | 123 | 2 |
| `realBound` (cookie binding) | ✅ 40 | 149 | 6 |
| `realHeader` (`Authorization` binding) | ✅ 10 | 13 | 5 |
| `realLong` (unbound, 330 s) | ✅ 26 | 660, 310 in the freshness loop | 10 |

In `realLong` the publisher renewed the JWT about every 34 s. The least lifetime a request left with was 10.5 s. Every fetch succeeded.

## Header binding

**Request headers** (`mockProbe`): the page sent `Authorization` and `X-Booking-Session` on `fetch` and XHR, GET and POST, same-origin and cross-origin with credentials, a `Request` object and synchronous XHR. `getRequestHeaders()` showed both with their exact values in every case on every WebView. CORS preflights also reach `shouldInterceptRequest`, with the header names but not their values.

**The header suite** (`mockHeader`, `realHeader`) checks `fetch`, XHR POST, a cross-origin call with a preflight, rotation to a new value, requests without the header, and a value too short to bind.

**Two header values in flight** (`mockHeaderRace`, 150 ms attestations). The fetch counts change from run to run with thread timing; no run has had a failed request:

| Scenario | API 36 / WebView 150 | API 28 / WebView 66 |
| --- | --- | --- |
| Rotation: 10 old-value requests in flight, then 10 new | 0 failed, 5 JWT fetches | 0 failed, 5 |
| 20 requests alternating two values | 0 failed, 13 | 0 failed, 15 |
| Rotation across origins, every request preflighted | 0 failed, 5 | 0 failed, 3 |
| 10 requests alternating, one at a time | 0 failed, 9 | 0 failed, 9 |

## Attestation rejected (4 December 2026)

The harness mode `mockRejected` rejects the first two Custom JWT fetches and passes the third. The page keeps calling its API meanwhile. The harness app runs `status.pageScript()` from `statusListener` and in `onPageFinished`, as [How it works](how-it-works.md#when-attestation-fails) shows.

| WebView | Checks | `statusListener` calls |
| --- | --- | --- |
| API 36 / WebView 150 | ✅ 6 of 6 | `rejected`, `rejected`, `active` |
| API 28 / WebView 66 | ✅ 6 of 6 | `rejected`, `rejected`, `active` |

The page got `401 token_missing` while rejected, learned `rejected` and then `active` through the `approov:status` event, and its next request was accepted.

With the real SDK and no development key, the emulator fails attestation. In one `real` run on API 36 the page made 118 requests and the publisher attested 5 times, 2 s to 30 s apart. `statusListener` got 5 `REJECTED` calls, each with its own ARC, and the log got 5 lines, one per attestation (118 before this change). With the development key, `real` passed 26 of 26 on the same build, and `mock`, `mockBound` and `mockHeader` passed again on API 36 (26, 41 and 10 checks).

## Cloudflare

On 3 December 2026 both rules, exactly as committed (only the host and the token configuration ID replaced), ran side by side on a test hostname of an Enterprise zone with API Shield, behind a stand-in origin. `Testing/WAF/waf-check.mjs`:

- **Cookie rule, 30 of 30:** the `bind` claim, the 8-character minimum, the at-most-half bound for even and odd session lengths, duplicated token and session cookies in both orders, expired, tampered, foreign-key and unsigned tokens, the host, path and preflight scope, an upper-case path, and 150 padding headers.
- **Header rule, 19 of 19:** a matching header, a wrong or missing `bind`, the length bounds, the sender's own token followed by text that ends with a stolen `bind`, the same with a comma and the bound value, a value without a scheme, a duplicated token cookie, 150 padding headers, an upper-case path, a permitted preflight, and a POST.
- Cloudflare refuses a request with `Authorization` sent twice with 400, before the rules run, so the rule's own duplicate check is a second line of defence.

The earlier cookie rule (before the lower-case path and the truncation check) passed 28 of 28 on 23 November 2026.

## Not yet verified

- The real SDK on WebViews other than 150, and with the account's normal 5-minute lifetime.
- A physical device.
- A device with a wrong clock against the real SDK.
