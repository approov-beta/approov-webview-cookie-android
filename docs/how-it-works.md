# How it works

[← Back to README](../README.md)

## The cookie

The publisher writes the same Custom JWT to every protected host:

```http
Set-Cookie: __Host-Approov-Token=<Custom JWT>; Secure; HttpOnly; Path=/; SameSite=Strict; Max-Age=<seconds until the JWT expires>
```

| Attribute | Why |
| --- | --- |
| `__Host-` prefix | The browser refuses overwrites from sibling hosts or insecure pages, and fixes `Path=/`. |
| `Secure` | Sent over HTTPS only. |
| `HttpOnly` | Page JavaScript cannot read the JWT. |
| `SameSite=Strict` | Never sent from cross-site contexts. |
| `Max-Age` | Ends when the JWT expires, so an expired JWT is never sent. |

The WebView owns every request and response. The library only makes sure the right cookie is in the store before the WebView sends a request to a protected host.

## A request, step by step

The WebView calls `WebViewClient.shouldInterceptRequest` before every request: documents, `fetch` and XHR, images, scripts, frames, forms and beacons. Your override passes the request to the publisher.

```mermaid
sequenceDiagram
    autonumber
    participant Page as Web page
    participant WV as WebView
    participant Pub as Cookie publisher
    participant SDK as Approov SDK
    participant Jar as CookieManager
    participant API as Protected API

    Page->>WV: fetch("https://api.example.com/x")
    WV->>Pub: shouldInterceptRequest(request)
    alt no JWT, JWT near expiry, or the session changed
        Pub->>SDK: fetch a Custom JWT (an attestation)
        SDK-->>Pub: Custom JWT
        Pub->>Jar: setCookie(__Host-Approov-Token) for every protected host
    else cookie missing from the store
        Pub->>Jar: setCookie for this host
    end
    Pub-->>WV: null (let the WebView load it)
    WV->>API: request (cookie added by the WebView)
    API-->>Page: response
```

A cookie written inside `shouldInterceptRequest` goes out with that same request. The harness checks this on every run ([Test evidence](evidence.md)).

## What the publisher does for each request

1. Skips requests to other hosts, and CORS preflights (they carry no cookie).
2. Works out the binding: none, a suffix of the session cookie, or a suffix of the request header. See [Session binding](session-binding.md).
3. Fetches a new Custom JWT when there is none, when the binding changed, or when less than a quarter of the JWT's lifetime is left (at least 2 s, at most 30 s). The request waits for it, as a native API call waits for its Approov token.
4. Writes the cookie to every protected host after a fetch, or to this request's host when its cookie is missing (the app may have cleared the store).

Preparations run one at a time. When a burst of requests arrives together, the first one fetches and the others find the JWT ready.

There is one JWT for all protected hosts. The SDK does not cache Custom JWTs, and every fetch is an attestation, so the publisher keeps the JWT for its lifetime.

## The JWT's lifetime

Approov Custom JWTs carry `iat` and `exp`. The publisher counts the lifetime, `exp - iat`, from the moment it asked for the JWT. A device clock that is minutes ahead of or behind the issuer therefore does not shorten or stretch the cookie. Without `iat`, `exp` is compared with the device clock.

## When a fetch fails

| Failure | What happens |
| --- | --- |
| No network, poor network, Approov service unreachable, or MITM detected | A JWT that is still valid for more than a second is kept. |
| Rejected attestation, any other failure, or a JWT that is already expiring when it arrives | The JWT and its cookies are deleted. |
| Repeated failures | No new fetch for the same binding for 2 s, then 4 s, doubling up to 30 s. Requests in that window go out without a JWT. A new session or header value is tried at once. |

Without that wait, a device that fails attestation would attest again for every request.

## What is not intercepted

| Request | What to do |
| --- | --- |
| **WebSocket handshakes** | They carry whatever cookie is in the store. A WebSocket opened after the JWT expired, with no other request in between, has no cookie. Make a request to the host first. |
| **Service-worker requests** | They go through `ServiceWorkerController`'s client, not your `WebViewClient`. Pass them to `publisher.shouldInterceptRequest(request)` there as well (API 24 and later). Not yet covered by the harness. |

## Next

- Bind the JWT to the user's session: [Session binding](session-binding.md)
- Set up the backend: [Backend setup](backend-setup.md)
