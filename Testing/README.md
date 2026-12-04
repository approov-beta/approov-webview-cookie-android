# Testing

[← Back to README](../README.md)

Everything needed to test the library lives in this folder. The only exception is the library's JVM unit tests, which stay in [`webview-cookie/src/test`](../webview-cookie/src/test) where Gradle and Android Studio expect them.

```text
Testing/
├── HarnessApp/    Gradle module :harness-app, hosts a real WebView for the harness
├── WAF/           live check of the WAF binding rule on a real Cloudflare zone
└── Harness/
    ├── backend/   local HTTPS API that enforces token and binding, plus its own tests
    ├── web/       the test pages and suites that run inside the WebView (modern and ES5 legacy)
    ├── runner/    scripts that boot an emulator, run the app and collect results
    └── results/   recorded runs (JSON) and SUMMARY.md
```

| Test | What it proves | Time | Needs |
| --- | --- | --- | --- |
| [Unit tests](#unit-tests) | Publisher and binding logic | ~1 min | JDK 17 to 21, Android SDK |
| [Backend tests](#backend-tests) | The harness API applies the same rules | seconds | Python 3 + `cryptography` |
| [WebView harness](#webview-harness) | A real Android WebView sends acceptable tokens in every situation | minutes per mode | Android emulator, Python 3 |

## Unit tests

```sh
./gradlew :webview-cookie:testDebugUnitTest
```

## Live check of the WAF rules

Before rollout, run the binding rules against your own zone. Use a test hostname that carries no real traffic. From [`WAF`](WAF):

1. `node waf-check.mjs keys` writes a throwaway ES256 key. Put `waf-test-jwks.json` into an API Shield token configuration that reads the `__Host-Approov-Token` cookie.
2. Deploy [`origin-worker.js`](WAF/origin-worker.js) on a Custom Domain such as `webview-test.<your-zone>`. It is a stand-in origin that answers every request.
3. Deploy `cloudflare/waf-binding-rule.txt` and `cloudflare/waf-binding-rule-header.txt` as two Block rules, with that host and token configuration ID (keep `/api`, `https://app.example.com`, `sess` and `authorization`). They can run side by side.
4. `node waf-check.mjs https://webview-test.<your-zone>` sends the 30 cookie cases, and `node waf-check.mjs header https://webview-test.<your-zone>` the 19 header cases. 403 means a rule blocked the request; 400 means Cloudflare refused it before the rules (it does that for a repeated `Authorization` header).

Remove the test rules, token configuration, Worker and DNS record when you are done.

## Backend tests

```sh
pip3 install cryptography
python3 Testing/Harness/backend/test_session_binding.py   # session-binding rule
python3 Testing/Harness/backend/test_signature.py         # ES256 verification of Custom JWTs
```

## WebView harness

Real Android WebView runs against a loopback HTTPS API that rejects missing, expired or tampered tokens. **A passing check means the WebView sent an acceptable Approov token cookie.**

```mermaid
flowchart LR
    Runner["runner/run_android.py"] -- "boots emulator (read-only overlay),<br/>adb reverse to backend,<br/>installs app" --> App["HarnessApp<br/>(real WebView +<br/>cookie publisher)"]
    App -- "loads" --> Suite["web/suite.js<br/>(knows nothing<br/>about the library)"]
    Suite -- "fetch, XHR, images,<br/>forms, WebSockets…" --> Backend["backend/server.py<br/>enforces token<br/>and binding"]
    Backend -- "accept / reject" --> Suite
    Suite -- "check results" --> Runner
    Runner --> Results[("results/*.json")]
```

### Run it

```sh
pip3 install cryptography

# 1. Disposable CA and certificate. Replaces the placeholder Testing/HarnessApp/src/main/res/raw/harness_ca.pem
#    (harness-only trust anchor: do not commit the generated file)
python3 Testing/Harness/backend/certificates.py

# 2. Start the test API on ports 18843/18844
python3 Testing/Harness/backend/server.py &

# 3. Build the harness app
./gradlew :harness-app:assembleDebug

# 4. Run modes on an AVD (name, emulator port)
python3 Testing/Harness/runner/run_android.py Medium_Phone_API_36.0 5590
python3 Testing/Harness/runner/run_android.py Medium_Phone_API_36.0 5590 mockBound mockHeader --lifetime 14 --loop 31

# 5. Tables from results/*.json
python3 Testing/Harness/runner/summarize.py
```

Set `HARNESS_RESULTS_DIR` to save a run outside the recorded results. The runner records the Android API and WebView version and exits with an error for a missing or failed check.

<details>
<summary>Running with the real Approov SDK</summary>

```sh
APPROOV_CONFIG=... APPROOV_DEV_KEY=... \
  python3 Testing/Harness/runner/run_android.py Medium_Phone_API_36.0 5590 real realLong
```

For Custom JWTs, start `server.py` with the WebView key through `APPROOV_JWKS` (ES256, from `approov keyset -getJWKS`) or `APPROOV_TOKEN_SECRET` (HS256). Configuring real verification keys disables the built-in mock key. Approov tokens carry no `iss` claim, so leave `APPROOV_TOKEN_ISSUER` unset unless your account adds one. Use `realBound` for Custom JWTs from the SDK.

</details>

<details>
<summary>Running alongside the iOS harness, Play Store images, older WebViews</summary>

- **Both harnesses at once.** The backend uses the same ports as the iOS harness. Set `HARNESS_LISTEN_PORTS=28843,28844` for both `server.py` and `run_android.py`: the backend then listens on those host ports and the runner maps the device's 18843 and 18844 to them.
- **Play Store images.** Add `--settle 150`. Shortly after a fresh boot such an image restarts Google Play services, and Android kills every app that holds one of its providers (the WebView uses its font provider). The run then ends with "no result" for the mode that was running.
- **Stock WebView versions.** `python3 Testing/Harness/runner/probe_webview.py Approov_API_23 Reba_API_31` reports each AVD's WebView version.
- **API 23.** The runner trusts the test CA through the emulator's user store (no Network Security Configuration before API 24).
- **WebViews before Chromium 55.** The app loads `page-legacy.html` with the ES5 `suite-legacy.js` (12 checks). The legacy page has no binding suite.

</details>

### Modes

| Mode | What it runs |
| --- | --- |
| `mock` | Unbound Custom JWT, 20 s mock lifetime |
| `mockFile` | `file:///android_asset` page, `SameSite=None`, third-party cookies on |
| `mockAsset` | HTTPS asset origin served from `shouldInterceptRequest`, cross-site to the API |
| `mockMulti` | A second WebView sharing the store |
| `mockBound` | Custom JWT bound to the session cookie `sess` |
| `mockHeader` | Custom JWT bound to the `Authorization` header the page sends |
| `mockProbe` | Records which request headers `shouldInterceptRequest` sees for page fetch and XHR |
| `mockRejected` | The first two attestations rejected, the third passing: the status calls, what the page is told, and the recovery |
| `real` / `realBound` / `realLong` | Custom JWTs from the Approov SDK; `realLong` runs 330 s and crosses a real expiry |

The default run has the four transport modes on every WebView, adds `mockHeader` and `mockRejected` from Chromium 55 and `mockBound` from Chromium 80.

### What the checks cover

| Suite | Checks |
| --- | --- |
| **Base** | 26 checks: fetch, XHR (async and sync), preflighted POST, images, scripts, iframes, forms, beacons, WebSocket handshakes, cross-site exclusion, HttpOnly, overwrite protection, a concurrent burst, and a freshness loop across token rotations that proves no request ever carries an expired token. In interception modes the loop also proves that a cookie written inside `shouldInterceptRequest` is carried by that same request. |

| **Rejected** | 6: a request without the cookie gets `401 token_missing`, the page learns `rejected` and then `active` through `pageScript`, `window.approovStatus` ends `active`, a request after the recovery is accepted, and the app got one call per attestation: rejected, rejected, active. |

A refused request names the reason in its 401 body and in its record (`token_*` or `binding_*`).

### Notes

- **Device time.** Freshness checks use `remaining + clientSkewSeconds`, because mock tokens are minted with the device clock and emulators drift against the host.
- **Recorded results.** `Harness/results/` holds the recorded runs. [Test evidence](../docs/evidence.md) says which ones used the current code.

## Continuous integration

[`.github/workflows/ci.yml`](../.github/workflows/ci.yml) runs on every pull request:

1. Library build, unit tests and the harness app build (the library AAR is uploaded as an artifact)
2. Backend tests, then `mockBound` and `mockHeader` on a disposable API 36 emulator against the HTTPS verifier

For a tag, a third job creates the GitHub release and attaches `webview-cookie-release.aar`.
