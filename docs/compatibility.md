# Compatibility

[← Back to README](../README.md)

| | Minimum | Why |
| --- | --- | --- |
| **Android, publisher** | **API 21 (5.0)** | `WebResourceRequest` in `shouldInterceptRequest` is API 21. `WebView.getCurrentWebViewPackage()` (API 26) is guarded. |
| **Android with the Approov SDK** | **API 23 (6.0)** | `io.approov:approov-android-sdk` 3.5.3 declares `minSdkVersion 23`. |
| **WebView** | **Chromium 44** | Cookies set through `CookieManager` with `Secure`, `HttpOnly` and `Max-Age` behave the same from 44 to 150, and `getRequestHeaders()` shows page-set headers on all of them. |

Tested WebViews: the stock WebViews of the API 23, 28, 31, 33, 34 and 36 emulators (Chromium 44, 66, 91, 109, 113 and 150). What ran on which: [Test evidence](evidence.md).

Building this repository needs JDK 17 to 21 (Gradle 8.13 does not run on JDK 25).

## Older WebViews (before Chromium 80)

| Problem | What the publisher does |
| --- | --- |
| They reject `SameSite=None` | The attribute is left out (their default is None). |
| They may hide `HttpOnly` cookies from `getCookie()` | The publisher cannot see its own cookie, so it writes it again for every request. |
| They hide an `HttpOnly` session cookie too | Cookie binding cannot read it, so the JWT stays unbound and a backend that enforces the binding rejects it. Header binding is not affected. |

## Device clock

The publisher counts a Custom JWT's lifetime as `exp - iat` from the moment it asked for it, so a device clock that is ahead of or behind the issuer does not change how long the cookie lives. Approov Custom JWTs carry `iat`. A JWT without `iat` is compared with the device clock, and one that looks expired on arrival counts as a failed fetch.

Not yet measured: a real device with a wrong clock against the real SDK. The unit tests cover 400 s either way.

## Other notes

- **Before API 24** there is no Network Security Configuration. That only affects the harness app's trust of the test CA, not the library.
- **No JavaScript is injected**, so the page's language level does not matter.
