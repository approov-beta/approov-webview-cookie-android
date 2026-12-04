# Troubleshooting

[← Back to README](../README.md)

## Setup

| Symptom | Likely cause | Fix |
| --- | --- | --- |
| Requests carry no cookie | `shouldInterceptRequest` is not overridden, or does not pass the request on | Return `publisher.shouldInterceptRequest(request)` from your `WebViewClient`. |
| `IllegalArgumentException: Not a host or host:port` | A protected host was given as a URL | Pass hostnames such as `"api.example.com"`, not `"https://api.example.com/"`. |
| The build fails on JDK 25 | Gradle 8.13 does not run on JDK 25 | Use JDK 17 to 21. |

## Requests rejected by the backend

| Symptom | Likely cause | Fix |
| --- | --- | --- |
| Every protected request gets `401` without a JWT, and the status is rejected | The device failed attestation. On a emulator: no development key | Pass the development key in debug builds with `initialize(context, config, devKey)`. On a device, log the ARC and rejection reasons from the status. See [When attestation fails](how-it-works.md#when-attestation-fails). |
| Every protected request is rejected | Custom JWTs are not enabled, or the backend reads the token from a header only, or it holds the wrong key | Follow [Backend setup](backend-setup.md): enable Custom JWTs, read the `__Host-Approov-Token` cookie, use the key from `approov keyset -getJWKS`. |
| Every Custom JWT fetch fails with `DISABLED` | Custom JWTs are not enabled for the account | `approov customjwt -setEnabled`. |
| The WebView's JWT is also accepted by the native API | No dedicated Custom JWT key set, so both are signed with the account secret | Run the `approov keyset` steps in [Backend setup](backend-setup.md#1-approov-account). |
| Your own verifier rejects real Custom JWTs for the issuer | Approov Custom JWTs carry no `iss` claim | Do not require an issuer, or add one through `Config.claims`. |
| A `file:///android_asset` or asset-loader page sends no cookie | `SameSite=Strict` (the default) is not sent from a page that is not same-site with the API | `config.sameSite = "None"` and `CookieManager.setAcceptThirdPartyCookies(view, true)`. |
| Cross-site requests fail on an old WebView (Chromium 51 to 79) below API 26 | Without a `Context`, the WebView version is unknown and assumed modern, so `SameSite=None` is written and rejected | Pass a `Context` to `ApproovWebViewCookie.publisher`. |
| A navigation arriving from an identity or payment provider on another site has no cookie | `SameSite=Strict` is not sent on cross-site top-level navigations | Keep the document hosts out of the protected hosts and protect only the API hosts. `sameSite` applies to every protected host, so `"Lax"` would weaken the API hosts too. |
| Requests go out without a JWT for a few seconds after a failure | The wait after a failed fetch (2 s, doubling to 30 s) | Expected. The next request after the wait tries again. |

## Session binding

| Symptom | Likely cause | Fix |
| --- | --- | --- |
| Bound requests always rejected | The session value is too short, missing or duplicated, so there is no binding | Use one session cookie or header with a value of 32 characters or more. |
| Cookie-bound requests rejected only on old WebViews; "cookie store hides HttpOnly cookies" logged once | The WebView hides `HttpOnly` cookies, so the publisher cannot read the session cookie | Expected on those WebViews. See [Compatibility](compatibility.md#older-webviews-before-chromium-80). |
| Header-bound requests rejected right after login | The login response set the credential, but the next request did not send it | The JWT follows the header the page sends. Check that the page sends the header on the protected calls. |
| Many attestations, slow requests | The page sends two different values of the bound header to the protected hosts at the same time | Use one credential per WebView for the protected hosts. See [Two values at once](session-binding.md#two-values-at-once). |

## Still stuck?

Run the [test harness](../Testing/README.md) against your setup, or open an issue with the publisher's log output (`Config.logger`).
