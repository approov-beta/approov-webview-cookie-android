# Session binding

[← Back to README](../README.md)

Without binding, a JWT copied from the cookie works for any request until it expires. With binding, it works only together with the user's session: the session cookie, or a request header such as `Authorization`.

| | How |
| --- | --- |
| **The JWT only works with one user's session** | A suffix of the session value goes in the JWT's `bind` claim. The backend accepts the JWT only with a session value that ends with it. |
| **The JWT only works in the WebView** | Custom JWTs are signed with a key set of their own, so the native API rejects them. See [Backend setup](backend-setup.md#1-approov-account). |
| **The native app keeps its own binding** | The `bind` claim is separate from `pay`, which native token binding uses. |
| **The session value stays private** | The suffix is never more than half the value, so the full session value is never sent to Approov. |

## Pick a binding source

```mermaid
flowchart LR
    Q{"Where does the API<br/>find the user's session?"}
    Q -- "Session cookie" --> C["<b>Cookie binding</b><br/>SessionBinding.cookie(&quot;sess&quot;)<br/>bind = suffix of the cookie value"]
    Q -- "Request header" --> H["<b>Header binding</b><br/>SessionBinding.header(&quot;Authorization&quot;)<br/>bind = suffix of the header value"]
    C --> W["Checked by:<br/>waf-binding-rule.txt"]
    H --> W2["Checked by:<br/>waf-binding-rule-header.txt"]
```

Both are set with the third argument of `ApproovWebViewCookie.publisher`. The rest of the [Quick start](../README.md#quick-start) stays the same.

## Cookie binding

```java
ApproovCookiePublisher publisher = ApproovWebViewCookie.publisher(
        context, Arrays.asList("api.example.com"), SessionBinding.cookie("sess"));
```

The publisher reads the session cookie from the WebView's cookie store (including `HttpOnly` cookies) and puts **the last 20 characters** of its value in the `bind` claim.

```mermaid
sequenceDiagram
    autonumber
    participant Page as Web page
    participant Pub as Cookie publisher
    participant Approov as Approov service
    participant API as Backend

    Page->>API: POST /login
    API-->>Page: Set-Cookie: sess=…a8f3e2c1d9b7…
    Page->>Pub: next request → shouldInterceptRequest
    Note over Pub: session cookie changed
    Pub->>Approov: Custom JWT with bind = last 20 characters of sess
    Approov-->>Pub: signed Custom JWT
    Pub->>Pub: cookie written before this request leaves
    Pub-->>API: GET /api/orders (sess + JWT cookie)
    API->>API: does sess end with bind? ✅
```

Every request reads the session cookie. When it appears, changes or goes away (login, refresh, logout), a new JWT is fetched and written before that request goes out. No call is needed at login or logout.

If the session cookie changes while the JWT is being fetched (a login response arriving at that moment), the publisher fetches again for the new value. After three changes in a row it gives up for that request and leaves no cookie, rather than a wrong one.

### Rules for your session cookie

| Rule | Why |
| --- | --- |
| Use session values of **32 characters or more** | The `bind` value is at most half the session value and at least 8 characters. A shorter, missing or duplicated cookie gives no binding, and the backend rejects the request. |
| Set it with **`Path=/`** and a domain that covers every protected host | There is one JWT for all hosts, so every protected host must see the same session cookie. |
| Keep the value **stable for the session** | Every change costs an attestation. |

> [!WARNING]
> WebViews that hide `HttpOnly` cookies from the app (some before Chromium 80, see [Compatibility](compatibility.md)) cannot show the publisher an `HttpOnly` session cookie. The JWT stays unbound there, the publisher logs that once, and a backend that enforces the binding rejects those requests.

## Header binding

Use this when the API finds the session in a request header, such as `Authorization: Bearer …`.

```java
ApproovCookiePublisher publisher = ApproovWebViewCookie.publisher(
        context, Arrays.asList("api.example.com"), SessionBinding.header("Authorization"));
```

The WebView hands `shouldInterceptRequest` the request's headers, including the ones page script set on `fetch` and XHR. The publisher reads the named header there and puts the last 20 characters of its value, including any `Bearer ` prefix, in the `bind` claim. No script runs in the page.

| Request | JWT it gets |
| --- | --- |
| With the header | A JWT bound to that value. The same value again reuses it. |
| Without the header (a navigation, an image, a call before login) | The current JWT, whatever it is bound to. Before the first header, an unbound one. |
| With a value that cannot be bound (shorter than 16 characters, or two values joined with a comma) | The current JWT. The WAF rule blocks the request: it refuses a value that is not exactly one scheme and one token, and a value the JWT is not bound to. |
| A CORS preflight | Skipped: it carries the header's name, not its value. |

The harness checked that `getRequestHeaders()` shows the page's `Authorization` header with its exact value on every WebView from 44 to 150, for `fetch` and XHR, GET and POST, same-origin and cross-origin, and synchronous XHR ([Test evidence](evidence.md)).

### Two values at once

There is one cookie per host. When requests with two different header values are in flight together, each switch costs a new attestation, and the cookie follows the latest value. A request already prepared keeps the JWT it was prepared with, because the WebView adds the cookie as soon as `shouldInterceptRequest` returns and the next switch must first wait for an attestation.

The harness measured this with 150 ms attestations ([Test evidence](evidence.md)):

| Scenario | Failed requests | JWT fetches |
| --- | --- | --- |
| Token rotation: 10 requests with the old value in flight, then 10 with the new one | 0 | 3 to 5 |
| 20 requests alternating between two values | 0 | 9 to 15 |

So a token refresh is safe, but a page that uses two credentials on the same hosts at the same time attests on almost every switch. Use one credential per WebView for the protected hosts.

## Renewal and failures

| Situation | Behaviour |
| --- | --- |
| JWT nearing expiry | The request that finds less than a quarter of its lifetime left (2 s to 30 s) fetches a new one with the same binding. |
| Temporary failure (no network, poor network, Approov service unreachable, MITM detected) | A JWT that is still valid for more than a second is kept. |
| Rejected attestation, any other failure, or a JWT already expiring on arrival | The JWT and its cookies are deleted. |
| Repeated failures | No new fetch for the same binding for 2 s, then 4 s, doubling up to 30 s. Requests in that window go out without a JWT. A new session or header value is tried at once. |

## Effect on native API calls

Every Custom JWT fetch is a full attestation. The SDK clears its cached Approov tokens first, and the same attestation brings new ones, so native calls through an Approov service layer go on without attesting again. If the fetch fails, the native tokens are gone too, and the next native call attests again. (Read from the SDK source and seen in a real-SDK run on iOS; not yet measured on Android.)

## Next

- [Backend setup](backend-setup.md) for the WAF rules
- [Security model](security.md) for what binding does and does not stop
