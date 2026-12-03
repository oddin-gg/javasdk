package com.oddin.oddsfeedsdk.internal.amqp;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.AuthenticationFailureException;
import com.rabbitmq.client.ShutdownSignalException;
import java.io.IOException;
import java.io.Serial;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * What kind of failure a failed connection or a lost one is, which decides what reconnecting does.
 */
enum Failure {
    /**
     * The broker refused the login or the virtual host. Permanent once refusals, three at least,
     * have gone on for a minute with no connection in between; until then it can be the broker's
     * auth backend being deployed, or a virtual host being written.
     */
    REFUSED,
    /** The broker is at a limit of connections or queues: transient, retried with a long pause. */
    RESOURCES,
    /** Anything else - the network, a restart, a lost heartbeat: retried with backoff. */
    NETWORK;

    /** What the access token reads as in anything the SDK says: the broker quotes it as the user. */
    static final String TOKEN = "<access token>";

    /** What a text that would hold the access token is told as: see {@link #clean}. */
    static final String NEUTRAL = "-";

    /** What it is told as when the token is {@link #NEUTRAL} itself. */
    static final String LAST_RESORT = "?";

    /** What a user of a URL may hold besides unreserved characters. */
    private static final String USER = "!$&'()*+,;=:";

    /**
     * The kind of {@code failure}, from its cause chain. The client's "possible authentication
     * failure" is any close during the login, a broker shutting down included, so only the broker's
     * own reply decides, on the connection or on a channel: a limit is resources; {@code
     * ACCESS_REFUSED} or {@code NOT_ALLOWED} otherwise a refusal.
     */
    static Failure of(@Nullable Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof AuthenticationFailureException) {
                return REFUSED;
            }
            if (cause instanceof ShutdownSignalException shutdown) {
                // what the broker quotes - the user, which is the token, a queue, a virtual host - is
                // left out, so a token with "limit" in it does not read as a limit
                String text = String.valueOf(replyText(shutdown))
                        .replaceAll("'[^']*'", "''")
                        .toLowerCase(Locale.ROOT);
                if (text.contains("limit")) {
                    return RESOURCES;
                }
                int code = replyCode(shutdown);
                if (code == AMQP.ACCESS_REFUSED || code == AMQP.NOT_ALLOWED) {
                    return REFUSED;
                }
            }
        }
        return NETWORK;
    }

    /**
     * A line for the events and exceptions: the broker's reason when it gave one, with the access
     * token taken out - the broker quotes the user, and the user is the token - and {@link #clean}
     * once it is taken out.
     */
    static String describe(@Nullable Throwable failure, String token) {
        return clean(reason(failure, token), token);
    }

    private static String reason(@Nullable Throwable failure, String token) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ShutdownSignalException shutdown && replyText(shutdown) != null) {
                return redact(replyCode(shutdown) + " " + replyText(shutdown), token);
            }
            if (cause.getMessage() != null && cause.getCause() == null) {
                return redact(cause.getMessage(), token);
            }
        }
        return redact(String.valueOf(failure), token);
    }

    /**
     * {@code failure} as a cause to hand on: the same kind and stack, its message without the token, and
     * without the kind's name when the token is a piece of that.
     */
    static Exception redacted(Throwable failure, String token) {
        String reason = describe(failure, token);
        var copy = new Redacted(clean(failure.getClass().getName() + ": " + reason, token, reason));
        copy.setStackTrace(failure.getStackTrace());
        return copy;
    }

    /**
     * {@code text} as the SDK tells it around a redacted reason: as it is when it holds no form of the token, else
     * the first of {@code fallbacks} that holds none, else a neutral {@value #NEUTRAL}, or {@value #LAST_RESORT}
     * for that very token. A token short enough to be a piece of the SDK's own words - a letter, a word of a fixed
     * text, of a class name or of {@link #TOKEN} itself, which a redaction writes in - is not told by the words
     * around the reason either; an issued token is never so short, so this costs a real client nothing.
     */
    static String clean(String text, String token, String... fallbacks) {
        if (!holdsToken(text, token)) {
            return text;
        }
        for (String fallback : fallbacks) {
            if (!holdsToken(fallback, token)) {
                return fallback;
            }
        }
        return holdsToken(NEUTRAL, token) ? LAST_RESORT : NEUTRAL;
    }

    private static boolean holdsToken(String text, String token) {
        if (token.isEmpty()) {
            return false;
        }
        String upper = upperHex(text);
        return forms(token).stream().anyMatch(form -> upper.contains(upperHex(form)));
    }

    /**
     * {@code text} without the token, in the forms a quoting broker, a proxy or the client library
     * can render it in: as it is, backslash-escaped for a string, and percent-encoded as a user, a
     * path or a query value, with the hex digits of each escape in either case, mixed too.
     */
    static String redact(String text, String token) {
        if (token.isEmpty()) {
            return text;
        }
        String redacted = text;
        // the longest first, so that a form that holds a shorter one is not left in pieces
        for (String form : forms(token)) {
            redacted = replaced(redacted, form);
        }
        return redacted;
    }

    /**
     * {@code text} with {@code form} replaced by {@link #TOKEN} wherever it is, the hex digits of its escapes in
     * whatever case: both are compared with them in upper case, which keeps every character where it is.
     */
    private static String replaced(String text, String form) {
        String upper = upperHex(text);
        String target = upperHex(form);
        int at = upper.indexOf(target);
        if (at < 0) {
            return text;
        }
        var out = new StringBuilder();
        int from = 0;
        for (; at >= 0; at = upper.indexOf(target, from)) {
            out.append(text, from, at).append(TOKEN);
            from = at + target.length();
        }
        return out.append(text, from, text.length()).toString();
    }

    /**
     * The token, and what it reads as when escaped or percent-encoded, longest first; the hex digits of the escapes
     * in upper case, which {@link #redact} and {@link #clean} compare in any case.
     */
    private static List<String> forms(String token) {
        var forms = new TreeSet<String>(
                Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()));
        // as a quoted string shows it, and as one that quotes a string with it in shows it
        for (String text : List.of(token, escaped(token), escaped(escaped(token)))) {
            forms.add(text);
            forms.add(URLEncoder.encode(text, StandardCharsets.UTF_8));
            // each part of a URL leaves another set of its reserved characters bare: the user, a path
            // segment, a path, and everything a URL is made of
            for (String bare : List.of("", USER, USER + "@", USER + "@/", USER + "@/?#[]")) {
                forms.add(percentEncoded(text, bare));
            }
        }
        forms.remove("");
        return List.copyOf(forms);
    }

    private static String escaped(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"").replace("'", "\\'");
    }

    /** Every byte but an unreserved character and those of {@code bare} as {@code %XX}. */
    private static String percentEncoded(String text, String bare) {
        var out = new StringBuilder();
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xff);
            if (c < 0x80 && (Character.isLetterOrDigit(c) || "-._~".indexOf(c) >= 0 || bare.indexOf(c) >= 0)) {
                out.append(c);
            } else {
                out.append('%').append(String.format("%02X", b & 0xff));
            }
        }
        return out.toString();
    }

    /** The hex digits of the {@code %XX} escapes in upper case, the rest as it is, every character in its place. */
    private static String upperHex(String text) {
        if (text.indexOf('%') < 0) {
            return text;
        }
        char[] chars = text.toCharArray();
        for (int i = 0; i + 2 < chars.length; i++) {
            if (chars[i] == '%' && isHex(chars[i + 1]) && isHex(chars[i + 2])) {
                chars[i + 1] = Character.toUpperCase(chars[i + 1]);
                chars[i + 2] = Character.toUpperCase(chars[i + 2]);
            }
        }
        return new String(chars);
    }

    private static boolean isHex(char c) {
        return Character.digit(c, 16) >= 0 && c < 0x80;
    }

    /** The broker's reply code, of a connection's close or a channel's; 0 for none. */
    private static int replyCode(ShutdownSignalException shutdown) {
        if (shutdown.getReason() instanceof AMQP.Connection.Close close) {
            return close.getReplyCode();
        }
        if (shutdown.getReason() instanceof AMQP.Channel.Close close) {
            return close.getReplyCode();
        }
        return 0;
    }

    private static @Nullable String replyText(ShutdownSignalException shutdown) {
        if (shutdown.getReason() instanceof AMQP.Connection.Close close) {
            return close.getReplyText();
        }
        if (shutdown.getReason() instanceof AMQP.Channel.Close close) {
            return close.getReplyText();
        }
        return null;
    }

    /** A failure whose message has had the token taken out. */
    private static final class Redacted extends IOException {
        @Serial
        private static final long serialVersionUID = 1L;

        Redacted(String message) {
            super(message);
        }
    }
}
