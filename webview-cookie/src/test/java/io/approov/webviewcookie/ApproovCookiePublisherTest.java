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

import static org.junit.Assert.*;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;

public class ApproovCookiePublisherTest {
    private static final String URL = "https://api.example.com/";
    private static final String SESSION_ONE = "session-one-padding-padding-0123456789abcdefghij";
    private static final String SESSION_TWO = "session-two-padding-padding-ABCDEFGHIJ0123456789";

    private static String b64(String s) { return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8)); }
    private static String jwt(long exp) { return b64("{\"alg\":\"HS256\"}") + "." + b64("{\"iss\":\"t\",\"exp\":" + exp + "}") + ".sig"; }
    private static String jwt(long exp, long iat) { return b64("{\"alg\":\"HS256\"}") + "." + b64("{\"iss\":\"t\",\"iat\":" + iat + ",\"exp\":" + exp + "}") + ".sig"; }

    /** In-memory cookie store keyed by URL. Optionally hides HttpOnly cookies from getCookie, like old WebViews. */
    private static final class FakeStore implements ApproovCookiePublisher.CookieStore {
        final java.util.Map<String, String> cookies = new java.util.HashMap<>();
        final java.util.Map<String, Long> maxAges = new java.util.HashMap<>();
        boolean hidesHttpOnly;
        Runnable afterNextWrite;   // runs once right after a write
        int writes;
        String session;            // value of the page's HttpOnly session cookie "sess", or null
        @Override public void setCookie(String url, String value) {
            String pair = value.split(";")[0];
            if (value.contains("Max-Age=0")) cookies.remove(url); else cookies.put(url, pair);
            java.util.regex.Matcher age = java.util.regex.Pattern.compile("Max-Age=(\\d+)").matcher(value);
            if (age.find()) maxAges.put(url, Long.parseLong(age.group(1)));
            writes++;
            if (afterNextWrite != null) { Runnable r = afterNextWrite; afterNextWrite = null; r.run(); }
        }
        @Override public String getCookie(String url) {
            if (hidesHttpOnly) return null;
            String own = cookies.get(url), other = session == null ? null : "theme=dark; sess=" + session;
            return own == null ? other : other == null ? own : other + "; " + own;
        }
        boolean holds(String token) { return holds(URL, token); }
        boolean holds(String url, String token) { return ("__Host-Approov-Token=" + token).equals(cookies.get(url)); }
    }

    /** A provider like the SDK's: no cache, a new JWT for every call, carrying the bind claim of the payload. */
    private static final class JwtProvider implements ApproovCookiePublisher.JwtProvider {
        final java.util.List<String> payloads = new java.util.ArrayList<>();
        long lifetimeMs = 300_000;
        long[] now;                // the publisher's clock, when the test controls it
        @Override public String fetch(String payload) {
            payloads.add(payload);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"bind\":\"([^\"]*)\"").matcher(payload);
            String bind = m.find() ? ",\"bind\":\"" + m.group(1) + "\"" : "";
            long base = now != null ? now[0] : System.currentTimeMillis();
            String iat = String.format(java.util.Locale.ROOT, "%.3f", base / 1000.0), exp = String.format(java.util.Locale.ROOT, "%.3f", (base + lifetimeMs) / 1000.0);
            return b64("{\"alg\":\"ES256\"}") + "." + b64("{\"iat\":" + iat + ",\"exp\":" + exp + ",\"n\":" + payloads.size() + bind + "}") + ".sig";
        }
    }

    private static ApproovCookiePublisher.Config config(boolean bound, String... hosts) {
        ApproovCookiePublisher.Config config = new ApproovCookiePublisher.Config(Arrays.asList(hosts.length == 0 ? new String[] {"api.example.com"} : hosts));
        if (bound) config.binding = SessionBinding.cookie("sess");
        return config;
    }

    private static ApproovCookiePublisher publisher(ApproovCookiePublisher.Config config, ApproovCookiePublisher.JwtProvider provider, FakeStore store) {
        return new ApproovCookiePublisher(config, provider, store, System::currentTimeMillis);
    }

    private static ApproovCookiePublisher publisher(ApproovCookiePublisher.Config config, ApproovCookiePublisher.JwtProvider provider, FakeStore store, long[] now) {
        return new ApproovCookiePublisher(config, provider, store, () -> now[0]);
    }

    private static ApproovCookiePublisher bound(FakeStore store, ApproovCookiePublisher.JwtProvider provider) {
        return publisher(config(true), provider, store);
    }

    private static String bindOf(FakeStore store) {
        String cookie = store.cookies.get(URL);
        if (cookie == null) return "no cookie";
        String claims = new String(ApproovCookiePublisher.base64UrlDecode(cookie.split("=", 2)[1].split("\\.")[1]), StandardCharsets.UTF_8);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"bind\":\"([^\"]*)\"").matcher(claims);
        return m.find() ? m.group(1) : null;
    }

    // ----- parsing and cookie format -----

    @Test public void lifetimeWithoutIatComesFromExpAndWithoutExpFromTheFallback() throws Exception {
        for (String token : new String[] {jwt(System.currentTimeMillis() / 1000 + 120), "a.b.c.d.e", b64("{}") + "." + b64("{\"sub\":1}") + ".sig"}) {
            FakeStore store = new FakeStore();
            ApproovCookiePublisher.Config config = config(false);
            config.fallbackTokenLifetimeSeconds = 120;
            publisher(config, payload -> token, store).prepare(URL);
            long maxAge = store.maxAges.get(URL);
            assertTrue(token + ": " + maxAge, maxAge >= 118 && maxAge <= 120);
        }
    }

    @Test public void theLifetimeRunsOnThePublishersClockNotTheWallClock() throws Exception {
        // The publisher's clock (elapsedRealtime in apps) starts far from the wall clock and never jumps.
        FakeStore store = new FakeStore();
        long[] now = {5_000};
        int[] calls = {0};
        ApproovCookiePublisher p = publisher(config(false), payload -> {
            calls[0]++;
            long issued = System.currentTimeMillis() / 1000 - 3600;     // the issuer an hour behind the device
            return jwt(issued + 60, issued);
        }, store, now);
        p.prepare(URL);
        assertEquals(Long.valueOf(60), store.maxAges.get(URL));
        now[0] += 44_000;                      // 16 s left: more than a quarter
        p.prepare(URL);
        assertEquals(1, calls[0]);
        now[0] += 2_000;                       // 14 s left
        p.prepare(URL);
        assertEquals(2, calls[0]);
    }

    @Test public void base64UrlDecodesWithoutPadding() {
        assertEquals("{\"exp\":1}", new String(ApproovCookiePublisher.base64UrlDecode(b64("{\"exp\":1}")), StandardCharsets.UTF_8));
        assertEquals("ab", new String(ApproovCookiePublisher.base64UrlDecode("YWI"), StandardCharsets.UTF_8));
    }

    @Test public void cookieHeaderAttributes() {
        assertEquals("__Host-Approov-Token=tok.en.x; Secure; HttpOnly; Path=/; SameSite=Strict; Max-Age=120",
                ApproovCookiePublisher.cookieHeader("__Host-Approov-Token", "tok.en.x", "Strict", 120, false));
        assertEquals("n=t; Secure; HttpOnly; Path=/; Max-Age=0", ApproovCookiePublisher.cookieHeader("n", "t", "None", 0, true));
        assertEquals("n=t; Secure; HttpOnly; Path=/; SameSite=None; Max-Age=7", ApproovCookiePublisher.cookieHeader("n", "t", "None", 7, false));
    }

    @Test public void maxAgeIsRoundedDownSoTheCookieNeverOutlivesTheJwt() throws Exception {
        FakeStore store = new FakeStore();
        long[] now = {1_000};
        ApproovCookiePublisher p = publisher(config(false), payload -> jwt(1_700_000_120, 1_700_000_000), store, now);
        p.prepare(URL);
        assertEquals(Long.valueOf(120), store.maxAges.get(URL));
        now[0] += 500;                         // the app clears the store; the rewrite has 119.5 s left
        store.cookies.clear();
        p.prepare(URL);
        assertEquals(Long.valueOf(119), store.maxAges.get(URL));
    }

    @Test public void chromeVersionIsReadFromUserAgent() {
        assertEquals(66, ApproovCookiePublisher.chromeMajorVersion("Mozilla/5.0 (Linux; Android 7.1.1; Nexus 5X Build/N4F26I; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/66.0.3359.158 Mobile Safari/537.36"));
        assertEquals(150, ApproovCookiePublisher.chromeMajorVersion("Mozilla/5.0 (Linux; Android 16; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/150.0.7871.124 Mobile Safari/537.36"));
        assertEquals(0, ApproovCookiePublisher.chromeMajorVersion("Mozilla/5.0 (Linux; Android 5.1; wv) AppleWebKit/537.36"));
        assertEquals(0, ApproovCookiePublisher.chromeMajorVersion(null));
    }

    @Test public void unknownWebViewVersionIsTreatedAsModern() {
        assertFalse("version unknown (API < 26 without a Context): keep SameSite=None", ApproovCookiePublisher.isLegacySameSite(0));
        assertTrue(ApproovCookiePublisher.isLegacySameSite(66));
        assertTrue(ApproovCookiePublisher.isLegacySameSite(79));
        assertFalse(ApproovCookiePublisher.isLegacySameSite(80));
        assertFalse(ApproovCookiePublisher.isLegacySameSite(150));
    }

    @Test public void customJwtPayloadIsJson() {
        assertEquals("{}", ApproovCookiePublisher.customJwtPayload(new java.util.HashMap<>(), null));
        java.util.Map<String, String> claims = new java.util.HashMap<>();
        claims.put("aud", "webview");
        claims.put("bind", "the publisher owns this claim");
        assertEquals("{\"aud\":\"webview\",\"bind\":\"x\\\"y\\\\z\"}", ApproovCookiePublisher.customJwtPayload(claims, "x\"y\\z"));
        assertEquals("{\"aud\":\"webview\"}", ApproovCookiePublisher.customJwtPayload(claims, null));
    }

    // ----- hosts and requests -----

    @Test public void configRejectsAnythingButHostsAndPorts() {
        assertThrows(IllegalArgumentException.class, () -> new ApproovCookiePublisher.Config(Collections.<String>emptyList()));
        assertThrows(IllegalArgumentException.class, () -> new ApproovCookiePublisher.Config(null));
        for (String bad : new String[] {"https://api.example.com", "api.example.com/", "api.example.com:", "api.example.com:x", "", null}) {
            assertThrows(bad, IllegalArgumentException.class, () -> new ApproovCookiePublisher.Config(Arrays.asList(bad)));
        }
        new ApproovCookiePublisher.Config(Arrays.asList("api.example.com", "localhost:18843"));
    }

    @Test public void configIsCheckedAndCopied() throws Exception {
        ApproovCookiePublisher.Config config = config(false);
        config.sameSite = "lax";
        FakeStore store = new FakeStore();
        JwtProvider provider = new JwtProvider();
        ApproovCookiePublisher p = publisher(config, provider, store);
        config.cookieName = "changed";         // later changes have no effect
        config.claims.put("aud", "changed");
        p.prepare(URL);
        assertTrue(store.cookies.get(URL).startsWith("__Host-Approov-Token="));
        assertEquals("{}", provider.payloads.get(0));

        for (String bad : new String[] {"Strictest", "", null}) {
            ApproovCookiePublisher.Config c = config(false);
            c.sameSite = bad;
            assertThrows(String.valueOf(bad), IllegalArgumentException.class, () -> publisher(c, provider, store));
        }
        for (String bad : new String[] {"bad name", "a;b", "", null}) {
            ApproovCookiePublisher.Config c = config(false);
            c.cookieName = bad;
            assertThrows(String.valueOf(bad), IllegalArgumentException.class, () -> publisher(c, provider, store));
        }
        ApproovCookiePublisher.Config c = config(false);
        c.claims.put("aud", null);
        assertThrows(IllegalArgumentException.class, () -> publisher(c, provider, store));
        ApproovCookiePublisher.Config d = config(false);
        d.fallbackTokenLifetimeSeconds = 0;
        assertThrows(IllegalArgumentException.class, () -> publisher(d, provider, store));
    }

    @Test public void protectedUrlMatching() {
        ApproovCookiePublisher p = publisher(config(false, "api.example.com", "api.example.com:8443", "Other.Example.com"), new JwtProvider(), new FakeStore());
        assertTrue(p.isProtected("https", "api.example.com", -1));
        assertTrue(p.isProtected("HTTPS", "API.example.com", 8443));
        assertTrue(p.isProtected("https", "other.example.com", 443));
        assertFalse(p.isProtected("http", "api.example.com", -1));
        assertFalse(p.isProtected("https", "evil.example.com", -1));
        assertFalse(p.isProtected("https", "notapi.example.com", 8443));
        assertFalse(p.isProtected("https", null, -1));
        assertTrue(p.isProtected("https://api.example.com:8443/a?b=c|d"));
        assertFalse("user info in the URL", p.isProtected("https://user@api.example.com/"));
        assertFalse(p.isProtected("/relative"));
        assertFalse(p.isProtected((String) null));
    }

    @Test public void interceptPreparesOnlyProtectedRequestsAndNeverThrows() {
        FakeStore store = new FakeStore();
        java.util.List<String> log = new java.util.ArrayList<>();
        int[] calls = {0};
        boolean[] fail = {false};
        ApproovCookiePublisher.Config config = config(false);
        config.logger = log::add;
        ApproovCookiePublisher p = publisher(config, payload -> {
            calls[0]++;
            if (fail[0]) throw new IllegalStateException("rejected");
            return jwt(System.currentTimeMillis() / 1000 + 300);
        }, store);
        assertNull(p.intercept("https://other.example.com/", "GET", null));
        assertNull(p.intercept("http://api.example.com/", "GET", null));
        assertNull(p.intercept(URL, "OPTIONS", header("Access-Control-Request-Method", "POST")));
        assertEquals("unprotected requests and preflights are not prepared", 0, calls[0]);
        assertNull(p.intercept(URL + "orders", "GET", null));
        assertEquals(1, calls[0]);
        assertTrue(store.cookies.containsKey(URL));
        p.clear();
        fail[0] = true;
        assertNull("a failed preparation is logged, not thrown", p.intercept(URL, "POST", null));
        assertTrue(log.stream().anyMatch(line -> line.contains("Preparation failed for api.example.com") && line.contains("rejected")));
    }

    @Test public void corsPreflightsAreRecognized() {
        assertTrue(ApproovCookiePublisher.isPreflight("OPTIONS", Collections.singletonMap("Access-Control-Request-Method", "POST")));
        assertTrue(ApproovCookiePublisher.isPreflight("options", Collections.singletonMap("access-control-request-method", "GET")));
        assertFalse("a plain OPTIONS request is prepared", ApproovCookiePublisher.isPreflight("OPTIONS", Collections.singletonMap("Accept", "*/*")));
        assertFalse(ApproovCookiePublisher.isPreflight("GET", Collections.singletonMap("Access-Control-Request-Method", "GET")));
        assertFalse(ApproovCookiePublisher.isPreflight("OPTIONS", null));
    }

    @Test public void originIsReadWithoutParsingThePathOrQuery() {
        // java.net.URI rejects characters a browser leaves unescaped, such as "|" in a query.
        for (String url : new String[] {"https://API.example.com:8443/search?q=a|b&f={x}", "https://API.example.com:8443",
                "https://API.example.com:8443#top|", "https://API.example.com:8443?x=^"}) {
            java.net.URI origin = ApproovCookiePublisher.originOf(url);
            assertEquals("https", origin.getScheme());
            assertEquals("API.example.com", origin.getHost());
            assertEquals(8443, origin.getPort());
        }
        assertEquals("user", ApproovCookiePublisher.originOf("https://user@api.example.com/a|b").getUserInfo());
        assertThrows(IllegalArgumentException.class, () -> ApproovCookiePublisher.originOf("/relative?x=1"));
        assertThrows(IllegalArgumentException.class, () -> ApproovCookiePublisher.originOf(null));
    }

    @Test public void requestWithUnescapedCharactersInItsQueryIsPrepared() throws Exception {
        FakeStore store = new FakeStore();
        JwtProvider provider = new JwtProvider();
        ApproovCookiePublisher publisher = bound(store, provider);
        store.session = SESSION_ONE;
        publisher.prepare("https://api.example.com/search?q=a|b&filter={x}");
        assertEquals(1, provider.payloads.size());
        assertEquals(SESSION_ONE.substring(SESSION_ONE.length() - 20), bindOf(store));
    }

    // ----- one JWT, on demand -----

    @Test public void oneJwtServesEveryHost() throws Exception {
        FakeStore store = new FakeStore();
        JwtProvider provider = new JwtProvider();
        ApproovCookiePublisher p = publisher(config(false, "api.example.com", "images.example.com:8443"), provider, store);
        p.prepare("https://images.example.com:8443/a.png");
        String token = store.cookies.get("https://images.example.com/").split("=", 2)[1];
        assertTrue("written to every host at once", store.holds(token));
        p.prepare(URL);
        p.prepare("https://images.example.com:8443/b.png");
        assertEquals("one attestation for all hosts", 1, provider.payloads.size());
    }

    @Test public void renewsAQuarterOfTheLifetimeBeforeExpiry() throws Exception {
        FakeStore store = new FakeStore();
        long[] now = {System.currentTimeMillis()};
        JwtProvider provider = new JwtProvider();
        provider.now = now;
        provider.lifetimeMs = 20_000;
        ApproovCookiePublisher p = publisher(config(false), provider, store, now);
        p.prepare(URL);
        now[0] += 14_000;                      // 6 s left: more than a quarter (5 s)
        p.prepare(URL);
        assertEquals(1, provider.payloads.size());
        String old = store.cookies.get(URL);
        now[0] += 1_500;                       // 4.5 s left
        p.prepare(URL);
        assertEquals(2, provider.payloads.size());
        assertNotEquals("the new JWT is in the cookie", old, store.cookies.get(URL));
        // A long lifetime renews at most 30 s before expiry, not a quarter of it.
        provider.lifetimeMs = 300_000;
        now[0] += 20_000;
        p.prepare(URL);
        assertEquals(3, provider.payloads.size());
        now[0] += 269_000;                     // 31 s left
        p.prepare(URL);
        assertEquals(3, provider.payloads.size());
        now[0] += 2_000;                       // 29 s left
        p.prepare(URL);
        assertEquals(4, provider.payloads.size());
    }

    @Test public void aBurstOfRequestsSharesOneAttestation() throws Exception {
        FakeStore store = new FakeStore();
        int[] calls = {0};
        ApproovCookiePublisher p = publisher(config(false, "api.example.com", "other.example.com"), payload -> {
            synchronized (this) { calls[0]++; }
            Thread.sleep(100);
            return jwt(System.currentTimeMillis() / 1000 + 300);
        }, store);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.List<Thread> threads = new java.util.ArrayList<>();
        java.util.List<Throwable> errors = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        for (int i = 0; i < 8; i++) {
            String url = i % 2 == 0 ? URL + "a" + i : "https://other.example.com/b" + i;
            Thread t = new Thread(() -> {
                try { start.await(); p.prepare(url); } catch (Throwable e) { errors.add(e); }
            });
            threads.add(t);
            t.start();
        }
        start.countDown();
        for (Thread t : threads) t.join(5000);
        assertTrue(errors.toString(), errors.isEmpty());
        assertEquals(1, calls[0]);
        assertEquals(store.cookies.get(URL), store.cookies.get("https://other.example.com/"));
    }

    @Test public void clearDiscardsAPreparationThatIsWaitingForTheLock() throws Exception {
        FakeStore store = new FakeStore();
        java.util.concurrent.CountDownLatch fetching = new java.util.concurrent.CountDownLatch(1), release = new java.util.concurrent.CountDownLatch(1);
        ApproovCookiePublisher p = publisher(config(false), payload -> {
            fetching.countDown();
            release.await();
            return jwt(System.currentTimeMillis() / 1000 + 300);
        }, store);
        Throwable[] first = {null}, second = {null};
        Thread a = new Thread(() -> { try { p.prepare(URL); } catch (Throwable e) { first[0] = e; } });
        a.start();
        fetching.await();
        Thread b = new Thread(() -> { try { p.prepare(URL); } catch (Throwable e) { second[0] = e; } });
        b.start();
        for (int i = 0; i < 500 && p.prepares.get() < 2; i++) Thread.sleep(2);   // b has started and waits for the lock
        assertEquals(2, p.prepares.get());
        p.clear();
        release.countDown();
        a.join(5000);
        b.join(5000);
        assertTrue(String.valueOf(first[0]), first[0] instanceof IllegalStateException);
        assertTrue(String.valueOf(second[0]), second[0] instanceof IllegalStateException);
        assertTrue("nothing from before clear() is published", store.cookies.isEmpty());
    }

    @Test public void externalWipeIsRepairedOnNextPrepare() throws Exception {
        FakeStore store = new FakeStore();
        JwtProvider provider = new JwtProvider();
        ApproovCookiePublisher p = publisher(config(false, "api.example.com", "other.example.com"), provider, store);
        p.prepare(URL);
        int writes = store.writes;
        p.prepare(URL);
        assertEquals("unchanged JWT already in the store: no write", writes, store.writes);
        store.cookies.clear();                 // the app called removeAllCookies(), for example at logout
        p.prepare(URL);
        assertTrue(store.cookies.containsKey(URL));
        assertEquals("only the requested host is rewritten", writes + 1, store.writes);
        assertEquals(1, provider.payloads.size());
    }

    @Test public void storeThatHidesHttpOnlyGetsTheCookieWrittenForEveryRequest() throws Exception {
        FakeStore store = new FakeStore();
        store.hidesHttpOnly = true;
        JwtProvider provider = new JwtProvider();
        ApproovCookiePublisher p = publisher(config(false), provider, store);
        p.prepare(URL);
        p.prepare(URL);
        p.prepare(URL);
        assertEquals(1, provider.payloads.size());
        assertEquals("the publisher cannot see the cookie, so it writes it again", 3, store.writes);
    }

    @Test public void warmUpPreparesEveryHost() throws Exception {
        FakeStore store = new FakeStore();
        JwtProvider provider = new JwtProvider();
        ApproovCookiePublisher p = publisher(config(false, "api.example.com:8443", "other.example.com"), provider, store);
        p.warmUp();
        for (int i = 0; i < 200 && provider.payloads.isEmpty(); i++) Thread.sleep(10);
        for (int i = 0; i < 200 && !store.cookies.containsKey("https://other.example.com/"); i++) Thread.sleep(10);
        assertEquals(1, provider.payloads.size());
        assertTrue(store.cookies.containsKey(URL));
        assertTrue(store.cookies.containsKey("https://other.example.com/"));
    }

    // ----- session binding -----

    @Test public void bindingSuffixNeverExceedsHalfTheValue() {
        assertEquals("0123456789abcdefghij", ApproovCookiePublisher.bindingSuffix(SESSION_ONE, 20));
        assertEquals("89abcdef", ApproovCookiePublisher.bindingSuffix("0123456789abcdef", 20));
        assertEquals("89abcdef", ApproovCookiePublisher.bindingSuffix("0123456789abcdef", 4));
        assertNull(ApproovCookiePublisher.bindingSuffix("abcdefgh", 20));
        assertNull(ApproovCookiePublisher.bindingSuffix("abc", 20));
        assertNull(ApproovCookiePublisher.bindingSuffix("a", 20));
        assertNull(ApproovCookiePublisher.bindingSuffix("", 20));
    }

    @Test public void sessionBindingReadsTheNamedCookieOnly() {
        assertEquals("rootROOT", ApproovCookiePublisher.sessionBinding("a=1; sess=rootrootrootROOT; b=2", "sess", 8));
        assertNull(ApproovCookiePublisher.sessionBinding("sess=12345678abcdefgh; sess=12345678ABCDEFGH", "sess", 8));
        assertEquals("abcdef==", ApproovCookiePublisher.sessionBinding("sess=xxxxxxxxabcdef==", "sess", 8));
        assertNull("a longer name that ends with the session name is another cookie", ApproovCookiePublisher.sessionBinding("xsess=rootrootrootROOT", "sess", 4));
        assertNull(ApproovCookiePublisher.sessionBinding("a=1", "sess", 4));
        assertNull(ApproovCookiePublisher.sessionBinding("sess=", "sess", 4));
        assertNull(ApproovCookiePublisher.sessionBinding(null, "sess", 4));
        assertThrows(IllegalArgumentException.class, () -> SessionBinding.cookie("bad;name"));
    }

    @Test public void customJwtIsCachedAndFollowsTheSessionCookie() throws Exception {
        FakeStore store = new FakeStore();
        JwtProvider provider = new JwtProvider();
        ApproovCookiePublisher p = bound(store, provider);

        // No session yet: one unbound Custom JWT, however many requests ask.
        p.prepare(URL); p.prepare(URL); p.prepare(URL);
        assertEquals(Arrays.asList("{}"), provider.payloads);
        assertNull(bindOf(store));

        // Login: the token for the new session is in the store when prepare() returns.
        store.session = SESSION_ONE;
        p.prepare(URL);
        assertEquals("0123456789abcdefghij", bindOf(store));
        assertEquals(2, provider.payloads.size());
        p.prepare(URL);
        assertEquals("an unchanged session must not cause another attestation", 2, provider.payloads.size());

        // Session change, then logout.
        store.session = SESSION_TWO;
        p.prepare(URL);
        assertEquals("ABCDEFGHIJ0123456789", bindOf(store));
        store.session = null;
        p.prepare(URL);
        assertNull(bindOf(store));
        assertEquals(4, provider.payloads.size());

        // clear() forgets the cached JWT and deletes the cookie.
        p.clear();
        assertTrue(store.cookies.isEmpty());
        p.prepare(URL);
        assertEquals(5, provider.payloads.size());
    }

    @Test public void cookieBindingServesEveryHostWithOneJwt() throws Exception {
        FakeStore store = new FakeStore();
        store.session = SESSION_ONE;           // the fake store shows the session cookie to every host
        JwtProvider provider = new JwtProvider();
        ApproovCookiePublisher.Config config = config(true, "api.example.com", "pay.example.com");
        ApproovCookiePublisher p = publisher(config, provider, store);
        p.prepare(URL);
        p.prepare("https://pay.example.com/checkout");
        assertEquals(1, provider.payloads.size());
        assertEquals(store.cookies.get(URL), store.cookies.get("https://pay.example.com/"));
        assertEquals("0123456789abcdefghij", bindOf(store));
    }

    @Test public void rotationDuringAttestationOrWritePublishesCurrentSession() throws Exception {
        FakeStore store = new FakeStore();
        JwtProvider signer = new JwtProvider();
        store.session = SESSION_ONE;
        ApproovCookiePublisher publisher = bound(store, payload -> {
            String token = signer.fetch(payload);
            if (signer.payloads.size() == 1) store.session = SESSION_TWO;
            return token;
        });
        publisher.prepare(URL);
        assertEquals(SESSION_TWO.substring(SESSION_TWO.length() - 20), bindOf(store));
        store.session = SESSION_ONE;
        store.afterNextWrite = () -> store.session = SESSION_TWO;
        publisher.prepare(URL);
        assertEquals(SESSION_TWO.substring(SESSION_TWO.length() - 20), bindOf(store));
    }

    @Test public void aSessionThatKeepsChangingLeavesNoCookie() {
        FakeStore store = new FakeStore();
        JwtProvider signer = new JwtProvider();
        String[] sessions = {SESSION_ONE, SESSION_TWO};
        ApproovCookiePublisher publisher = bound(store, payload -> {
            store.session = sessions[signer.payloads.size() % 2];
            return signer.fetch(payload);
        });
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> publisher.prepare(URL));
        assertTrue(error.getMessage().contains("Session changed"));
        assertEquals(3, signer.payloads.size());
        assertTrue(store.cookies.isEmpty());
    }

    @Test public void hiddenHttpOnlySessionCookieLeavesTheTokenUnbound() throws Exception {
        FakeStore store = new FakeStore();
        store.hidesHttpOnly = true;            // an old WebView: getCookie() reports no HttpOnly cookie
        store.session = SESSION_ONE;
        JwtProvider provider = new JwtProvider();
        java.util.List<String> log = new java.util.ArrayList<>();
        ApproovCookiePublisher.Config config = config(true);
        config.logger = log::add;
        ApproovCookiePublisher p = publisher(config, provider, store);
        p.prepare(URL); p.prepare(URL); p.prepare(URL);
        assertEquals(Arrays.asList("{}"), provider.payloads);
        assertNull(bindOf(store));
        assertEquals("the limitation is logged once", 1, log.stream().filter(line -> line.contains("hides HttpOnly cookies")).count());
    }

    // ----- header binding -----

    private static final String TOKEN_A = "Bearer eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiJ1c2VyLWEifQ.signature-of-user-a-0123456789";
    private static final String TOKEN_B = "Bearer eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiJ1c2VyLWIifQ.signature-of-user-b-ABCDEFGHIJ";

    private static java.util.Map<String, String> header(String name, String value) {
        java.util.Map<String, String> headers = new java.util.HashMap<>();
        headers.put("Accept", "*/*");
        headers.put(name, value);
        return headers;
    }

    @Test public void headerBindingFollowsTheRequestHeader() throws Exception {
        FakeStore store = new FakeStore();
        store.session = SESSION_ONE;            // a session cookie plays no part in header binding
        JwtProvider provider = new JwtProvider();
        ApproovCookiePublisher.Config config = config(false);
        config.binding = SessionBinding.header("Authorization");
        ApproovCookiePublisher p = publisher(config, provider, store);

        // Before any request carries the header: one unbound JWT.
        p.prepare(URL, null);
        p.prepare(URL, header("Accept-Language", "en"));
        assertEquals(Arrays.asList("{}"), provider.payloads);

        // The header binds. Requests without it keep that JWT; the same value in any case of the name reuses it.
        p.prepare(URL, header("Authorization", TOKEN_A));
        assertEquals(TOKEN_A.substring(TOKEN_A.length() - 20), bindOf(store));
        p.prepare(URL, null);
        p.prepare(URL, header("authorization", " " + TOKEN_A + "\t"));
        assertEquals(2, provider.payloads.size());
        assertEquals(TOKEN_A.substring(TOKEN_A.length() - 20), bindOf(store));

        // Another value rebinds. A value that cannot be bound (too short, or two values joined) keeps the current JWT.
        p.prepare(URL, header("Authorization", TOKEN_B));
        assertEquals(TOKEN_B.substring(TOKEN_B.length() - 20), bindOf(store));
        p.prepare(URL, header("Authorization", "Bearer x"));
        p.prepare(URL, header("Authorization", TOKEN_A + ", " + TOKEN_B));
        p.prepare(URL, header("Authorization", ""));
        assertEquals(3, provider.payloads.size());
        assertEquals(TOKEN_B.substring(TOKEN_B.length() - 20), bindOf(store));

        // clear() forgets the binding: the next request without the header gets an unbound JWT.
        p.clear();
        p.prepare(URL, null);
        assertNull(bindOf(store));
        assertEquals(4, provider.payloads.size());
    }

    @Test public void headerBindingReadsOnlyTheNamedHeader() {
        assertEquals("0123456789abcdefghij", ApproovCookiePublisher.headerBinding(header("X-Booking-Session", SESSION_ONE), "x-booking-session", 20));
        assertNull(ApproovCookiePublisher.headerBinding(header("X-Booking-Session2", SESSION_ONE), "x-booking-session", 20));
        assertNull(ApproovCookiePublisher.headerBinding(null, "authorization", 20));
        assertEquals("authorization", SessionBinding.header("Authorization").name);
        assertThrows(IllegalArgumentException.class, () -> SessionBinding.header("invalid:field"));
    }

    @Test public void headerBindingBacksOffPerValue() throws Exception {
        FakeStore store = new FakeStore();
        long[] now = {System.currentTimeMillis()};
        int[] calls = {0};
        ApproovCookiePublisher.Config config = config(false);
        config.binding = SessionBinding.header("Authorization");
        ApproovCookiePublisher p = publisher(config, payload -> {
            calls[0]++;
            throw new IllegalStateException("rejected");
        }, store, now);
        assertThrows(IllegalStateException.class, () -> p.prepare(URL, header("Authorization", TOKEN_A)));
        assertThrows(IllegalStateException.class, () -> p.prepare(URL, header("Authorization", TOKEN_A)));
        assertThrows("a request without the header waits too", IllegalStateException.class, () -> p.prepare(URL, null));
        assertEquals(1, calls[0]);
        assertThrows("another value is tried at once", IllegalStateException.class, () -> p.prepare(URL, header("Authorization", TOKEN_B)));
        assertEquals(2, calls[0]);
    }

    // ----- device clock and failures -----

    @Test public void customJwtLifetimeComesFromExpMinusIatWhateverTheDeviceClock() throws Exception {
        for (long skew : new long[] {-400, 400}) {                     // the issuer's clock behind and ahead of the device's
            FakeStore store = new FakeStore();
            int[] calls = {0};
            ApproovCookiePublisher p = publisher(config(false), payload -> {
                calls[0]++;
                long issued = System.currentTimeMillis() / 1000 + skew;
                return jwt(issued + 300, issued);
            }, store);
            p.prepare(URL);
            long maxAge = store.maxAges.get(URL);
            assertTrue("skew " + skew + ": " + maxAge, maxAge >= 297 && maxAge <= 300);
            p.prepare(URL);
            assertEquals("the JWT is kept for its real lifetime", 1, calls[0]);
        }
    }

    @Test public void networkTroubleIncludingMitmDetectedKeepsTheCurrentJwt() {
        for (com.criticalblue.approovsdk.Approov.TokenFetchStatus status : com.criticalblue.approovsdk.Approov.TokenFetchStatus.values()) {
            boolean temporary = ApproovWebViewCookie.customJwtFailure(status) instanceof java.io.IOException;
            boolean expected = status.name().equals("NO_NETWORK") || status.name().equals("POOR_NETWORK")
                    || status.name().equals("NO_APPROOV_SERVICE") || status.name().equals("MITM_DETECTED");
            assertEquals(status.name(), expected, temporary);
        }
    }

    @Test public void numericClaimsAreReadOrNull() {
        assertEquals(Double.valueOf(1700000300), ApproovCookiePublisher.numberClaim(jwt(1700000300, 1700000000), "exp"));
        assertEquals(Double.valueOf(1700000000), ApproovCookiePublisher.numberClaim(jwt(1700000300, 1700000000), "iat"));
        assertNull(ApproovCookiePublisher.numberClaim(jwt(1700000300), "iat"));
        assertNull(ApproovCookiePublisher.numberClaim("a.b.c.d.e", "exp"));
    }

    @Test public void jwtAlreadyExpiringOnArrivalIsAFailedFetchAndNotPublished() throws Exception {
        FakeStore store = new FakeStore();
        JwtProvider provider = new JwtProvider();
        provider.lifetimeMs = 500;             // a device clock far ahead of the issuer gives this
        long[] now = {System.currentTimeMillis()};
        provider.now = now;
        ApproovCookiePublisher p = publisher(config(true), provider, store, now);
        assertThrows(IllegalStateException.class, () -> p.prepare(URL));
        assertTrue(store.cookies.isEmpty());
        provider.lifetimeMs = 300_000;
        assertThrows(IllegalStateException.class, () -> p.prepare(URL));
        assertEquals("the provider is not asked again inside the retry delay", 1, provider.payloads.size());
        now[0] += 2000;
        p.prepare(URL);
        assertEquals(2, provider.payloads.size());
        assertFalse(store.cookies.isEmpty());
        p.prepare(URL);
        assertEquals(2, provider.payloads.size());
    }

    @Test public void afterAHardFailureTheProviderIsNotAskedInALoop() throws Exception {
        FakeStore store = new FakeStore();
        long[] now = {System.currentTimeMillis()};
        int[] calls = {0};
        boolean[] rejected = {true};
        ApproovCookiePublisher publisher = publisher(config(true), payload -> {
            calls[0]++;
            if (rejected[0]) throw new IllegalStateException("Approov Custom JWT fetch failed: REJECTED");
            return jwt(now[0] / 1000 + 300);
        }, store, now);
        store.session = SESSION_ONE;
        // A rejected device: every intercepted request prepares, and only the first one may cost an attestation.
        for (int i = 0; i < 20; i++) {
            IllegalStateException error = assertThrows(IllegalStateException.class, () -> publisher.prepare(URL));
            assertTrue(error.getMessage().contains("REJECTED"));
        }
        assertEquals(1, calls[0]);
        assertTrue(store.cookies.isEmpty());
        // 2 s later one more try, then the wait doubles: 4 s, 8 s, ... up to 30 s.
        now[0] += 2000;
        assertThrows(IllegalStateException.class, () -> publisher.prepare(URL));
        assertEquals(2, calls[0]);
        now[0] += 3900;
        assertThrows(IllegalStateException.class, () -> publisher.prepare(URL));
        assertEquals(2, calls[0]);
        now[0] += 100;
        assertThrows(IllegalStateException.class, () -> publisher.prepare(URL));
        assertEquals(3, calls[0]);
        assertEquals(30_000, ApproovCookiePublisher.retryDelay(16_000));
        assertEquals(30_000, ApproovCookiePublisher.retryDelay(30_000));
        // Another session is tried at once, and a success ends the wait for it.
        rejected[0] = false;
        store.session = SESSION_TWO;
        publisher.prepare(URL);
        assertEquals(4, calls[0]);
        assertFalse(store.cookies.isEmpty());
        publisher.prepare(URL);
        assertEquals(4, calls[0]);
    }

    @Test public void clearDuringAttestationDiscardsResult() {
        FakeStore store = new FakeStore();
        ApproovCookiePublisher[] publisher = new ApproovCookiePublisher[1];
        publisher[0] = bound(store, payload -> {
            publisher[0].clear();
            return jwt(System.currentTimeMillis() / 1000 + 60);
        });
        assertThrows(IllegalStateException.class, () -> publisher[0].prepare(URL));
        assertTrue(store.cookies.isEmpty());
    }

    @Test public void retryDelayIsScopedToBindingAndHardRejectionClearsCookie() throws Exception {
        FakeStore store = new FakeStore();
        int[] calls = {0};
        ApproovCookiePublisher publisher = bound(store, payload -> {
            calls[0]++;
            if (calls[0] == 1) throw new java.io.IOException("offline");
            if (calls[0] == 3) throw new IllegalStateException("rejected");
            return jwt(System.currentTimeMillis() / 1000 + 60);
        });
        store.session = SESSION_ONE;
        assertThrows(java.io.IOException.class, () -> publisher.prepare(URL));
        assertThrows(java.io.IOException.class, () -> publisher.prepare(URL));
        assertEquals(1, calls[0]);
        store.session = SESSION_TWO;
        publisher.prepare(URL);
        assertFalse(store.cookies.isEmpty());
        store.session = SESSION_ONE;
        assertThrows(IllegalStateException.class, () -> publisher.prepare(URL));
        assertTrue(store.cookies.isEmpty());
    }

    @Test public void transientRenewalKeepsOnlyALiveTokenForTheSameBinding() throws Exception {
        FakeStore store = new FakeStore();
        long start = System.currentTimeMillis() / 1000 * 1000;
        long[] now = {start};
        int[] calls = {0};
        String first = jwt(start / 1000 + 20);
        ApproovCookiePublisher publisher = publisher(config(true), payload -> {
            if (++calls[0] > 1) throw new java.io.IOException("offline");
            return first;
        }, store, now);
        store.session = SESSION_ONE;
        publisher.prepare(URL);
        now[0] += 16000;
        publisher.prepare(URL);
        publisher.prepare(URL);
        assertEquals(2, calls[0]);
        assertTrue(store.holds(first));
        store.session = SESSION_TWO;
        assertThrows(java.io.IOException.class, () -> publisher.prepare(URL));
        assertTrue(store.cookies.isEmpty());
        assertEquals(3, calls[0]);
    }

    // ----- status -----

    @Test public void aRejectedDeviceGetsACallPerAttestationNotPerRequestThenActive() throws Exception {
        FakeStore store = new FakeStore();
        long[] now = {System.currentTimeMillis()};
        Exception[] failure = {null};
        int[] calls = {0};
        java.util.List<ApproovCookieStatus> statuses = new java.util.ArrayList<>();
        java.util.List<String> log = new java.util.ArrayList<>();
        ApproovCookiePublisher.Config config = config(false);
        config.statusListener = statuses::add;
        config.logger = log::add;
        ApproovCookiePublisher p = publisher(config, payload -> {
            calls[0]++;
            if (failure[0] != null) throw failure[0];
            return jwt(now[0] / 1000 + 300, now[0] / 1000);
        }, store, now);
        p.statusExecutor = Runnable::run;
        for (int round = 0; round < 3; round++) {          // each round waits out the retry delay: a new attestation
            failure[0] = new AttestationRejectedException("ARC" + (round + 1), "root");   // a new ARC each time
            for (int i = 0; i < 5; i++) assertNull(p.intercept(URL, "GET", null));
            now[0] += 31_000;
            assertEquals(round + 1, calls[0]);
        }
        assertEquals("one call per attestation, not per request", 3, statuses.size());
        for (int i = 0; i < 3; i++) {
            assertTrue(statuses.get(i).isRejected());
            assertEquals("ARC" + (i + 1), statuses.get(i).getArc());
            assertEquals("REJECTED", statuses.get(i).getSdkStatus());
            assertEquals("root", statuses.get(i).getRejectionReasons());
        }
        assertEquals(3, log.stream().filter(line -> line.contains("attestation rejected")).count());
        assertTrue(store.cookies.isEmpty());

        failure[0] = null;
        assertNull(p.intercept(URL, "GET", null));        // passes
        assertNull(p.intercept(URL, "GET", null));
        now[0] += 280_000;                                  // due for renewal
        assertNull(p.intercept(URL, "GET", null));        // a renewal that passes is not reported
        assertEquals(4, statuses.size());
        assertEquals(ApproovCookieStatus.Kind.ACTIVE, statuses.get(3).getKind());
        assertEquals(5, calls[0]);
        assertTrue("the device that passes again gets the cookie", store.cookies.containsKey(URL));
    }

    @Test public void unavailableAndFailedAreReportedPerAttestationWithTheSdkStatus() throws Exception {
        long[] now = {System.currentTimeMillis()};
        Exception[] failure = {null};
        int[] calls = {0};
        java.util.List<ApproovCookieStatus> statuses = new java.util.ArrayList<>();
        ApproovCookiePublisher.Config config = config(false);
        config.statusListener = statuses::add;
        ApproovCookiePublisher p = publisher(config, payload -> { calls[0]++; throw failure[0]; }, new FakeStore(), now);
        p.statusExecutor = Runnable::run;
        for (com.criticalblue.approovsdk.Approov.TokenFetchStatus status : new com.criticalblue.approovsdk.Approov.TokenFetchStatus[] {
                com.criticalblue.approovsdk.Approov.TokenFetchStatus.NO_NETWORK, com.criticalblue.approovsdk.Approov.TokenFetchStatus.POOR_NETWORK}) {
            failure[0] = ApproovWebViewCookie.customJwtFailure(status);
            assertNull(p.intercept(URL, "GET", null));
            assertNull(p.intercept(URL, "GET", null));    // in the wait: no attestation, no call
            now[0] += 31_000;
        }
        failure[0] = ApproovWebViewCookie.customJwtFailure(com.criticalblue.approovsdk.Approov.TokenFetchStatus.DISABLED);
        assertNull(p.intercept(URL, "GET", null));
        assertEquals(statuses.toString(), 3, statuses.size());
        assertEquals(ApproovCookieStatus.Kind.UNAVAILABLE, statuses.get(0).getKind());
        assertEquals("NO_NETWORK", statuses.get(0).getSdkStatus());
        assertEquals("POOR_NETWORK", statuses.get(1).getSdkStatus());
        assertEquals(ApproovCookieStatus.Kind.FAILED, statuses.get(2).getKind());
        assertEquals("DISABLED", statuses.get(2).getSdkStatus());
        assertEquals(3, calls[0]);
    }

    @Test public void clearForgetsTheStatusSoTheNextRejectionIsReportedAgain() {
        long[] now = {System.currentTimeMillis()};
        java.util.List<ApproovCookieStatus> statuses = new java.util.ArrayList<>();
        ApproovCookiePublisher.Config config = config(false);
        config.statusListener = statuses::add;
        ApproovCookiePublisher p = publisher(config, payload -> { throw new AttestationRejectedException("", ""); }, new FakeStore(), now);
        p.statusExecutor = Runnable::run;
        assertNull(p.intercept(URL, "GET", null));
        p.clear();
        now[0] += 31_000;
        assertNull(p.intercept(URL, "GET", null));
        assertEquals(2, statuses.size());
        assertTrue(statuses.get(0).isRejected() && statuses.get(1).isRejected());
    }

    @Test public void aRejectedFetchCarriesTheSdksArcAndReasons() {
        Exception failure = ApproovWebViewCookie.customJwtFailure(com.criticalblue.approovsdk.Approov.TokenFetchStatus.REJECTED, "ARC1", "root,debugger");
        assertTrue(String.valueOf(failure), failure instanceof AttestationRejectedException);
        assertEquals("ARC1", ((AttestationRejectedException) failure).getArc());
        assertEquals("root,debugger", ((AttestationRejectedException) failure).getRejectionReasons());
        assertEquals(ApproovCookieStatus.Kind.REJECTED, ApproovCookiePublisher.status(failure).getKind());
    }
}
