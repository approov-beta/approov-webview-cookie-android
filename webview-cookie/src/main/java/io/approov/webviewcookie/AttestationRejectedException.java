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

/**
 * A Custom JWT fetch whose attestation was rejected: unlike an Approov token fetch, the SDK returns no JWT. The
 * publisher deletes the JWT and its cookies and reports {@link ApproovCookieStatus.Kind#REJECTED}.
 */
public final class AttestationRejectedException extends Exception {
    private final String arc, rejectionReasons;

    public AttestationRejectedException(String arc, String rejectionReasons) {
        super(message(arc == null ? "" : arc, rejectionReasons == null ? "" : rejectionReasons));
        this.arc = arc == null ? "" : arc;
        this.rejectionReasons = rejectionReasons == null ? "" : rejectionReasons;
    }

    private static String message(String arc, String reasons) {
        return "Approov attestation rejected" + (arc.isEmpty() ? "" : ", ARC " + arc) + (reasons.isEmpty() ? "" : ", reasons " + reasons);
    }

    /** The SDK's Attestation Response Code, empty unless enabled for the account. */
    public String getArc() { return arc; }

    /** The SDK's comma-separated rejection reasons, empty unless enabled for the account. */
    public String getRejectionReasons() { return rejectionReasons; }
}
