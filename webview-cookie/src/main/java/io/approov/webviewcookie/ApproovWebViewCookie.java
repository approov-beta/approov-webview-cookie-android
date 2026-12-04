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
import android.webkit.CookieManager;

import com.criticalblue.approovsdk.Approov;

import java.util.List;

/** Creates cookie publishers backed by the Approov SDK. */
public final class ApproovWebViewCookie {
    private ApproovWebViewCookie() {}

    /**
     * Initialize the Approov SDK. Call once at startup, and only if nothing else in the app initializes Approov
     * (a service layer such as the OkHttp or Retrofit service already does it). Pass the development key only
     * from debug builds.
     *
     * <p>A repeat call with the same arguments is ignored by the SDK. If another layer has initialized the SDK with
     * other arguments (a different config, update config or comment), the SDK throws IllegalStateException: let one
     * place in the app initialize Approov.
     */
    public static void initialize(Context context, String config, String developmentKey) {
        Approov.initialize(context.getApplicationContext(), config, "auto", null);
        if (developmentKey != null) Approov.setDevKey(developmentKey);
    }

    /**
     * A publisher for the default cookie store that puts an Approov Custom JWT in a cookie for {@code hosts}.
     *
     * @param context   any Context; below API 26 it lets the publisher read the WebView version
     * @param hosts     the hostnames that get the cookie, such as {@code "api.example.com"}, or {@code host:port}
     * @param binding   the session the JWT is bound to, such as {@code SessionBinding.cookie("sess")}, or null
     */
    public static ApproovCookiePublisher publisher(Context context, List<String> hosts, SessionBinding binding) {
        ApproovCookiePublisher.Config config = new ApproovCookiePublisher.Config(hosts);
        config.binding = binding;
        config.context = context;
        return publisher(config);
    }

    /** As {@link #publisher(Context, List, SessionBinding)}, with every option of {@link ApproovCookiePublisher.Config}. */
    public static ApproovCookiePublisher publisher(ApproovCookiePublisher.Config config) {
        if (config.context != null) config.context = config.context.getApplicationContext();
        return new ApproovCookiePublisher(config, sdkJwtProvider(), ApproovCookiePublisher.store(CookieManager.getInstance()),
                android.os.SystemClock::elapsedRealtime);
    }

    /**
     * Custom JWTs from the Approov SDK. Custom JWTs must be enabled for the account ({@code approov customjwt
     * -setEnabled}) and signed with a key of their own ({@code approov customjwt -keySetKID}), so that a JWT taken
     * from the WebView is not accepted by the app's native API.
     */
    static ApproovCookiePublisher.JwtProvider sdkJwtProvider() {
        return payload -> {
            Approov.TokenFetchResult result = Approov.fetchCustomJWTAndWait(payload);
            if (result.getStatus() != Approov.TokenFetchStatus.SUCCESS || result.getToken().isEmpty())
                throw customJwtFailure(result.getStatus(), result.getARC(), result.getRejectionReasons());
            return result.getToken();
        };
    }

    /**
     * How a failed fetch is reported. The publisher keeps a JWT that is still valid through an IOException (a
     * temporary failure) and deletes it for anything else. REJECTED is an {@link AttestationRejectedException}.
     */
    static Exception customJwtFailure(Approov.TokenFetchStatus status) { return customJwtFailure(status, "", ""); }

    /** As {@link #customJwtFailure(Approov.TokenFetchStatus)}, with the SDK's ARC and rejection reasons for REJECTED. */
    static Exception customJwtFailure(Approov.TokenFetchStatus status, String arc, String rejectionReasons) {
        switch (status) {
            // MITM_DETECTED: an untrusted network or a captive portal is in the way of the Approov servers. The SDK
            // treats it as temporary too.
            case NO_NETWORK:
            case POOR_NETWORK:
            case NO_APPROOV_SERVICE:
            case MITM_DETECTED:
                return new ApproovCookiePublisher.SdkNetworkFailure(status.name());
            // A Custom JWT fetch that fails attestation returns no JWT, unlike an Approov token fetch.
            case REJECTED:
                return new AttestationRejectedException(arc, rejectionReasons);
            default:
                return new ApproovCookiePublisher.SdkFetchFailure(status.name());
        }
    }
}
