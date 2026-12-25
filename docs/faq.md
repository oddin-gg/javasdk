# FAQ

[Integration guide](integration-guide.md) - [Configuration](configuration.md) - [Health and logging](health-and-logging.md)

## Setup

### Which Java version does 1.0 need?

Java 25. The 0.0.x line, Java 8, stays supported with critical fixes; no end date is set. The
dependency is `gg.oddin.oddsfeed:odds-feed` on Maven Central; see the
[integration guide](integration-guide.md#dependency).

### I get an SLF4J warning and see no SDK logs.

Put an SLF4J backend on the class path. The SDK uses the SLF4J API only.

### Can I run two feeds in one JVM, with different tokens?

Yes. Each `OddsFeed` has its own HTTP client, connection, caches and threads, and no global state.
Give each its own node id. Their threads are named alike (`oddsfeed-*`), and a deadlock among one
feed's threads counts against every feed in the JVM.

### How do I log which SDK version runs?

`OddsFeed.getSdkVersion()`. The SDK also sends it to the API and the broker.

## Starting

### `open()` throws `InitException`: "feed cannot already opened".

`open()` is one-shot: once it has taken the sessions, a second call throws, whatever came of the
first, including an `open()` that failed. Call `close()` and build a new `OddsFeed`.

### `build()` or `buildReplay()` throws `IllegalStateException`.

Sessions are built before `open()`. After it the builder refuses; 0.0.x returned a session that
never received anything.

### `open()` throws `IllegalStateException` without a session.

Build at least one session first. The feed can still be opened once you have.

### The first call on the feed takes a minute and a half, then throws.

The feed starts on the first manager call or `getSessionBuilder()`, and the start needs the API: who
you are and the producer list. With the API unreachable, it keeps trying for the startup timeout,
90 seconds by default, then throws `InitException`; the next call tries again and waits as long.
Set `setStartupTimeout` to fail sooner (it then also rides out a shorter outage). A client that gives
up on a feed should `close()` it.

### `open()` fails with the broker refusing the login.

`InitException`, with the broker's reason and the token left out. Check the token, the environment and that your IP address is
allowed. Once the feed
is open, refusals while reconnecting end it only when at least three have gone on for a whole minute
with no connection in between; `onFatalError` then carries the reason.

### The broker's certificate is not trusted.

1.0 checks the certificate and the host name against the JVM's trust (0.0.x trusted anything up to 0.0.58). For
your own truststore or a TLS-inspecting proxy, pass an `SSLContext` to `setMessagingSslContext`.

### I opened the feed and nothing arrives.

Check, in this order: that `open()` returned and the session was built before it; that the
producers you expect are not disabled (a producer no session asks for is disabled);
`getHealth()` and the log; `onProducerStatusChange`. Every producer starts down, and a status event
only comes when the down flag or the reason changes: an alive saying a down producer is unsubscribed raises none (use `onProducerCauseChange` to see
it). A producer comes up when its first recovery completes, with `FIRST_RECOVERY_COMPLETED`.

## Messages

### Can I lose a message? Can I get one twice?

Delivery is at most once; the gap a loss leaves is closed by recovery, not by redelivery. See
[Delivery guarantees](integration-guide.md#delivery-guarantees). Resuming after a restart can
repeat what was processed just before the stop, so handle messages idempotently.

### My callback runs on a different thread than in 0.0.x.

Message callbacks run on the session's own thread, `oddsfeed-session-<id>`, not on the AMQP client's
consumer thread. A `ThreadLocal`, an MDC or a thread name your callback relied on sees another thread.
Every `GlobalEventsListener` callback runs on one events thread.

### My callback is slow. What happens?

Unacknowledged messages pile up on that session's queue on the broker, up to the prefetch, and
the broker then stops delivering to that queue only. Other sessions go on. If the session stays
far behind, the safety net asks for a recovery and replaces its channel, dropping the backlog, up to
three times per ten minutes; after that the session is marked lagging (`onSessionLagChange`,
`getHealth()`). A callback running longer than the stall limit is reported `STALLED`. A session more than
the maximum inactivity behind takes its producers down (`PROCESSING_QUEUE_DELAY_VIOLATION`) and, once on
time again, recovers what the broker may have dropped before they come up; see
[a slow listener](integration-guide.md#a-slow-listener-and-the-processing-delay).

### A fixture change I expected did not arrive.

The same fixture change (producer, event id, change timestamp) is delivered once per feed within an
hour, whichever session it comes in. See [Replay](integration-guide.md#replay).

### A message was reported unparsable.

The body did not decode, or it was over the maximum message size (1 MiB unless
`setMaxMessageSize` says otherwise). The latter is counted in `getHealth()` as oversized. A
gzip-encoded body (the SDK decodes those) that is not one whole gzip member, or that decodes to more
than the maximum, is reported the same way, with no bytes, but is not counted as oversized. So is a message of an
event (odds change, bet stop, bet settlement, bet cancel, the two rollbacks, fixture change) whose event id is
missing or is not the one in its routing key, or whose routing key names no usable event, so that its callback
and its caches would not be for one event; unlike those, its `getRawMessage()` holds the bytes of its body. It reaches no
typed callback and writes no cache, and the failed decode goes to `onCallbackFailure`. `onUnparsableMessage` hears
of it only if the routing key names an event to deliver it for. A
message that decoded but that the SDK failed to write to its caches or to build goes to
`onCallbackFailure`, flagged as the SDK's, and to no session callback.

### `match.getName(...)` is slow inside my callback.

Entity getters are synchronous and call the API when the cache is cold, on your thread. Turn on
`setEagerEntityPreload(true)` and `setPreloadLocales(...)`; see
[Configuration](configuration.md#preload-locales-and-the-eager-preload).

### What do the getters do when the API fails?

That is the `ExceptionHandlingStrategy`, `THROW` by default. Under `THROW` an entity or catalog
getter that cannot load throws `ItemNotFoundException`, with the API's `ApiException` as its cause,
and a manager method that asks the API throws the `ApiException` itself. Under `CATCH` the getter logs
and returns null; a collection getter never returns a partial list, but for the active tournaments
below. As in 0.0.x, under either strategy the sports and market descriptions are an empty list when
they cannot load, and so are the active tournaments when the list of sports cannot, and a market
description by id is null. The active tournaments are the one collection that can come back short: a
sport whose tournaments cannot load fails the call under `THROW`, and is left out of the list under
`CATCH`.

### How do I read the Dota 2 heroes?

`HeroDescriptionManager.getHeroes()` is the list of heroes, one list in no locale, and
`getHero(key)` finds one by its key. A market's specifier names a hero only by its key, such as
`hero=pudge`. A hero has an id, a name, a key and the full URL of its icon, which is null for a hero
without one. The list is fetched on the first read, held, and refreshed in the background when it is
an hour old; an empty answer or a failed fetch keeps the list that was held. A key the list does not
have gives null, never an exception, and asks the API for nothing: the API serves the same list for
up to an hour, so a hero that is new upstream is found within about an hour, when the list is
refreshed. `clearHeroes()` drops the list, so the next read fetches it again. As with the void
reasons, a list that cannot be loaded at all fails the call under `THROW` and gives null under
`CATCH`.

## Producers and recovery

### Why is a producer down?

`onProducerStatusChange` gives 0.0.x's reason; `onProducerCauseChange` gives the cause in detail:
`UNSUBSCRIBED`, `ALIVE_INTERVAL_VIOLATION` (no alive for longer than the maximum inactivity, 20 s
by default), `PROCESSING_QUEUE_DELAY_VIOLATION` (a session processes the producer too late, and until
what the broker may have dropped meanwhile is recovered),
`CONNECTION_LOST`, `CHANNEL_LOST`, `SESSION_OPENED`, `SAFETY_NET_RESET`, `RECOVERY_FAILED`,
`RECOVERY_DISCARDED` (a recovery arrived while you had the producer disabled, and is asked for again),
`ENABLED_AGAIN` (you disabled the producer and enabled it again; what it sent meanwhile is recovered). It
comes back up when the recovery completes.

### A producer stays down after my listener is fast again.

That is the processing delay. A session that took the producer's messages more than the maximum inactivity
(20 s by default) late may have lost the oldest ones to a queue length limit on the broker, so once it is on
time again the SDK asks for a recovery from where it was late from, and the producer is up when that
recovery completes (`RETURNED_FROM_INACTIVITY`). It waits for the recovery, not for you. At most one such
recovery goes out per producer in three times the maximum inactivity, and the time a session spends on
a recovery's own replay does not count as delay. To avoid it, keep listeners fast; see
[a slow listener](integration-guide.md#a-slow-listener-and-the-processing-delay).

### What happens when I disable a producer and enable it again?

While it is disabled the feed drops its messages and asks for no recovery of it, and its status does not
change. When you enable it again it is down with `ENABLED_AGAIN` (or `SAFETY_NET_RESET`, `UNSUBSCRIBED` or
`ALIVE_INTERVAL_VIOLATION` when that gap was still open), and a recovery from where each session had
got to when you disabled it is asked for, however short the disabled time was; it is up once that recovery
completes. A producer disabled for longer than its stateful recovery window is recovered from the window's
start. `getTimestampForRecovery()` does not move past where the sessions had got to while the producer is
disabled, so a restart from it recovers the disabled time too. Disabled before its first alive, the producer's
clock is not known yet, and `getTimestampForRecovery()` is null, a full snapshot, until that alive, whatever start
of yours. It is also null, a full snapshot, while a session receives the producer and it owes a full snapshot,
for example after the API rejected a start of a producer with no stateful recovery window, or two starts in a row
of one with a window, or when a full snapshot is asked for again, until that
snapshot completes (with an initial snapshot interval it stays the timed point, since 0 would ask only the
interval); a producer no
session receives keeps its point. A session that had taken nothing of the producer
when you disabled it is recovered from the start it began with (yours, the initial snapshot interval's, or a full
snapshot); a later `setProducerRecoveryFromTimestamp` is ignored after `open()`, so more is repeated than needed,
and nothing is lost.

### How long does a recovery take, and what if it fails?

A producer's recovery waits 5 minutes at most for its `snapshot_complete`; a request the API refuses
or that times out is asked for again with backoff, three times in a row, then after a cool-down of
ten minutes or when an alive arrives after a gap. Only the API's answer that the start lies outside its
range (a 404 that says "Supported is only 3 day range") counts as a rejection of the start, and it is not
asked for again from that start: after the first rejection a producer whose list gives no stateful recovery
window asks for a full snapshot, and a producer with a window asks for one after a second rejection in a row,
which loses nothing. Any other failure, a timeout, a 5xx, or a 400 from a proxy or for a malformed request,
is asked for again from the same start. An event recovery is asked for with
`RecoveryManager`, and its status is `getEventRecoveryStatus(requestId)`: `PENDING`, `COMPLETED`,
`FAILED` or `TIMED_OUT`, kept five minutes after it ends.

### `initiateEventOddsMessagesRecovery` returns null.

The request was not accepted: the feed is not open yet (no queue exists for its messages), the
connection is down, 128 of that producer's event recoveries are in flight, 1024 completions of event
recoveries are waiting to be heard (a global listener that is stuck or slow has not taken them), a
session's channel did not come back in time, no session can receive the event, the last session that
could receive it closed before the API answered with no session's marker having claimed the reply,
or the feed is closed or a replay feed.

No session can receive the event when no session receives its producer at all (a prematch event on a
feed that is live only, say), or when every one that does is of specified matches only and was not given
the event. Nothing is sent, and the log says so, at most once in a thousand. A specified-matches session
receives the event only if one of its events matches the canonical replay key of the requested event:
prefix `od`, a `competitor` type read as `tournament`, same number. The session's key is its event's prefix
and type as configured, with the number parsed, so `od:match:01` binds the same key as `od:match:1`. So
give a session its events with the canonical prefix and type (for example `od:tournament:123`), or a
recovery of them is refused when no other session can receive it.

A session closing while the feed runs ends the request in one of three ways. Once the last session that could
receive the event has closed:

- while the request still waits for a session's channel: it is refused at once, with null, and nothing is sent;
- before the API has answered: the caller hears null unless a session's marker had already claimed the
  reply, in which case the actor returns the request id, and the reply thread may deliver it after the last
  session closes; the status reads `FAILED` unless an awaited session took its marker without discarding its
  replay, which completes it;
- after the API has accepted it: the status reads `FAILED`, since no snapshot complete can arrive any more,
  unless an awaited session had taken its marker without discarding its replay before it closed, which
  completes it.

When the feed itself closes (`OddsFeed.close`), a session closing completes or fails no request: every event
recovery still pending at the final actor close ends `FAILED` with the reason `the feed closed`, even one
whose snapshot complete some session already saw, and a snapshot complete that arrives once the close has
begun is ignored. A recovery that had already completed keeps `COMPLETED`. A request still queued for the
actor at the final close gets null, as does a caller still waiting for the API's answer or for a session's
channel. An HTTP success handled during shutdown can still return a request id, though an event recovery
still pending at the final actor close ends `FAILED`.

### An event recovery completed, but a session got none of its messages.

A session of any interest but specified matches counts as a receiver of every event of the producers it
receives, a high-priority-only or a low-priority-only one included, and a recovery waits for its
`snapshot_complete`. But the API replays an odds event recovery as high-priority messages, a stateful one as
low-priority messages, and the `snapshot_complete` has no priority: every session takes it. A session of the
other priority takes the marker and none of the replay, so `COMPLETED` does not say that each session held
messages of the event. With only a low-priority session open, an odds event recovery can complete with nothing
delivered. A lost queue of such a session fails a request whose replay went only to the other session's queue.
A session of specified matches is narrowed per event, since its events are known up front.

### `setProducerRecoveryFromTimestamp` throws `IllegalArgumentException`.

The timestamp is older than the producer's stateful recovery window. For a producer with a stateful recovery
window, once it has refused a point as too old, the producer's first recovery is a full snapshot, whether you
then pass 0 or nothing, with an initial snapshot interval or not. A producer whose list gives no window is not
clamped: any past timestamp is refused, and with an initial snapshot interval a refused point followed by 0 still
starts a timed recovery, until the API rejects the first start and the next request is a full snapshot. Pass 0
to clear the point; for a producer with no window, a full snapshot needs the initial snapshot interval unset.
See [Resuming after a restart](integration-guide.md#resuming-after-a-restart).

### I set the recovery timestamp and it was ignored.

It must be set before `open()`. After it, it is ignored with a warning in the log.

### The log says a snapshot complete is for a request this feed did not ask for.

Another instance of your bookmaker asked for a recovery, and its snapshot complete reached this
feed's queue too. The broker routes a completion by the node id of the request: a feed with no node
id and the message interest `ALL` takes those of every instance, one with a node id takes those of
its node and, with `ALL`, of the instances that have none. The SDK drops them, counts them
(`recovery.unknown_completions` in `getHealth().counters()`) and tells the first once at INFO; the
rest are at DEBUG, as there can be thousands. Nothing is lost. Give each instance its own node id
(`setSDKNodeId`), so that none of them runs without one; see the
[checklist](integration-guide.md#onboarding-checklist). If the INFO line names your node id and you
gave every instance its own, another instance runs with the same node id, which is a fault of the
setup.

### How do I know my node id is right?

It must differ between every instance that runs at the same time against the same account. See the
[checklist](integration-guide.md#onboarding-checklist).

## Replay

### I replayed a match again and got no fixture changes.

See [Replay](integration-guide.md#replay): within an hour the same feed drops fixture changes it
delivered already. Use a new feed, or wait.

### Can a replay session run next to a live one?

No. A replay session is the only session of its `OddsFeed`, as in 0.0.x.
