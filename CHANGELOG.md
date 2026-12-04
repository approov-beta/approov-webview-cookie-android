# Changelog

All notable changes to this project are documented here. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project uses [Semantic Versioning](https://semver.org/).

## [Unreleased]

## [1.0.0] - 2026-12-04

First release. Keeps an Approov Custom JWT in the Android WebView cookie store, so ordinary browser requests to protected hosts carry app attestation without page changes.

### Added

- `ApproovCookiePublisher` writes the JWT as a `__Host-Approov-Token` cookie (`Secure`, `HttpOnly`, `SameSite=Strict` by default) that expires with the JWT.
- `shouldInterceptRequest` prepares the cookie before every request to a protected host, so each request carries a valid JWT. There are no timers and no lifecycle calls.
- One Custom JWT for all protected hosts. A new one is fetched at first use, when the binding changes, and when less than a quarter of its lifetime is left (2 to 30 s). Optional `warmUp()` fetches the first one early.
- Cookie binding (`SessionBinding.cookie(name)`): a suffix of the session cookie (8 to 20 characters, never more than half the value) goes in the `bind` claim. The publisher follows the session cookie, so a login, session change or logout needs no call.
- Header binding (`SessionBinding.header(name)`, such as `Authorization`): the same suffix rule over the header value, read from the request in `shouldInterceptRequest`. No script is injected.
- The JWT's lifetime is `exp - iat` from the start of the fetch, so a wrong device clock does not change it.
- After a failed fetch, the provider is not asked again for the same binding for 2 s, doubling up to 30 s. Network failures and `MITM_DETECTED` keep a JWT that is still valid.
- Fallbacks for WebViews before Chromium 80: `SameSite=None` is left out, and where the store hides `HttpOnly` cookies the cookie is written for every request.
- `Config.statusListener`, `ApproovCookieStatus` (`ACTIVE`, `UNAVAILABLE`, `REJECTED`, `FAILED`, with the SDK status, the ARC and the rejection reasons) and `AttestationRejectedException`: a call on the main thread after each attestation that leaves no valid JWT, and with `ACTIVE` when a JWT is in the cookie again, so an app can show its own page on a device that fails attestation. `pageScript()` tells a page the status through `window.approovStatus` and an `approov:status` event. The publisher never runs it.
- A failed attestation is logged once. Requests in the wait after it attest nothing and log nothing.
- `ApproovWebViewCookie.publisher(context, hosts, binding)` and `publisher(config)` create publishers backed by the Approov SDK.
- `cloudflare/waf-binding-rule.txt` and `cloudflare/waf-binding-rule-header.txt`: Cloudflare WAF rules for cookie and header binding. On a live zone the cookie rule passed 30 of 30 cases and the header rule 19 of 19.
- `Testing/`: a WebView test harness (app, enforcing backend, runner), the live WAF check and recorded results for WebView 44 to 150.

### Security

- The WAF rules reject duplicated token, session cookie and header values, and `bind` claims shorter than 8 characters or longer than half the session value. They match the protected path in lower case and block requests whose headers Cloudflare truncated.
- The header rule rejects a value that is not exactly one scheme and one token, so trailing text or a second value cannot carry a stolen `bind` claim past it.

[Unreleased]: https://github.com/approov-beta/approov-webview-cookie-android/compare/1.0.0...main
[1.0.0]: https://github.com/approov-beta/approov-webview-cookie-android/releases/tag/1.0.0
