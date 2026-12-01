package com.oddin.oddsfeedsdk.internal.amqp;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Every form an access token can come back in from the broker, a proxy or the client library, made
 * with the JDK's own encoders and not with the SDK's code, for a test to look for it in: as it is,
 * backslash-escaped for a string (once, and again for a string that quotes one), and percent-encoded
 * as the user of a URL, as a path and as a query value, in either case of the hex digits.
 */
final class TokenForms {

    /** The start every token of the tests shares, so that a form that no list thought of is found too. */
    static final String PREFIX = "dummy-secret-7Qx9";

    private static final Pattern ESCAPE = Pattern.compile("%[0-9A-Fa-f]{2}");

    private TokenForms() {}

    static Set<String> of(String token) {
        var forms = new LinkedHashSet<String>();
        for (String text : List.of(token, escaped(token), escaped(escaped(token)))) {
            forms.add(text);
            // the form of a query, where a space is a plus and a plus is %2B
            forms.add(URLEncoder.encode(text, StandardCharsets.UTF_8));
            forms.add(strictlyEncoded(text));
            try {
                // each component leaves another set of reserved characters bare
                forms.add(new URI("amqp", text, "mq.example.invalid", 5671, "/", null, null).getRawUserInfo());
                forms.add(new URI(null, null, "/" + text, null).getRawPath().substring(1));
                forms.add(new URI("amqp", "mq.example.invalid", "/", text, null).getRawQuery());
            } catch (URISyntaxException e) {
                throw new IllegalStateException(e);
            }
        }
        for (String form : List.copyOf(forms)) {
            forms.add(lowerHex(form));
        }
        return forms;
    }

    /** {@code %XX} for everything but letters, digits and {@code -._~}. */
    private static String strictlyEncoded(String text) {
        var out = new StringBuilder();
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xff);
            if (c < 0x80 && (Character.isLetterOrDigit(c) || "-._~".indexOf(c) >= 0)) {
                out.append(c);
            } else {
                out.append('%').append("%02X".formatted(b & 0xff));
            }
        }
        return out.toString();
    }

    private static String escaped(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"").replace("'", "\\'");
    }

    private static String lowerHex(String encoded) {
        Matcher escape = ESCAPE.matcher(encoded);
        return escape.replaceAll(match -> Matcher.quoteReplacement(match.group().toLowerCase(Locale.ROOT)));
    }

    /** The forms, and the shared start, that {@code text} holds: what must be none. */
    static List<String> in(String text, String token) {
        var found = new ArrayList<String>();
        for (String form : of(token)) {
            if (text.contains(form)) {
                found.add(form);
            }
        }
        if (text.contains(PREFIX)) {
            found.add(PREFIX);
        }
        return found;
    }

    /** Every exception reachable from this one, by its causes and its suppressed ones, itself first. */
    static List<Throwable> reachable(Throwable failure) {
        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        var all = new ArrayList<Throwable>();
        var queue = new ArrayDeque<Throwable>();
        queue.add(failure);
        while (!queue.isEmpty()) {
            Throwable next = queue.poll();
            if (seen.add(next)) {
                all.add(next);
                if (next.getCause() != null) {
                    queue.add(next.getCause());
                }
                queue.addAll(List.of(next.getSuppressed()));
            }
        }
        return all;
    }
}
