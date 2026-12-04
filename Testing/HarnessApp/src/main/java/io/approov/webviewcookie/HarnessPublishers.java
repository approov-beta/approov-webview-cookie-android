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

import android.webkit.CookieManager;

/**
 * Harness only. It sits in the library's package so that it can hand the publisher a JWT provider of its own (a mock,
 * or the SDK with its results recorded). Apps create publishers with {@link ApproovWebViewCookie#publisher}.
 */
public final class HarnessPublishers {
    private HarnessPublishers() {}

    public interface Provider { String fetch(String payloadJson) throws Exception; }

    public static ApproovCookiePublisher create(ApproovCookiePublisher.Config config, Provider provider) {
        return new ApproovCookiePublisher(config, provider::fetch, ApproovCookiePublisher.store(CookieManager.getInstance()),
                android.os.SystemClock::elapsedRealtime);
    }

    /** The publisher's counters, for the result files. */
    public static java.util.Map<String, Integer> stats(ApproovCookiePublisher publisher) {
        java.util.Map<String, Integer> stats = new java.util.LinkedHashMap<>();
        stats.put("prepares", publisher.prepares.get());
        stats.put("providerCalls", publisher.providerCalls.get());
        stats.put("cookieWrites", publisher.cookieWrites.get());
        stats.put("intercepts", publisher.intercepts.get());
        return stats;
    }

    /** Custom JWTs from the Approov SDK, as apps get them. */
    public static Provider sdk() { return ApproovWebViewCookie.sdkJwtProvider()::fetch; }
}
