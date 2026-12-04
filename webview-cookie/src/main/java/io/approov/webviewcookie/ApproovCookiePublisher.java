//
// MIT License
//
// Copyright (c) 2016-present, Approov Ltd.
//
// Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files
// (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge,
// publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so,
// subject to the following conditions:
//
// The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.
//
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
// MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR
// ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH
// THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.

package io.approov.webviewcookie;

import android.content.Context;
import android.net.Uri;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps an Approov Custom JWT in the WebView cookie store, so that the WebView sends it with every request to the
 * protected hosts. Create one with {@link ApproovWebViewCookie#publisher}.
 *
 * <p>Call {@link #shouldInterceptRequest} from your {@code WebViewClient}. Before each request to a protected host it
 * makes sure the cookie holds a JWT that is valid and bound to the current session, then returns null so that the
 * WebView sends the request itself. A cookie written there goes out with that same request.
 *
 * <p>There is one JWT for all protected hosts, written to each host as a host-only cookie. A new one is fetched when
 * there is none, when less than a quarter of its lifetime is left (at least 2 s, at most 30 s), and when the session
 * it is bound to changes. Every fetch is an attestation, and the request that needs it waits for it.
 */
public final class ApproovCookiePublisher {

    public interface Logger { void log(String line); }

    /** Receives the {@link ApproovCookieStatus} after each failed attestation, and ACTIVE again, on the main thread. */
    public interface StatusListener { void onStatus(ApproovCookieStatus status); }

    /** Returns a Custom JWT for a JSON payload. Every call is an attestation: the SDK does not cache Custom JWTs. */
    interface JwtProvider { String fetch(String payloadJson) throws Exception; }

    /** The two cookie-store calls the publisher makes: CookieManager in apps, a fake in unit tests. */
    interface CookieStore { void setCookie(String url, String value); String getCookie(String url); }

    interface Clock { long now(); }

    /** The claim that carries the session binding. */
    public static final String BINDING_CLAIM = "bind";

    /** The publisher's settings. The publisher copies and checks them when it is created; later changes have no effect. */
    public static final class Config {
        /** The hosts that get the cookie: {@code host} or {@code host:port}, HTTPS only. */
        public final List<String> protectedHosts;
        /** The session the JWT is bound to. Null: an unbound JWT. */
        public SessionBinding binding;
        public String cookieName = "__Host-Approov-Token";
        /** Strict, Lax or None, for every protected host. None is for pages that are not same-site with the API. */
        public String sameSite = "Strict";
        /** Used when the JWT's exp cannot be read (an encrypted JWT). */
        public long fallbackTokenLifetimeSeconds = 300;
        /** Characters of the session value put in the bind claim. Never more than half of the value. */
        public int bindingSuffixLength = 20;
        /** Extra claims for the JWT payload, for example an audience. The publisher owns the bind claim. */
        public Map<String, String> claims = new LinkedHashMap<>();
        /**
         * Receives a line for each failed attestation, for each renewal that failed while the current JWT was kept, and
         * once if the store hides HttpOnly cookies from a cookie-bound publisher. Requests in the wait after a failure
         * attest nothing and log nothing.
         */
        public Logger logger;
        /**
         * Called on the main thread after each attestation that leaves no valid JWT (with that attestation's SDK status,
         * ARC and rejection reasons), and with ACTIVE when a JWT is in the cookie again. Not called for requests in the
         * wait after a failure (2 s to 30 s): they attest nothing. A device that keeps failing gets a call per
         * attestation, so make what you do with REJECTED safe to repeat.
         */
        public StatusListener statusListener;
        /** Optional. Below API 26 the WebView version is read from its User-Agent, which needs a Context. */
        public Context context;

        private static final Pattern HOST = Pattern.compile("[A-Za-z0-9.-]+(:[0-9]{1,5})?");

        public Config(List<String> protectedHosts) {
            if (protectedHosts == null || protectedHosts.isEmpty()) throw new IllegalArgumentException("No protected hosts");
            for (String host : protectedHosts) {
                if (host == null || !HOST.matcher(host).matches()) throw new IllegalArgumentException("Not a host or host:port: " + host);
            }
            this.protectedHosts = new ArrayList<>(protectedHosts);
        }
    }

    private final List<String> protectedHosts;
    private final SessionBinding binding;            // null: unbound
    private final String cookieName;
    private final String sameSite;
    private final long fallbackLifetimeMs;
    private final int bindingSuffixLength;
    private final Map<String, String> claims;
    private final Logger logger;
    private final StatusListener statusListener;
    private final JwtProvider provider;
    private final CookieStore jar;
    private final Clock clock;
    private final List<String> cookieHosts;        // lower-case hostnames: cookies are not port-scoped
    private final boolean legacySameSite;          // Chromium 51 to 79 reject SameSite=None

    private final Object prepareLock = new Object();   // one preparation at a time; held across the attestation
    private final Object lock = new Object();          // guards current and generation; never held across a fetch
    private Jwt current;                               // the JWT in the cookies, or the failed fetch for a binding
    private int generation;                            // bumped by clear(): an older preparation must not publish
    private boolean hiddenSessionLogged;
    private String reportedStatus;                     // the key of the last status reported, see report()
    /** Runs the status listener: the main thread in apps (null), at once in unit tests. */
    java.util.concurrent.Executor statusExecutor;

    /** Counters for the unit tests and the harness (through HarnessPublishers). */
    final AtomicInteger prepares = new AtomicInteger(), providerCalls = new AtomicInteger(),
            cookieWrites = new AtomicInteger(), intercepts = new AtomicInteger();

    /** The JWT for one binding, and the state of fetching it. */
    private static final class Jwt {
        final String binding;              // the bind claim, or null for an unbound JWT
        String token;
        long expiry, renewAt;
        long retryAt, retryDelay;          // after a failed fetch: no new fetch for this binding before retryAt
        Exception failure;
        Jwt(String binding) { this.binding = binding; }
    }

    private static final Pattern COOKIE_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");

    /** @param clock milliseconds that never jump: SystemClock.elapsedRealtime in apps. */
    ApproovCookiePublisher(Config config, JwtProvider provider, CookieStore jar, Clock clock) {
        protectedHosts = Collections.unmodifiableList(new ArrayList<>(config.protectedHosts));
        binding = config.binding;
        if (config.cookieName == null || !COOKIE_NAME.matcher(config.cookieName).matches())
            throw new IllegalArgumentException("Invalid cookie name: " + config.cookieName);
        cookieName = config.cookieName;
        sameSite = sameSiteValue(config.sameSite);
        if (config.fallbackTokenLifetimeSeconds <= 0) throw new IllegalArgumentException("fallbackTokenLifetimeSeconds must be positive");
        fallbackLifetimeMs = config.fallbackTokenLifetimeSeconds * 1000;
        bindingSuffixLength = config.bindingSuffixLength;
        Map<String, String> copy = new TreeMap<>();
        if (config.claims != null) for (Map.Entry<String, String> claim : config.claims.entrySet()) {
            if (claim.getKey() == null || claim.getValue() == null) throw new IllegalArgumentException("A claim name or value is null");
            copy.put(claim.getKey(), claim.getValue());
        }
        claims = Collections.unmodifiableMap(copy);
        logger = config.logger;
        statusListener = config.statusListener;
        this.provider = provider;
        this.jar = jar;
        this.clock = clock;
        Set<String> hosts = new LinkedHashSet<>();
        for (String entry : protectedHosts) hosts.add(hostOf(entry));
        this.cookieHosts = new ArrayList<>(hosts);
        this.legacySameSite = isLegacySameSite(webViewMajorVersion(config.context));
    }

    /** Strict, Lax or None, in any case. */
    static String sameSiteValue(String value) {
        for (String allowed : new String[] {"Strict", "Lax", "None"}) if (allowed.equalsIgnoreCase(value)) return allowed;
        throw new IllegalArgumentException("sameSite must be Strict, Lax or None: " + value);
    }

    static CookieStore store(CookieManager cookieManager) {
        cookieManager.setAcceptCookie(true);
        return new CookieStore() {
            @Override public void setCookie(String url, String value) { cookieManager.setCookie(url, value); }
            @Override public String getCookie(String url) { return cookieManager.getCookie(url); }
        };
    }

    // ----- public API -----

    /**
     * Call from {@code WebViewClient.shouldInterceptRequest}. Prepares the cookie for a request to a protected host
     * and returns null, so the WebView sends the request itself. Runs on a WebView network thread: a wait here
     * delays only this request.
     */
    public WebResourceResponse shouldInterceptRequest(WebResourceRequest request) {
        Uri url = request.getUrl();
        return intercept(url == null ? null : url.toString(), request.getMethod(), request.getRequestHeaders());
    }

    /** shouldInterceptRequest without the Android types. Never throws: a failed preparation is logged. */
    WebResourceResponse intercept(String url, String method, Map<String, String> headers) {
        if (!isProtected(url) || isPreflight(method, headers)) return null;
        intercepts.incrementAndGet();
        try { prepare(url, headers); }
        catch (Exception logged) {}       // report() logs it once
        return null;
    }

    /** Optional: fetches the first JWT in the background, so that the first page request does not wait for it. */
    public void warmUp() {
        int gen = generation();
        new Thread(() -> {
            try { prepare(null, null, gen); }
            catch (Exception logged) {}   // report() logs it once
        }, "approov-cookie-warm-up").start();
    }

    /**
     * Forgets the JWT and deletes its cookies, for a logout or an account switch. A preparation that is running is
     * discarded. With session binding this is not needed: the publisher follows the session cookie.
     */
    public void clear() {
        synchronized (lock) {
            generation++;
            current = null;
            reportedStatus = null;
            deleteCookies();
        }
    }

    // ----- preparation -----

    void prepare(String url) throws Exception { prepare(url, null, generation()); }

    void prepare(String url, Map<String, String> headers) throws Exception { prepare(url, headers, generation()); }

    private int generation() { synchronized (lock) { return generation; } }

    private void prepare(String url, Map<String, String> headers, int gen) throws Exception {
        String context = url == null ? "Warm-up failed" : "Preparation failed for " + originOf(url).getHost();
        prepares.incrementAndGet();
        synchronized (prepareLock) {   // one preparation at a time, so the provider calls counted are this one's
            int calls = providerCalls.get();
            try { prepareOnce(url, headers, gen); }
            catch (Exception error) { report(error, context, providerCalls.get() != calls); throw error; }
            report(null, context, providerCalls.get() != calls);
        }
    }

    private void prepareOnce(String url, Map<String, String> headers, int gen) throws Exception {
        String target = url != null ? url : "https://" + protectedHosts.get(0) + "/";
        boolean headerBinding = binding != null && binding.header;
        synchronized (prepareLock) {
            // Cookie binding: the session cookie can change while the attestation runs, for example when a login
            // response arrives. A JWT bound to the old session would then be rejected, so fetch again for the new one.
            // After three changes in a row, give up and leave no cookie rather than a wrong one. A request header
            // cannot change, so with header binding the first pass always returns.
            for (int attempt = 0; attempt < 3; attempt++) {
                String requested = headerBinding ? headerBinding(headers) : binding(target);
                String binding;
                Jwt jwt;
                synchronized (lock) {
                    checkGeneration(gen);
                    // Header binding: a request without the header (a navigation, an image, a request before login)
                    // keeps the current JWT, whatever it is bound to. Only another header value changes the binding.
                    binding = headerBinding && requested == null && current != null ? current.binding : requested;
                    if (current == null || !Objects.equals(current.binding, binding)) current = new Jwt(binding);
                    jwt = current;
                }
                boolean fetched = refresh(jwt, gen);
                synchronized (lock) {
                    checkGeneration(gen);
                    if (!headerBinding && !Objects.equals(binding, binding(target))) continue;
                    if (fetched) writeCookies(jwt);
                    else if (!containsToken(jar.getCookie(rootOf(target)), jwt.token)) writeCookie(rootOf(target), jwt);
                    // The session cookie can also change while the cookie is written.
                    if (!headerBinding && !Objects.equals(binding, binding(target))) { deleteCookies(); continue; }
                    return;
                }
            }
            synchronized (lock) { checkGeneration(gen); deleteCookies(); }
            throw new NoStatusChange("Session changed during preparation");
        }
    }

    /**
     * Fetches a new JWT when there is none or it is due for renewal. Returns true when it fetched one.
     *
     * <p>After a failed fetch, the provider is not asked again for the same binding until the retry time (2 s, then
     * doubling up to 30 s). Otherwise a device that fails attestation would attest again for every request. A network
     * failure (IOException) keeps a JWT that is still valid; any other failure deletes it and its cookies.
     */
    private boolean refresh(Jwt jwt, int gen) throws Exception {
        long now = clock.now();
        if (jwt.token != null && now < jwt.renewAt) return false;
        if (now < jwt.retryAt) {
            if (jwt.token != null && jwt.expiry > now + 1000) return false;
            throw jwt.failure != null ? jwt.failure : new IOException("Custom JWT retry is delayed");
        }
        try {
            providerCalls.incrementAndGet();
            long started = clock.now();
            String token = provider.fetch(customJwtPayload(claims, jwt.binding));
            now = clock.now();
            long expiry = token == null || token.isEmpty() ? 0 : localExpiry(token, started);
            // Expired on arrival means the device clock is far ahead of the issuer. Fetching again gives the same.
            if (expiry <= now + 1000)
                throw new IllegalStateException("Custom JWT is missing or already expiring when it arrives: check the device clock");
            jwt.token = token;
            jwt.expiry = expiry;
            jwt.renewAt = expiry - Math.min(30_000, Math.max(2000, (expiry - now) / 4));
            jwt.retryAt = jwt.retryDelay = 0;
            jwt.failure = null;
            return true;
        } catch (Exception failure) {
            now = clock.now();
            jwt.retryDelay = retryDelay(jwt.retryDelay);
            jwt.retryAt = now + jwt.retryDelay;
            jwt.failure = failure;
            if (failure instanceof IOException && jwt.token != null && jwt.expiry > now + 1000) {
                log("Custom JWT renewal failed, keeping the current one: " + failure);
                return false;
            }
            jwt.token = null;
            jwt.expiry = jwt.renewAt = 0;
            synchronized (lock) { checkGeneration(gen); deleteCookies(); }
            throw failure;
        }
    }

    /**
     * When a JWT fetched at {@code started} expires, on the publisher's clock. A JWT is issued during the fetch, so with
     * an iat claim it ends no earlier than exp - iat after the fetch began, however far the device's wall clock is from
     * the issuer's. Without iat, exp is compared with the device's wall clock; without exp, the fallback lifetime applies.
     */
    private long localExpiry(String token, long started) {
        Double exp = numberClaim(token, "exp"), iat = numberClaim(token, "iat");
        if (exp != null && iat != null && iat < exp) return started + (long) ((exp - iat) * 1000);
        if (exp != null) return clock.now() + (long) (exp * 1000) - System.currentTimeMillis();
        return started + fallbackLifetimeMs;
    }

    /** A failed preparation that does not change the status: discarded by clear(), or the session kept changing. */
    private static final class NoStatusChange extends IllegalStateException {
        NoStatusChange(String message) { super(message); }
    }

    /** A network failure the SDK reported, with its status name (NO_NETWORK, ...). The publisher keeps a valid JWT. */
    static final class SdkNetworkFailure extends IOException {
        final String sdkStatus;
        SdkNetworkFailure(String sdkStatus) { super("Approov network failure: " + sdkStatus); this.sdkStatus = sdkStatus; }
    }

    /** Any other failure the SDK reported, with its status name (DISABLED, BAD_PAYLOAD, ...). */
    static final class SdkFetchFailure extends IllegalStateException {
        final String sdkStatus;
        SdkFetchFailure(String sdkStatus) { super("Approov Custom JWT fetch failed: " + sdkStatus); this.sdkStatus = sdkStatus; }
    }

    /**
     * Logs a failed attestation and calls the status listener with its result. A preparation that attested nothing (a
     * request in the wait after a failure) reports only a status that is new, so a device that fails attestation gets
     * one call and one log line per attestation, not per request. ACTIVE is reported when the last status was another.
     */
    private void report(Exception error, String context, boolean attested) {
        if (error instanceof NoStatusChange) { log(context + ": " + error); return; }
        ApproovCookieStatus status = status(error);
        String key = status.key();
        synchronized (lock) {
            boolean report = !key.equals(reportedStatus) || (attested && error != null);
            reportedStatus = key;
            if (!report) return;
        }
        if (error != null) log(context + ": " + error);
        if (statusListener == null) return;
        java.util.concurrent.Executor executor = statusExecutor != null ? statusExecutor
                : new android.os.Handler(android.os.Looper.getMainLooper())::post;
        executor.execute(() -> statusListener.onStatus(status));
    }

    /** The status after a preparation that succeeded (null) or failed. */
    static ApproovCookieStatus status(Exception error) {
        if (error == null) return new ApproovCookieStatus(ApproovCookieStatus.Kind.ACTIVE, "", "", "", "");
        if (error instanceof AttestationRejectedException) {
            AttestationRejectedException rejected = (AttestationRejectedException) error;
            return new ApproovCookieStatus(ApproovCookieStatus.Kind.REJECTED, "REJECTED", String.valueOf(error), rejected.getArc(), rejected.getRejectionReasons());
        }
        if (error instanceof SdkNetworkFailure)
            return new ApproovCookieStatus(ApproovCookieStatus.Kind.UNAVAILABLE, ((SdkNetworkFailure) error).sdkStatus, String.valueOf(error), "", "");
        if (error instanceof IOException) return new ApproovCookieStatus(ApproovCookieStatus.Kind.UNAVAILABLE, "", String.valueOf(error), "", "");
        if (error instanceof SdkFetchFailure)
            return new ApproovCookieStatus(ApproovCookieStatus.Kind.FAILED, ((SdkFetchFailure) error).sdkStatus, String.valueOf(error), "", "");
        return new ApproovCookieStatus(ApproovCookieStatus.Kind.FAILED, "", String.valueOf(error), "", "");
    }

    /** The wait after a failed fetch: 2 s, then doubling up to 30 s. */
    static long retryDelay(long previous) { return Math.min(30_000, Math.max(2000, previous * 2)); }

    private void checkGeneration(int gen) {
        if (generation != gen) throw new NoStatusChange("Publisher cleared");
    }

    /** Cookie binding: the bind claim for a request to {@code target}, a suffix of the session cookie, or null. */
    private String binding(String target) {
        return binding == null ? null : sessionBinding(jar.getCookie(rootOf(target)), binding.name, bindingSuffixLength);
    }

    /** Header binding: the bind claim for a request with these headers, or null when it has no usable header. */
    private String headerBinding(Map<String, String> headers) {
        return headerBinding(headers, binding.name, bindingSuffixLength);
    }

    // ----- cookies -----

    private void writeCookies(Jwt jwt) {
        for (String host : cookieHosts) writeCookie("https://" + host + "/", jwt);
    }

    private void writeCookie(String root, Jwt jwt) {
        // Rounded down: the cookie may end up to a second before the JWT, never after it.
        long maxAge = Math.max(0, (jwt.expiry - clock.now()) / 1000);
        jar.setCookie(root, cookieHeader(cookieName, jwt.token, sameSite, maxAge, legacySameSite));
        cookieWrites.incrementAndGet();
        // Old WebViews hide HttpOnly cookies from getCookie(). The session cookie is then unreadable too, so the JWT
        // stays unbound and a backend that enforces the binding rejects it.
        if (!hiddenSessionLogged && binding != null && !binding.header && jwt.binding == null
                && !containsToken(jar.getCookie(root), jwt.token)) {
            hiddenSessionLogged = true;
            log("cookie store hides HttpOnly cookies: the session cookie cannot be read, so the JWT is unbound");
        }
    }

    private void deleteCookies() {
        for (String host : cookieHosts) jar.setCookie("https://" + host + "/", cookieName + "=; Secure; HttpOnly; Path=/; Max-Age=0");
    }

    private boolean containsToken(String cookies, String token) {
        if (cookies == null || token == null) return false;
        for (String part : cookies.split(";")) if (part.trim().equals(cookieName + "=" + token)) return true;
        return false;
    }

    /** The cookie written to the store: host-only, Secure, HttpOnly, Path=/, and Max-Age in seconds. */
    static String cookieHeader(String name, String token, String sameSite, long maxAge, boolean legacySameSite) {
        String attribute = (legacySameSite && "None".equalsIgnoreCase(sameSite)) ? "" : "; SameSite=" + sameSite;
        return name + "=" + token + "; Secure; HttpOnly; Path=/" + attribute + "; Max-Age=" + maxAge;
    }

    // ----- requests and URLs -----

    boolean isProtected(String url) {
        try {
            java.net.URI origin = originOf(url);
            return origin.getUserInfo() == null && isProtected(origin.getScheme(), origin.getHost(), origin.getPort());
        } catch (IllegalArgumentException notAnAbsoluteUrl) { return false; }
    }

    /** @param port -1 when the URL has no explicit port */
    boolean isProtected(String scheme, String host, int port) {
        if (!"https".equalsIgnoreCase(scheme) || host == null) return false;
        host = host.toLowerCase(Locale.ROOT);
        if (port == -1) port = 443;
        for (String entry : protectedHosts) {
            String e = entry.toLowerCase(Locale.ROOT);
            int colon = e.indexOf(':');
            if (colon < 0) { if (e.equals(host)) return true; }
            else if (e.substring(0, colon).equals(host) && Integer.parseInt(e.substring(colon + 1)) == port) return true;
        }
        return false;
    }

    /** A CORS preflight. It carries no cookie, and the request that follows it is prepared. */
    static boolean isPreflight(String method, Map<String, String> headers) {
        if (!"OPTIONS".equalsIgnoreCase(method) || headers == null) return false;
        for (String name : headers.keySet()) if ("access-control-request-method".equalsIgnoreCase(name)) return true;
        return false;
    }

    private static String hostOf(String entry) {
        int colon = entry.indexOf(':');
        return (colon < 0 ? entry : entry.substring(0, colon)).toLowerCase(Locale.ROOT);
    }

    /** The root URL of the request's host, where the cookie is read and written. */
    private static String rootOf(String target) {
        return "https://" + originOf(target).getHost().toLowerCase(Locale.ROOT) + "/";
    }

    /**
     * Scheme, user info, host and port of a request URL, read without parsing its path or query. java.net.URI rejects
     * characters a browser leaves unescaped there, such as "|" in a query, and such a request must still be prepared.
     */
    static java.net.URI originOf(String url) {
        int scheme = url == null ? -1 : url.indexOf("://");
        if (scheme < 1) throw new IllegalArgumentException("Not an absolute URL");
        int end = url.length();
        for (int i = scheme + 3; i < end; i++) {
            char c = url.charAt(i);
            if (c == '/' || c == '?' || c == '#' || c == '\\') { end = i; break; }
        }
        return java.net.URI.create(url.substring(0, end));
    }

    // ----- session binding and the JWT payload -----

    /** The binding for a Cookie header: a suffix of the named cookie's value. Null for no, an empty or a repeated cookie. */
    static String sessionBinding(String cookieHeader, String name, int suffixLength) {
        if (cookieHeader == null) return null;
        String value = null;
        for (String part : cookieHeader.split(";")) {
            String pair = part.trim();
            int equals = pair.indexOf('=');
            if (equals > 0 && pair.substring(0, equals).equals(name)) {
                if (value != null) return null;
                value = pair.substring(equals + 1);
            }
        }
        return value == null ? null : bindingSuffix(value, suffixLength);
    }

    /**
     * The binding for request headers: a suffix of the named header's value, which includes any "Bearer " prefix.
     * Null when the header is missing, empty, or holds several values joined with commas.
     */
    static String headerBinding(Map<String, String> headers, String name, int suffixLength) {
        if (headers == null) return null;
        for (Map.Entry<String, String> header : headers.entrySet()) {
            if (header.getKey() == null || !header.getKey().equalsIgnoreCase(name) || header.getValue() == null) continue;
            String value = header.getValue().replaceAll("^[ \\t]+|[ \\t]+$", "");
            return value.isEmpty() || value.indexOf(',') >= 0 ? null : bindingSuffix(value, suffixLength);
        }
        return null;
    }

    /** The last {@code length} characters of a session value, but never more than half of it. Null for a value too short. */
    static String bindingSuffix(String value, int length) {
        int count = Math.min(Math.max(8, length), value.length() / 2);
        return count >= 8 ? value.substring(value.length() - count) : null;
    }

    /** The JSON payload of the Custom JWT: the configured claims in key order, and the binding claim when there is one. */
    static String customJwtPayload(Map<String, String> claims, String binding) {
        Map<String, String> payload = new TreeMap<>(claims == null ? Collections.<String, String>emptyMap() : claims);
        payload.remove(BINDING_CLAIM);
        if (binding != null) payload.put(BINDING_CLAIM, binding);
        StringBuilder json = new StringBuilder("{");
        for (Map.Entry<String, String> entry : payload.entrySet()) {
            if (json.length() > 1) json.append(',');
            json.append(jsonString(entry.getKey())).append(':').append(jsonString(entry.getValue()));
        }
        return json.append('}').toString();
    }

    private static String jsonString(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < 0x20 || c > 0x7e) out.append(String.format("\\u%04x", (int) c));
            else out.append(c);
        }
        return out.append('"').toString();
    }

    // ----- JWT parsing -----

    /** A numeric claim of a JWS payload (exp and iat are seconds), or null for an encrypted or unreadable JWT. */
    static Double numberClaim(String token, String name) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length != 3) return null;
            Matcher m = Pattern.compile("\"" + Pattern.quote(name) + "\"\\s*:\\s*([0-9]+(?:\\.[0-9]+)?)").matcher(new String(base64UrlDecode(parts[1]), "UTF-8"));
            return m.find() ? Double.valueOf(m.group(1)) : null;
        } catch (Exception unreadable) { return null; }
    }

    static byte[] base64UrlDecode(String input) {
        String s = input.replace('-', '+').replace('_', '/');
        while (s.length() % 4 != 0) s += "=";
        byte[] out = new byte[s.length() * 3 / 4]; int o = 0, buffer = 0, bits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '=') break;
            int v = c >= 'A' && c <= 'Z' ? c - 'A' : c >= 'a' && c <= 'z' ? c - 'a' + 26 : c >= '0' && c <= '9' ? c - '0' + 52 : c == '+' ? 62 : c == '/' ? 63 : -1;
            if (v < 0) throw new IllegalArgumentException("invalid base64url");
            buffer = (buffer << 6) | v; bits += 6;
            if (bits >= 8) { bits -= 8; out[o++] = (byte) ((buffer >> bits) & 0xff); }
        }
        return java.util.Arrays.copyOf(out, o);
    }

    // ----- WebView version -----

    /** Chromium 51 to 79 reject {@code SameSite=None}. An unknown version (0) is treated as modern. */
    static boolean isLegacySameSite(int chromiumMajor) { return chromiumMajor > 0 && chromiumMajor < 80; }

    /** Chromium major version of the installed WebView, or 0 when unknown. Below API 26 it needs a Context. */
    static int webViewMajorVersion(Context context) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                android.content.pm.PackageInfo info = WebView.getCurrentWebViewPackage();
                if (info != null && info.versionName != null) return Integer.parseInt(info.versionName.split("\\.")[0]);
            }
            if (context != null) return chromeMajorVersion(WebSettings.getDefaultUserAgent(context));
        } catch (Exception ignored) {}
        return 0;
    }

    private static final Pattern CHROME = Pattern.compile("Chrome/(\\d+)");

    /** The Chromium major version in a WebView User-Agent, or 0. */
    static int chromeMajorVersion(String userAgent) {
        Matcher m = CHROME.matcher(userAgent == null ? "" : userAgent);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    private void log(String line) { if (logger != null) logger.log(line); }
}
