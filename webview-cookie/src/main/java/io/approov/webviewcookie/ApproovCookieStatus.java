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

import java.util.Objects;

/**
 * What an attestation achieved, as {@link ApproovCookiePublisher.Config#statusListener} reports it.
 *
 * <p>A Custom JWT is not like an Approov token: when attestation fails, the SDK returns no JWT at all. Requests then
 * go out without the cookie and the backend rejects them. Use {@link Kind#REJECTED} to show your own page, natively or
 * in the page (see "When attestation fails" in docs/how-it-works.md). The publisher keeps trying, 2 s to 30 s apart,
 * and reports {@link Kind#ACTIVE} when an attestation passes again.
 */
public final class ApproovCookieStatus {
    public enum Kind {
        /** A valid Custom JWT is in the cookie. */
        ACTIVE,
        /**
         * The Approov service could not be reached (no network, a poor network, the service unavailable, a MITM
         * detected) and there is no valid JWT left.
         */
        UNAVAILABLE,
        /** Attestation failed. See {@link #getArc()} and {@link #getRejectionReasons()}. */
        REJECTED,
        /**
         * Any other failure, usually in the integration: Custom JWTs not enabled for the account, a bad payload, or a
         * device clock far ahead of the issuer.
         */
        FAILED
    }

    private final Kind kind;
    private final String sdkStatus, detail, arc, rejectionReasons;

    ApproovCookieStatus(Kind kind, String sdkStatus, String detail, String arc, String rejectionReasons) {
        this.kind = kind;
        this.sdkStatus = sdkStatus == null ? "" : sdkStatus;
        this.detail = detail == null ? "" : detail;
        this.arc = arc == null ? "" : arc;
        this.rejectionReasons = rejectionReasons == null ? "" : rejectionReasons;
    }

    public Kind getKind() { return kind; }

    public boolean isRejected() { return kind == Kind.REJECTED; }

    /** {@code active}, {@code unavailable}, {@code rejected} or {@code failed}. */
    public String getName() { return kind.name().toLowerCase(java.util.Locale.ROOT); }

    /**
     * JavaScript that tells a page this status: it sets {@code window.approovStatus} to {@link #getName()} and fires an
     * {@code approov:status} event with {@code detail.status}. The publisher never runs it. If your page should know,
     * run it with {@code evaluateJavascript} with each status and when a page finishes loading. It carries no
     * ARC or reasons.
     */
    public String pageScript() {
        return "window.approovStatus='" + getName() + "';window.dispatchEvent(new CustomEvent('approov:status',{detail:{status:'" + getName() + "'}}));";
    }

    /**
     * The SDK's status for the attestation, such as {@code REJECTED}, {@code NO_NETWORK} or {@code DISABLED}. Empty for
     * ACTIVE and for failures that did not come from the SDK.
     */
    public String getSdkStatus() { return sdkStatus; }

    /** What went wrong, for your log. Empty for ACTIVE. */
    public String getDetail() { return detail; }

    /**
     * REJECTED: the attestation's Attestation Response Code. Every attestation has a new one. Empty unless enabled for
     * the account. Log it for support. Do not show it to the user.
     */
    public String getArc() { return arc; }

    /** REJECTED: the SDK's comma-separated rejection reasons, empty unless enabled for the account. Same advice. */
    public String getRejectionReasons() { return rejectionReasons; }

    /**
     * Statuses with the same key are the same for the app when nothing was attested: an unavailable service whatever the
     * reason, a rejection whatever its ARC.
     */
    String key() { return kind == Kind.FAILED ? "FAILED " + sdkStatus + " " + detail : kind.name(); }

    @Override public boolean equals(Object other) {
        if (!(other instanceof ApproovCookieStatus)) return false;
        ApproovCookieStatus that = (ApproovCookieStatus) other;
        return kind == that.kind && sdkStatus.equals(that.sdkStatus) && detail.equals(that.detail) && arc.equals(that.arc)
                && rejectionReasons.equals(that.rejectionReasons);
    }

    @Override public int hashCode() { return Objects.hash(kind, sdkStatus, detail, arc, rejectionReasons); }

    @Override public String toString() {
        switch (kind) {
            case REJECTED: return "REJECTED" + (arc.isEmpty() ? "" : " ARC " + arc) + (rejectionReasons.isEmpty() ? "" : " reasons " + rejectionReasons);
            case ACTIVE: return "ACTIVE";
            default: return kind + (sdkStatus.isEmpty() ? "" : " " + sdkStatus) + " " + detail;
        }
    }
}
