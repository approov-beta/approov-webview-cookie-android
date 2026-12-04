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

package io.approov.webviewcookie.harness;

import android.app.Activity;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.webkit.*;
import android.net.http.SslError;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import io.approov.webviewcookie.ApproovCookiePublisher;
import io.approov.webviewcookie.ApproovWebViewCookie;
import io.approov.webviewcookie.HarnessPublishers;
import io.approov.webviewcookie.SessionBinding;

public class MainActivity extends Activity {
    private static final String API = "https://localhost:18843";
    private static final String ASSET_ORIGIN = "https://appassets.androidplatform.net";
    private final Handler main = new Handler(Looper.getMainLooper());
    private WebView view, second;
    private ApproovCookiePublisher publisher;
    private String mode; private long lifetime; private long loop;
    private boolean finished;
    private final java.util.List<io.approov.webviewcookie.ApproovCookieStatus> statuses = new java.util.ArrayList<>();
    private boolean bound;      // Custom JWT bound to the session cookie "sess"
    private boolean header;     // Custom JWT bound to the Authorization header
    /** The device ID in mock tokens, in Approov's format (base64 of 16 bytes). */
    private static final String MOCK_DEVICE_ID = "YW5kcm9pZC1tb2NrLWRldg==";
    private final List<String> log = new ArrayList<>();
    private final List<String> approovStatuses = new ArrayList<>();
    private int mockIssued;
    private String secondCase;
    /** mockProbe: what getRequestHeaders() showed for each probe request, keyed by case and method. */
    private final java.util.Map<String, JSONObject> probeSeen = new java.util.concurrent.ConcurrentHashMap<>();

    /** Mimics the SDK's Custom JWT contract: no cache, so every fetch costs an attestation and returns a new JWT with
     *  the claims of the payload it was given. */
    private final class MockJwtProvider implements HarnessPublishers.Provider {
        @Override public String fetch(String payloadJson) throws Exception {
            Thread.sleep(150);
            JSONObject claims = new JSONObject(payloadJson);
            long iat = System.currentTimeMillis() / 1000;
            claims.put("iss", "approov-webview-mock").put("iat", iat).put("exp", iat + lifetime).put("did", MOCK_DEVICE_ID);
            String header = b64("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes("UTF-8"));
            String payload = b64(claims.toString().getBytes("UTF-8"));
            Mac mac = Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec("approov-webview-cookie-mock-secret".getBytes("UTF-8"), "HmacSHA256"));
            synchronized (MainActivity.this) { mockIssued++; }
            return header + "." + payload + "." + b64(mac.doFinal((header + "." + payload).getBytes("UTF-8")));
        }
        private String b64(byte[] data) { return Base64.encodeToString(data, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP); }
    }

    /** Custom JWTs from the real SDK, with the fetch statuses recorded for the result file. */
    private final class RealJwtProvider implements HarnessPublishers.Provider {
        private final HarnessPublishers.Provider sdk = HarnessPublishers.sdk();
        RealJwtProvider(String config, String devKey) { ApproovWebViewCookie.initialize(MainActivity.this, config, devKey); }
        @Override public String fetch(String payloadJson) throws Exception {
            try { String token = sdk.fetch(payloadJson); synchronized (approovStatuses) { approovStatuses.add("custom-jwt success"); } return token; }
            catch (Exception e) { synchronized (approovStatuses) { approovStatuses.add("custom-jwt " + e); } throw e; }
        }
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        mode = getIntent().getStringExtra("mode"); if (mode == null) mode = "mock";
        lifetime = getIntent().getLongExtra("lifetime", 20); loop = getIntent().getLongExtra("loop", 45);
        boolean real = mode.startsWith("real");
        bound = mode.contains("Bound");
        header = mode.contains("Header");
        String approovConfig = getIntent().getStringExtra("approovConfig");
        HarnessPublishers.Provider provider;
        if (!real) provider = new MockJwtProvider();
        else if (approovConfig == null) provider = payload -> { throw new IllegalStateException("real mode needs the approovConfig extra"); };
        else provider = new RealJwtProvider(approovConfig, getIntent().getStringExtra("approovDevKey"));
        if (mode.equals("mockRejected")) {
            // A device whose first two attestations fail and the third passes (after retry waits of 2 s and 4 s). Counting
            // fetches, not time, keeps the page's first request inside the rejection however long the page takes to load.
            final HarnessPublishers.Provider passing = provider;
            final java.util.concurrent.atomic.AtomicInteger fetches = new java.util.concurrent.atomic.AtomicInteger();
            provider = payload -> {
                if (fetches.incrementAndGet() <= 2) throw new io.approov.webviewcookie.AttestationRejectedException("harness-arc", "harness");
                return passing.fetch(payload);
            };
        }
        ApproovCookiePublisher.Config config = new ApproovCookiePublisher.Config(Arrays.asList("localhost"));
        if (bound) config.binding = SessionBinding.cookie("sess");
        if (header) config.binding = SessionBinding.header("Authorization");
        config.sameSite = (mode.contains("File") || mode.contains("Asset")) ? "None" : "Strict";
        final long started = android.os.SystemClock.elapsedRealtime();
        config.logger = line -> {
            String stamped = String.format(java.util.Locale.ROOT, "%7.3f ", (android.os.SystemClock.elapsedRealtime() - started) / 1000.0) + line;
            synchronized (log) { log.add(stamped); }
            Log.i("CookieHarness", stamped);
        };
        // As docs/how-it-works.md shows: tell the page each status, and each page that finishes loading the last one.
        config.statusListener = status -> {
            synchronized (statuses) { statuses.add(status); }
            if (view != null) view.evaluateJavascript(status.pageScript(), null);
        };
        publisher = HarnessPublishers.create(config, provider);

        view = new WebView(this); setContentView(view);
        view.getSettings().setJavaScriptEnabled(true); view.getSettings().setDomStorageEnabled(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, mode.contains("File") || mode.contains("Asset"));
        view.addJavascriptInterface(new HarnessInterface(real), "Harness");
        view.setWebChromeClient(new WebChromeClient() { @Override public boolean onConsoleMessage(ConsoleMessage m) { Log.i("CookieHarness", "console: " + m.message()); return true; } });
        view.setWebViewClient(new HarnessClient(true));
        main.postDelayed(() -> save(object("results", new JSONArray().put(object("name", "deadline", "passed", false)), "observations", new JSONObject())), (loop + 120) * 1000);

        publisher.warmUp();
        main.post(() -> {
            if (isDestroyed() || isFinishing()) return;
            boolean legacy = webViewMajor() > 0 && webViewMajor() < 55;
            String page = legacy ? "page-legacy" : "page";
            if (mode.contains("File")) view.loadUrl("file:///android_asset/" + page + ".html");
            else if (mode.contains("Asset")) view.loadUrl(ASSET_ORIGIN + "/" + page + ".html");
            else view.loadUrl(API + "/" + (mode.equals("mockProbe") ? "probe-headers" : page));
            if (mode.contains("Multi")) {
                second = new WebView(MainActivity.this);
                second.setWebViewClient(new HarnessClient(false));
                secondCase = "multi-second-" + System.currentTimeMillis();
                second.loadUrl(API + "/api/echo?case=" + secondCase);
            }
        });
    }

    @Override protected void onDestroy() {
        synchronized (this) { finished = true; }
        main.removeCallbacksAndMessages(null);
        for (WebView owned : new WebView[] {view, second}) {
            if (owned == null) continue;
            owned.stopLoading();
            owned.removeJavascriptInterface("Harness");
            if (owned.getParent() instanceof android.view.ViewGroup)
                ((android.view.ViewGroup) owned.getParent()).removeView(owned);
            owned.destroy();
        }
        super.onDestroy();
    }

    /** Chromium major of the WebView; below API 26 read the package version directly. */
    private int webViewMajor() {
        if (Build.VERSION.SDK_INT >= 26) {
            PackageInfo info = WebView.getCurrentWebViewPackage();
            if (info != null) return Integer.parseInt(info.versionName.split("\\.")[0]);
        }
        for (String pkg : new String[] {"com.google.android.webview", "com.android.webview"}) {
            try { return Integer.parseInt(getPackageManager().getPackageInfo(pkg, 0).versionName.split("\\.")[0]); } catch (Exception ignored) {}
        }
        return 0;
    }

    private final class HarnessClient extends WebViewClient {
        private final boolean primary;
        HarnessClient(boolean primary) { this.primary = primary; }
        @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest request) {
            Uri url = request.getUrl();
            String probeCase = mode.equals("mockProbe") ? url.getQueryParameter("case") : null;
            if (probeCase != null && probeCase.startsWith("probe-")) {
                JSONObject headers = new JSONObject();
                java.util.Map<String, String> seen = request.getRequestHeaders();
                if (seen != null) for (java.util.Map.Entry<String, String> e : seen.entrySet()) {
                    try { headers.put(e.getKey().toLowerCase(java.util.Locale.ROOT), e.getValue()); } catch (Exception ignored) {}
                }
                probeSeen.put(probeCase.substring(6) + " " + request.getMethod(), headers);
                Log.i("CookieHarness", "probe " + probeCase + " " + request.getMethod() + " " + headers);
            }
            if (ASSET_ORIGIN.equals(url.getScheme() + "://" + url.getHost())) {
                try { // tiny stand-in for WebViewAssetLoader: serve the page from app assets at an https origin
                    String name = url.getPath().substring(1);
                    InputStream stream = getAssets().open(name);
                    return new WebResourceResponse(name.endsWith(".js") ? "text/javascript" : "text/html", "utf-8", stream);
                } catch (Exception e) { return new WebResourceResponse("text/plain", "utf-8", 404, "not found", null, null); }
            }
            return publisher.shouldInterceptRequest(request);
        }
        @Override public void onPageFinished(WebView v, String url) {
            io.approov.webviewcookie.ApproovCookieStatus last;
            synchronized (statuses) { last = statuses.isEmpty() ? null : statuses.get(statuses.size() - 1); }
            if (primary && last != null) v.evaluateJavascript(last.pageScript(), null);
        }
        @Override public void onReceivedSslError(WebView v, SslErrorHandler handler, SslError error) {
            handler.cancel();
            if (primary) save(object("results", new JSONArray().put(object("name", "tls_rejected", "passed", false, "error", error.toString())), "observations", new JSONObject()));
        }
        @Override public void onReceivedError(WebView v, WebResourceRequest request, WebResourceError error) {
            if (primary && request.isForMainFrame()) save(object("results", new JSONArray().put(object("name", "navigation_failure", "passed", false, "error", String.valueOf(error.getDescription()))), "observations", new JSONObject()));
        }
    }

    public class HarnessInterface {
        private final boolean real;
        HarnessInterface(boolean real) { this.real = real; }
        @JavascriptInterface public String config() {
            return object("mode", mode, "loop", loop, "lifetime", real ? 300 : lifetime, "hook", "0", "universal", "1", "api", API, "sessionBinding", bound ? "1" : "0", "headerBinding", header ? "Authorization" : "").toString();
        }
        /** mockHeaderRace: how many Custom JWTs the publisher has fetched so far. */
        @JavascriptInterface public int providerCalls() { return HarnessPublishers.stats(publisher).get("providerCalls"); }
        /** mockProbe: the page lists the header values it sent; compare them with what the intercept saw. */
        @JavascriptInterface public void probeDone(String json) {
            try {
                JSONArray sent = new JSONArray(json), results = new JSONArray();
                JSONObject observations = new JSONObject();
                for (int i = 0; i < sent.length(); i++) {
                    JSONObject c = sent.getJSONObject(i);
                    String name = c.getString("name");
                    if (c.has("skipped")) { observations.put(name, "skipped: " + c.getString("skipped")); continue; }
                    JSONObject seen = null; String method = null;
                    for (java.util.Map.Entry<String, JSONObject> e : probeSeen.entrySet()) {
                        String[] key = e.getKey().split(" ", 2);
                        if (key[0].equals(name) && !key[1].equals("OPTIONS")) { seen = e.getValue(); method = key[1]; }
                    }
                    boolean intercepted = seen != null;
                    boolean auth = intercepted && c.getString("authorization").equals(seen.optString("authorization", null));
                    boolean booking = intercepted && c.getString("booking").equals(seen.optString("x-booking-session", null));
                    results.put(object("name", "authorization_visible_" + name, "passed", auth, "intercepted", intercepted, "method", String.valueOf(method),
                            "headerNames", intercepted ? seen.names() : new JSONArray()));
                    results.put(object("name", "custom_header_visible_" + name, "passed", booking));
                    JSONObject preflight = probeSeen.get(name + " OPTIONS");
                    observations.put(name + "_preflight_intercepted", preflight != null);
                    if (preflight != null) observations.put(name + "_preflight_headers", preflight);
                }
                save(object("results", results, "observations", observations));
            } catch (Exception e) { save(object("error", e.toString())); }
        }
        @JavascriptInterface public void report(String json) {
            new Thread(() -> {
                try {
                    JSONObject body = new JSONObject(json);
                    if (secondCase != null) {
                        String status = "no record";
                        try {
                            HttpURLConnection conn = (HttpURLConnection) new URL(API + "/requests?case=" + secondCase).openConnection();
                            byte[] buffer = new byte[65536]; int n; StringBuilder sb = new StringBuilder();
                            try (InputStream in = conn.getInputStream()) { while ((n = in.read(buffer)) != -1) sb.append(new String(buffer, 0, n, "UTF-8")); }
                            JSONArray rows = new JSONArray(sb.toString());
                            if (rows.length() > 0) status = rows.getJSONObject(0).optString("tokenStatus");
                        } catch (Exception e) { status = "error " + e; }
                        body.getJSONArray("results").put(object("name", "second_webview_sharing_store_accepted", "passed", status.equals("ok") || status.equals("unverified"), "actual", status));
                    }
                    save(body);
                } catch (Exception e) { save(object("error", e.toString())); }
            }).start();
        }
    }

    private static JSONObject object(Object... values) {
        JSONObject out = new JSONObject();
        try { for (int i = 0; i < values.length; i += 2) out.put((String) values[i], values[i + 1]); } catch (Exception e) { throw new RuntimeException(e); }
        return out;
    }

    private synchronized void save(JSONObject result) {
        if (finished) return; finished = true;
        try {
            result.put("platform", "Android"); result.put("apiLevel", Build.VERSION.SDK_INT); result.put("mode", mode);
            if (Build.VERSION.SDK_INT >= 26) result.put("webViewVersion", WebView.getCurrentWebViewPackage().versionName);
            result.put("publisherStats", new JSONObject(HarnessPublishers.stats(publisher)));
            result.put("mockTokensIssued", mockIssued);
            if (bound && !mode.startsWith("real") && result.optJSONArray("results") != null) {
                // Every Custom JWT fetch is an attestation: one per session change (the suite makes 5) and one per expiry.
                long limit = 8 + (loop + 60) / lifetime;
                result.getJSONArray("results").put(object("name", "custom_jwt_fetches_bounded", "passed", mockIssued <= limit, "actual", mockIssued, "limit", limit));
            }
            synchronized (statuses) {
                JSONArray names = new JSONArray();
                for (io.approov.webviewcookie.ApproovCookieStatus status : statuses) names.put(status.getName());
                result.put("statuses", names);
                if (mode.equals("mockRejected") && result.optJSONArray("results") != null) {
                    String arc = statuses.isEmpty() ? "" : statuses.get(0).getArc();
                    // Two rejected attestations, each reported once whatever the number of requests, then active once.
                    boolean passed = names.toString().equals("[\"rejected\",\"rejected\",\"active\"]") && arc.equals("harness-arc");
                    result.getJSONArray("results").put(object("name", "status_reported_per_attestation", "passed", passed, "actual", names, "arc", arc));
                }
            }
            synchronized (approovStatuses) { result.put("approovFetchStatuses", new JSONArray(approovStatuses.subList(Math.max(0, approovStatuses.size() - 12), approovStatuses.size()))); }
            synchronized (log) { result.put("publisherLog", new JSONArray(log.subList(Math.max(0, log.size() - 40), log.size()))); }
            try (FileOutputStream file = openFileOutput("result.json", MODE_PRIVATE)) { file.write(result.toString(2).getBytes("UTF-8")); }
            Log.i("CookieHarness", "HARNESS_COMPLETE " + mode);
        } catch (Exception e) { Log.e("CookieHarness", "save failed", e); }
    }
}
