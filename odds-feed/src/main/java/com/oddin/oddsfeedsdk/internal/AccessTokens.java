package com.oddin.oddsfeedsdk.internal;

/**
 * The one home of the rule for an access token that HTTP can carry as a header value, which the
 * configuration's builder and the REST transport both keep: a token is a credential, so the rule
 * is checked here, in words that never quote it, before the HTTP client sees the value.
 */
public final class AccessTokens {

    private AccessTokens() {}

    /** One or more visible ASCII characters, U+0021 to U+007E: no space, no control or non-ASCII character. */
    public static boolean isVisibleAscii(String token) {
        return !token.isEmpty() && token.chars().allMatch(c -> c >= '!' && c <= '~');
    }
}
