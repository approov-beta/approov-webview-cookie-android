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

## When attestation fails

A Custom JWT is not like an Approov token here. When a device fails attestation, an Approov token fetch still returns a token, and only your backend can tell that it is invalid. A Custom JWT fetch returns `REJECTED` and no JWT. So:

- **Requests go out without the cookie.** Your backend answers them as it answers any request without a valid JWT, for example with `401`. The page cannot tell this from an expired session or a network problem.
- **Navigations still load.** A navigation to a protected host shows whatever your backend returns for a request without the cookie.
- **The device knows.** The result is visible on the device, not only on your server. Show a generic message. Keep the ARC and the rejection reasons out of the page.
- **The publisher keeps trying**, 2 s to 30 s apart, and writes the cookie again when an attestation passes. Requests in that wait attest nothing: they go out without the cookie and are not reported again.

Set `statusListener` in the `Config` to act on it. The publisher calls it on the main thread after each attestation that leaves no valid JWT, and with `ACTIVE` when a JWT is in the cookie again. A renewal that passes is not reported. Each failed attestation has its own ARC, so a device that keeps failing gets a call every 2 s to 30 s: make what you do with `REJECTED` safe to repeat.

| `getKind()` | Meaning |
| --- | --- |
| `ACTIVE` | A valid JWT is in the cookie. |
| `UNAVAILABLE` | The Approov service cannot be reached and no valid JWT is left. `getSdkStatus()` says why: `NO_NETWORK`, `POOR_NETWORK`, `NO_APPROOV_SERVICE` or `MITM_DETECTED`. |
| `REJECTED` | Attestation failed (`getSdkStatus()` is `REJECTED`). `getArc()` and `getRejectionReasons()` are this attestation's, empty unless rejection reasons are enabled for the account. |
| `FAILED` | Anything else, usually in the integration. `getSdkStatus()` names the SDK status, such as `DISABLED` (Custom JWTs not enabled) or `BAD_PAYLOAD`. It is empty when the failure did not come from the SDK, such as a device clock far ahead. |

Show your own screen, or tell the page. `status.pageScript()` is JavaScript that sets `window.approovStatus` and fires an `approov:status` event. It carries only the status name. The publisher never runs it, so no script reaches your page unless you run it. Run it with each status, and again when a page finishes loading, so that a page loaded later knows too:

```java
ApproovCookiePublisher.Config config = new ApproovCookiePublisher.Config(Arrays.asList("api.example.com"));
config.statusListener = status -> {
    if (status.isRejected()) supportLog("Approov rejected: " + status.getArc() + " " + status.getRejectionReasons());
    lastStatus = status;
    webView.evaluateJavascript(status.pageScript(), null);
};
ApproovCookiePublisher publisher = ApproovWebViewCookie.publisher(config);

// In your WebViewClient
@Override public void onPageFinished(WebView view, String url) {
    if (lastStatus != null) view.evaluateJavascript(lastStatus.pageScript(), null);
}
```

In the page:

```js
const onApproovStatus = (status) => { if (status === 'rejected') showDeviceCheckFailed(); };
window.addEventListener('approov:status', (event) => onApproovStatus(event.detail.status));
if (window.approovStatus) onApproovStatus(window.approovStatus);
```

Call `warmUp()` before the first load: the listener then hears about a rejection while the page loads, and can load your own page instead.

On an emulator, attestation fails unless the app passes a development key (`ApproovWebViewCookie.initialize(context, config, devKey)`). The harness mode `mockRejected` runs this whole sequence: two rejected attestations, the page told, then active again.

## What is not intercepted

| Request | What to do |
| --- | --- |
| **WebSocket handshakes** | They carry whatever cookie is in the store. A WebSocket opened after the JWT expired, with no other request in between, has no cookie. Make a request to the host first. |
| **Service-worker requests** | They go through `ServiceWorkerController`'s client, not your `WebViewClient`. Pass them to `publisher.shouldInterceptRequest(request)` there as well (API 24 and later). Not yet covered by the harness. |

## Next

- Bind the JWT to the user's session: [Session binding](session-binding.md)
- Set up the backend: [Backend setup](backend-setup.md)
