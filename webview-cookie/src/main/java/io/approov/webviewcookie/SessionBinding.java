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

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * What a Custom JWT is bound to: the user's session, in a cookie or in a request header. A suffix of the session
 * value goes in the JWT's bind claim, and the backend accepts the JWT only with a session value that ends with it.
 */
public final class SessionBinding {
    private static final Pattern NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");
    final String name;
    final boolean header;

    private SessionBinding(String name, boolean header) {
        if (name == null || !NAME.matcher(name).matches()) throw new IllegalArgumentException("Invalid cookie or header name");
        this.name = header ? name.toLowerCase(Locale.ROOT) : name;
        this.header = header;
    }

    /** Bind the JWT to the session cookie {@code name}. */
    public static SessionBinding cookie(String name) { return new SessionBinding(name, false); }

    /** Bind the JWT to the request header {@code name}, such as {@code "Authorization"}. */
    public static SessionBinding header(String name) { return new SessionBinding(name, true); }
}
