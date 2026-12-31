# Approov WebView Cookie for Android

[![CI](https://github.com/approov-beta/approov-webview-cookie-android/actions/workflows/ci.yml/badge.svg)](https://github.com/approov-beta/approov-webview-cookie-android/actions/workflows/ci.yml)
![minSdk 21](https://img.shields.io/badge/minSdk-21-blue)
![Version 1.0.0](https://img.shields.io/badge/version-1.0.0-blue)
[![License: MIT](https://img.shields.io/badge/license-MIT-green)](LICENSE)

**Protect the API calls your Android `WebView` makes with [Approov](https://approov.io), without changing a single web page.**

The library keeps an Approov [Custom JWT](https://docs.approov.io/backend-integration/custom-jwts/) in the WebView's cookie store as an `HttpOnly` cookie. The WebView sends it with every request to your protected hosts, like any other cookie. Your backend checks it and rejects requests that do not come from your genuine app.

> iOS version: [approov-webview-cookie-ios](https://github.com/approov-beta/approov-webview-cookie-ios)

## How it works

```mermaid
flowchart LR
    subgraph Device["📱 Your app"]
        Web["WebView page<br/>(unchanged)"] -- "request" --> Hook["your WebViewClient<br/>shouldInterceptRequest"]
        Hook -- "prepare" --> Pub["Cookie publisher<br/>(this library)"]
        Pub -- "Custom JWT<br/>when needed" --> SDK["Approov SDK"]
        Pub -- "writes HttpOnly cookie" --> Jar[("WebView<br/>cookie store")]
    end
    Jar -- "request + cookie" --> Edge{"Backend or edge<br/>checks the JWT"}
    Edge -- "valid ✅" --> API["Your API"]
    Edge -. "missing or invalid ❌" .-> Block["Rejected"]
```

- **No page changes.** Requests leave exactly as the page built them. No JavaScript is injected.
- **Fresh on every request.** The WebView calls `shouldInterceptRequest` before each request. The library makes sure the cookie holds a valid JWT, then lets the WebView send the request with it.
- **Not readable by page script.** The cookie is `HttpOnly`.

More detail: [How it works](docs/how-it-works.md).

## Which mode do I need?

| Mode | The JWT works | Use it when | Backend check |
| --- | --- | --- | --- |
| **Unbound** | for any request from your genuine app | you want app attestation only | API Shield, or your middleware |
| **Cookie binding** | only with the user's session cookie | the session is in a cookie | + one WAF rule |
| **Header binding** | only with the user's `Authorization` header (or another header) | the session is in a request header | + one WAF rule |

> [!NOTE]
> **What a cookie does not protect against.** The cookie is a bearer credential, like a token in a header. Anything that can read the traffic, such as a TLS-inspecting proxy or a device with a user-installed CA, can copy it and use it until it expires (the account's token lifetime). Binding makes a copied JWT useless with another user's session. It does not stop someone who copied the session too. See the [Security model](docs/security.md).

Binding is explained in [Session binding](docs/session-binding.md).

## Quick start

### 1. Install

The library is **not yet published** to the Approov Maven repository, `https://maven.approov.io`. Until it is, include the `webview-cookie` module in your project:

```groovy
// settings.gradle
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        // the Approov SDK is here, not on Maven Central
        maven {
            url = uri("https://maven.approov.io")
            content { includeGroup("io.approov") }
        }
    }
}
include ':webview-cookie'
project(':webview-cookie').projectDir = file('<path-to-this-repo>/webview-cookie')

// app/build.gradle
implementation project(':webview-cookie')
```

<details>
<summary>Using the AAR from a release instead</summary>

Download `webview-cookie-release.aar` from the [GitHub release](https://github.com/approov-beta/approov-webview-cookie-android/releases) and add it together with its dependencies. The Approov SDK is in the Approov Maven repository, so add that repository as shown above:

```groovy
implementation files("libs/webview-cookie-release.aar")
implementation "io.approov:approov-android-sdk:3.5.3"
implementation "com.squareup.okhttp3:okhttp:4.12.0"
```

Once published, it will be `implementation 'io.approov:webview-cookie:1.0.0'`.

</details>

> [!NOTE]
> The Approov SDK's manifest sets `android:label="@string/app_name"`. If your app's label is anything else, the manifest merge fails. Add `xmlns:tools="http://schemas.android.com/tools"` to `<manifest>` and `tools:replace="android:label"` to your `<application>` element.

Requires minSdk 21 (23 with the Approov SDK). Building this repository needs JDK 17 to 21.

### 2. Create a publisher

```java
// Once at app start (skip if an Approov service layer for OkHttp, Retrofit, ... already does this)
ApproovWebViewCookie.initialize(context, "<your-config-string>", BuildConfig.DEBUG ? devKey : null);

ApproovCookiePublisher publisher = ApproovWebViewCookie.publisher(
        context,
        Arrays.asList("api.example.com", "booking.example.com"),   // hostnames that get the cookie (or host:port)
        null);                                                     // or SessionBinding.cookie("sess"), SessionBinding.header("Authorization")
```

The hosts are plain hostname strings, not URLs. Every request to one of them gets the cookie.

### 3. Override `shouldInterceptRequest` in your `WebViewClient`

The WebView calls `WebViewClient.shouldInterceptRequest` before every request it makes. Override it and pass the request to the publisher. The publisher prepares the cookie and returns `null`, so the WebView then sends the request itself.

```java
webView.setWebViewClient(new WebViewClient() {
    @Override
    public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
        return publisher.shouldInterceptRequest(request);   // always null
    }
});
publisher.warmUp();          // optional: fetch the first JWT while the page starts loading
webView.loadUrl(pageUrl);
```

**This override is required.** Without it the cookie is never written.

### 4. Log out

```java
publisher.clear();           // deletes the JWT and its cookies
```

With session binding you do not need this: the publisher follows the session. There is nothing to call on pause, resume or when a WebView is destroyed.

### 5. When attestation fails

A device that fails attestation gets no Custom JWT, so its requests go out without the cookie and your backend rejects them. To show your own page instead of your backend's error, set `config.statusListener`. See [When attestation fails](docs/how-it-works.md#when-attestation-fails).

### 6. Set up your backend

1. Enable Custom JWTs on your Approov account and give them a key set of their own.
2. Make your backend (or Cloudflare API Shield) read the JWT from the `__Host-Approov-Token` cookie and reject requests without a valid one.
3. For binding, add the WAF rule for your mode.

Step by step: [Backend setup](docs/backend-setup.md).

### 7. Check it works

Load a page that calls your API. The request should carry the `__Host-Approov-Token` cookie and your backend should accept it. If it does not, see [Troubleshooting](docs/troubleshooting.md).

## Documentation

| Guide | What you will find |
| --- | --- |
| [How it works](docs/how-it-works.md) | What happens on each request, renewal and failures |
| [Session binding](docs/session-binding.md) | Binding the JWT to a session cookie or a request header |
| [Backend setup](docs/backend-setup.md) | Approov account, API Shield, the WAF rules, or your own middleware |
| [Configuration](docs/configuration.md) | Every option, with defaults |
| [Security model](docs/security.md) | What each mode protects against, and what it does not |
| [Compatibility](docs/compatibility.md) | Supported Android, WebView and SDK versions |
| [Troubleshooting](docs/troubleshooting.md) | Common problems and how to fix them |
| [Migrating from the bridge](docs/migration.md) | Moving from `approov-service-android-webview` |
| [Testing](Testing/README.md) | Unit tests and the WebView test harness |
| [Test evidence](docs/evidence.md) | What has been verified, on which versions |

## Repository layout

```text
webview-cookie/   the library module (unit tests in src/test, as Gradle expects)
cloudflare/       the WAF rules for cookie and header binding
docs/             guides
Testing/          the harness app, test backend, WAF check and results
```

## Status

Version **1.0.0**. See the [changelog](CHANGELOG.md). What has not been verified yet, such as runs on physical devices, is listed in [Test evidence](docs/evidence.md#not-yet-verified). Report problems as [GitHub issues](https://github.com/approov-beta/approov-webview-cookie-android/issues).

## Contributing and security

See [CONTRIBUTING.md](CONTRIBUTING.md). Please report vulnerabilities privately as described in [SECURITY.md](SECURITY.md).

## License

MIT, see [LICENSE](LICENSE).
