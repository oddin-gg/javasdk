package com.oddin.oddsfeedsdk.subscribe;

/** A part of the feed whose health the SDK watches. New in 1.0; later versions may add more. */
public enum HealthComponent {
    /** The broker client's consumer, which hands each delivery to its session. */
    CONSUMER,
    /** One session: its thread, which runs its callbacks, and how far behind it is. */
    SESSION,
    /** The thread that reads the producers' alives. */
    ALIVES,
    /** The thread that keeps the producers' status and asks for their recoveries. */
    RECOVERY,
    /** The thread that runs the callbacks of the feed as a whole, this listener's. */
    EVENTS,
    /** The SDK's timer thread, which runs its watch over the others. */
    TIMERS,
    /** The SDK's own threads, for a deadlock that holds one of them; one among the client's threads alone is none. */
    THREADS,
    /** The market descriptions, void reasons, match statuses and heroes the SDK keeps from the API. */
    CATALOGS,
    /**
     * The broker connection: degraded once it has been down for longer than its limit, until it is
     * up, and while a session's channel or the alive channel is refused again and again on it for
     * as long, until one opens.
     */
    CONNECTION,
    /**
     * The API's acceptance of the access token: stalled from the first answer of 401 or 403 until a
     * call is answered with a success. The token is read when the feed is built, so in practice it
     * stays so until a new feed; other failures of the API (a timeout, a 5xx, a 429) do not change
     * it, since they are not a refusal.
     */
    API
}
