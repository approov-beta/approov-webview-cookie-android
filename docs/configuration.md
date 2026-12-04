# Configuration

[← Back to README](../README.md)

## Creating a publisher

```java
// Hosts and binding only
ApproovCookiePublisher publisher = ApproovWebViewCookie.publisher(context, Arrays.asList("api.example.com"), null);

// Every option
ApproovCookiePublisher.Config config = new ApproovCookiePublisher.Config(Arrays.asList("api.example.com"));
config.binding = SessionBinding.header("Authorization");
config.sameSite = "None";
config.context = context;
ApproovCookiePublisher publisher = ApproovWebViewCookie.publisher(config);
```

The publisher copies and checks the configuration when it is created. Changing the `Config` later has no effect. It uses the default `CookieManager`, which serves every WebView of the default profile. Create one publisher per app.

## Options

| Field | Default | Notes |
| --- | --- | --- |
| `protectedHosts` | required | Hostnames, or `host:port`, such as `"api.example.com"`. Not URLs. Only HTTPS requests to them get the cookie. Cookies are not port-scoped, so the cookie is written per hostname. |
| `binding` | `null` | `SessionBinding.cookie(name)`, `SessionBinding.header(name)`, or `null` for an unbound JWT. See [Session binding](session-binding.md). |
| `cookieName` | `__Host-Approov-Token` | The `__Host-` prefix makes the browser refuse sibling-host or insecure overwrites. Must be a valid cookie name. |
| `sameSite` | `Strict` | `Strict`, `Lax` or `None`, for every protected host. Use `None` for `file:///android_asset` or asset-loader pages, together with `CookieManager.setAcceptThirdPartyCookies(view, true)`. On WebViews before Chromium 80 the attribute is left out (their default is None; they reject the literal). |
| `bindingSuffixLength` | 20 | Characters of the session value in the `bind` claim. Never more than half the value, never fewer than 8. |
| `claims` | empty | Extra Custom JWT claims, for example an audience. `bind` is the publisher's. |
| `fallbackTokenLifetimeSeconds` | 300 | Used only when the JWT's `exp` cannot be read (an encrypted JWT). Must be positive and must not exceed the account's token lifetime. |
| `logger` | `null` | Receives a line for each failed attestation, for each renewal that failed while the current JWT was kept, and once if the store hides `HttpOnly` cookies from a cookie-bound publisher. |
| `statusListener` | `null` | Called on the main thread after each attestation that leaves no valid JWT, and with `ACTIVE` when one is in the cookie again. See [When attestation fails](how-it-works.md#when-attestation-fails). |
| `context` | `null` | Optional. Below API 26 the WebView version can only be read from its default User-Agent, which needs a Context. Without one, the WebView is assumed modern, and `sameSite = "None"` on a WebView between Chromium 51 and 79 is then rejected by it. |

## Calls

| When | Call |
| --- | --- |
| In your `WebViewClient.shouldInterceptRequest` | `return publisher.shouldInterceptRequest(request);` **Required.** |
| Before the first page load, optional | `publisher.warmUp()` fetches the first JWT in the background. |
| Logout or account switch | `publisher.clear()`. With session binding it is not needed. |

There are no calls for pause, resume, or creating and destroying WebViews.

## Things to know

- **If the app clears the cookie store** (`CookieManager.removeAllCookies()`, for example at logout), the JWT cookie goes with it. The next request to a protected host writes it again.
- **WebSocket handshakes and service-worker requests** do not pass through your `WebViewClient`. See [How it works](how-it-works.md#what-is-not-intercepted).
- **Custom JWT fetches are attestations.** The publisher fetches one at first use, when the binding changes, and shortly before the JWT expires. Nothing else triggers a fetch.
