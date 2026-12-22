# Integration guide

This guide takes a developer who has never used the SDK from the dependency to a running feed
that survives restarts. It describes the 1.0 line. The design behind it is [NEXT.md](../NEXT.md);
where this guide and that file disagree on a technical point, NEXT.md wins, and please tell us.

- [Configuration](configuration.md): every option, its default and its bounds
- [Health and logging](health-and-logging.md): `getHealth()`, the health events, what the SDK logs
- [FAQ](faq.md)
- Upgrading from 0.0.x: the release notes of each 1.0 release list every difference

Contents: [Getting started](#getting-started) - [Sessions and listeners](#sessions-and-listeners) -
[Closing](#closing) - [Resuming after a restart](#resuming-after-a-restart) -
[Onboarding checklist](#onboarding-checklist) - [Delivery guarantees](#delivery-guarantees) -
[Replay](#replay)

## Getting started

### Dependency

The 1.0 line is published to Maven Central as `gg.oddin.oddsfeed:odds-feed`. It needs Java 25. Its
packages are the 0.0.x packages (`com.oddin.oddsfeedsdk...`), so imports do not change.

```xml
<dependency>
  <groupId>gg.oddin.oddsfeed</groupId>
  <artifactId>odds-feed</artifactId>
  <version>1.0.0-rc.4</version>
</dependency>
```

```kotlin
// Gradle
implementation("gg.oddin.oddsfeed:odds-feed:1.0.0-rc.4")
```

Use the newest 1.0 version; `1.0.0-rc.4` is the fourth release candidate. Nothing else is needed
to fetch it: no registry and no token, unlike 0.0.x, which lives on GitHub Packages as
`com.oddin.oddsfeed:odds-feed`.

The SDK logs through SLF4J and nothing else, so put an SLF4J backend (Logback, Log4j 2, ...) on
your class path; without one SLF4J prints a warning and drops every line. The jar is an automatic
module named `gg.oddin.oddsfeed`.

### Configuration

An environment and an access token are required; everything else has a default (see
[Configuration](configuration.md)). `build()` throws `IllegalArgumentException` without either.

```java
OddsFeedConfiguration configuration = OddsFeed.getOddsFeedConfigurationBuilder()
        .selectIntegration()                 // or selectTest(), selectProduction(), with a Region
        .setAccessToken(System.getenv("ODDIN_GG_ODDS_FEED_TOKEN"))
        .setSDKNodeId(1)                     // distinct for every running instance, see the checklist
        .build();
```

`selectIntegration(Region.AP_SOUTHEAST_1)` and the same for `selectTest` and `selectProduction`
pick a region; `selectEnvironment(messagingHost, apiHost)` names the hosts yourself. Your IP
address has to be allowed by Oddin before the API and the broker accept the token.

### Open

```java
OddsFeed oddsFeed = new OddsFeed(globalEventsListener, configuration);

oddsFeed.getSessionBuilder()
        .setMessageInterest(MessageInterest.ALL)
        .setListener(oddsFeedListener)
        .build();

oddsFeed.open();
```

Creating the `OddsFeed` does nothing yet. The feed starts lazily, on the first call of a manager
getter or of `getSessionBuilder()`: it asks the API who you are and which producers there are, and
builds the caches and managers. With the API down that start keeps trying for the startup timeout,
90 seconds by default, and then throws `InitException`; the next call tries again. A client that
wants a quick failure sets a shorter `setStartupTimeout`.

`open()` binds every session's queue, connects to the broker, and starts delivering. It is all or
nothing, and it is one-shot: once it has taken the sessions, a second call throws `InitException`,
whatever came of the first. After a failed `open()` call `close()` and build a new `OddsFeed`.

Build every session before `open()`. After it `build()` and `buildReplay()` throw
`IllegalStateException` (0.0.x returned a session that never received anything).

## Sessions and listeners

A feed has one or more sessions. Each has a message interest (which messages it takes) and a
listener. One session with `MessageInterest.ALL` is the simplest setup. Several sessions can split
the traffic, for example `HI_PRIORITY_ONLY` and `LOW_PRIORITY_ONLY`; `open()` throws
`UnsupportedMessageInterestCombination` for interests that cannot be combined, as 0.0.x did. A
session can also be limited to given matches with `setSpecificEventsOnly`.

Two listeners:

- `OddsFeedListener` receives a session's messages: `onOddsChange`, `onBetStop`,
  `onBetSettlement`, `onRollbackBetSettlement`, `onBetCancel`, `onRollbackBetCancel`,
  `onFixtureChange` and, optionally, `onUnparsableMessage`.
- `GlobalEventsListener` receives what concerns the feed as a whole: `onProducerStatusChange`,
  `onConnectionDown`, `onEventRecoveryCompleted`, and, new in 1.0, optional `default` methods
  such as `onConnectionStateChange`, `onProducerCauseChange`, `onHealthEvent`,
  `onSessionLagChange`, `onSafetyNetEvent`, `onCallbackFailure`, `onFatalError` and `onApiCall`.

A listener written for 0.0.x compiles unchanged: the 1.0 additions are `default` methods.

A third, optional listener, `OddsFeedExtListener`, sees each feed message that decoded, and each API response that decoded, as the
SDK decoded it, and as bytes. A delivery that did not decode (it goes to `onUnparsableMessage`) is not shown, and
an API response is dropped when the events thread is behind past its byte budget or the feed is closing. What it is handed is **read-only**: the SDK goes on using the same objects
and byte arrays after the call (the message's own callback and the caches are built from them), so a client
that changes one, or keeps one to change later, corrupts what the SDK works on. Copy what you need to
change. Each `snapshot_complete` is seen once per session whose queue binds it, which is every
session but a specified-matches one without events (`interest` tells them apart): with a high and a low priority
session a client that counts raw completions counts two per recovery.

Which thread runs what:

- A session's callbacks run on a thread of that session, `oddsfeed-session-<id>`, one message at
  a time and in order. The SDK acknowledges a message to the broker after your callback returns,
  so a slow callback slows only its own session, and only that session's queue on the broker.
- Every `GlobalEventsListener` callback runs on one events thread. A slow one delays the events
  behind it, so do not do slow work, or entity loads from the API, in
  `onProducerStatusChange`.
- Entity getters such as `match.getName(locale)` are synchronous and may call the API when the
  cache is cold, on your thread. See [Configuration](configuration.md) for the eager preload that
  makes them warm.
- A callback that throws is logged and reported to `onCallbackFailure`; the session goes on and
  the message is acknowledged.

The cache is updated before your callback runs, so `match.getStatus()` inside `onOddsChange` reads
the cache's state, which is what the message carried unless the cache turned the message down. The
cache keeps a status that is newer: a message older than the last one its producer wrote for the
match, or more than 20 minutes old by the age the SDK works out, is still delivered to you, but it
writes no status.

## Closing

```java
oddsFeed.close();
```

`close()` can be called at any time, more than once, and from a callback. It stops delivery, tells
every thread to stop, and waits for all of them together for the shutdown timeout, 5 seconds
unless `setShutdownTimeout` says otherwise. A callback still running at the deadline is left to
end on its own thread, and the log says so. After `close()` a feed does not start or open again.

Call `close()` after a failed start or a failed `open()` as well: the events thread and the
watchdog stay until you do. From `open()` to `close()` the feed keeps one non-daemon thread, so a
JVM whose `main` has returned stays up; a feed that is never closed keeps the JVM running.

## Resuming after a restart

Messages the SDK had not finished when your process stopped, or missed while it was down, are
recovered from the API when the feed opens. To ask for only what you missed, instead of a full
snapshot, save each producer's resume point and pass it back on the next start.

- `Producer.getTimestampForRecovery()` returns the resume point as an `Instant`, or null for a full
  recovery. Once the feed is open it is the point the sessions still need: it never runs ahead of
  what your callbacks have finished, and it can lag a little behind. Read it at shutdown, after
  `close()`: it keeps its last value, and `close()` makes it final. It is capped at the producer's
  own clock, so you never save a time in the producer's future. While a session receives the
  producer and it owes a full snapshot (for example after the API rejected a start of a producer with no
  stateful recovery window, or two starts in a row of one with a window, or when a full
  snapshot is asked for again) it is null, a full recovery, until that snapshot completes; with an
  initial snapshot interval it stays the timed point, since 0 would ask only the interval. A
  producer no session receives keeps its point.
- `ProducerManager.setProducerRecoveryFromTimestamp(producerId, epochMillis)` takes it back.
  **Call it before `open()`.** Once `open()` has begun the call is ignored and a warning is logged.
- It throws `IllegalArgumentException` when the point is older than the producer's stateful
  recovery window (`Producer.getStatefulRecoveryWindowInMinutes()`): you were down too long. For a
  producer with a stateful recovery window, once it has refused a point as too old, the producer's
  first recovery is a full snapshot, whether you then pass 0 or nothing, with an initial snapshot
  interval or not. A producer whose list gives no window is not clamped: any past point is refused,
  and with an initial snapshot interval a refused point followed by 0 still starts a timed recovery,
  until the API rejects that start and the next request is a full snapshot. Catch it and pass 0,
  which means no resume point.

```java
var producers = oddsFeed.getProducerManager();   // this starts the feed: it needs the API

// on start, before open()
var all = producers.getAvailableProducers().values();
for (var producer : all) {
    long saved = store.load(producer.getId());   // 0 when nothing was saved
    try {
        producers.setProducerRecoveryFromTimestamp(producer.getId(), saved);
    } catch (IllegalArgumentException tooOld) {
        producers.setProducerRecoveryFromTimestamp(producer.getId(), 0);   // full recovery
    }
}
oddsFeed.open();

// on shutdown
oddsFeed.close();
for (var producer : all) {
    Instant point = producer.getTimestampForRecovery();
    store.save(producer.getId(), point == null ? 0 : point.toEpochMilli());
}
```

Things to know:

- Save the point while the feed runs too, every few seconds or minutes, because a crash gives no
  shutdown to read it in. An older point is safe: it only makes the next recovery bigger.
- Resuming can repeat messages that were processed just before the stop, and misses none while the
  producer's clock only moves forward. Make your handling idempotent.
- The point can go back while the feed runs: while a session is late, it goes back to where that session
  was late from ([a slow listener](#a-slow-listener-and-the-processing-delay)). Do not assume it only
  moves forward: save what you read last, not the largest value you have seen.
- Setting 0 asks for a full recovery. If you also set `setInitialSnapshotRecoveryInterval`, 0 means
  that interval instead: how far back a start with no resume point asks for, unless the setter
  refused a point as too old for a producer with a stateful recovery window, in which case the
  first recovery is a full snapshot regardless. A start is also clamped to the producer's stateful
  recovery window. A producer whose list gives no window is not clamped until the API rejects a
  start of it: after the first rejection it asks for a full snapshot, as a producer with a window
  does after the second in a row; with an initial snapshot interval, a refused point followed by 0
  still starts a timed recovery until that first rejection.
- Every producer starts down after `open()` and comes up when its first recovery completes
  (`onProducerStatusChange`, reason `FIRST_RECOVERY_COMPLETED`).
- 0.0.x accepted the timestamp until a producer's first up, so setting it just after `open()` worked
  there. In 1.0 it must come before.
- 0.0.x reported the last alive as the recovery timestamp, which can run ahead of what was
  processed, so a client that persisted it could lose messages. 1.0 reports the point the sessions
  have processed.

## Onboarding checklist

Before you take the feed to production:

- [ ] **A distinct node id for every running instance.** Set it with `setSDKNodeId`. Node ids
      select node-addressed messages, such as the snapshots of the recoveries an instance asks
      for. Two instances that share one node id cannot be told apart by the SDK, and recovery
      messages meant for one reach the other. An instance with no node id and the message
      interest `ALL` takes the snapshot completes of every other instance of the bookmaker, so it
      can see thousands of them; with a node id it takes those of its node and of the instances
      that have none; any other interest takes those of its own node, or, with no node id, of
      the instances that have none. The SDK drops what it did not ask for, counts it as `recovery.unknown_completions`, and logs the first at INFO, with
      this advice, and the rest at DEBUG. A distinct node id on every instance ends it.
- [ ] **The broker's queue length limit that applies to you.** The SDK does not declare an
      `x-max-length` for its queues; the broker's operator may set one. RabbitMQ counts only ready
      messages toward it, not the unacknowledged ones a session holds under the prefetch, and by
      default drops the oldest ready message of a queue that is over the limit. So the limit is no
      condition on the prefetch, and a limit above the prefetch does not prevent the loss: it decides
      how much backlog a session that falls behind can build before the broker drops its oldest
      messages. The SDK does not see that loss. When a session falls behind enough to be reported as
      delayed, the SDK recovers from where it was late from, once the session is on time again; the
      producer stays down until that recovery completes. A session that is steadily behind by less
      than the maximum inactivity is not reported as delayed, and what the broker drops from its
      queue is not recovered. Each session's queue also takes its own
      copy of a recovery's `snapshot_complete` (an event recovery adds one to every bound queue), and
      in a queue at the limit that copy takes a place and evicts the oldest ready message like any
      newer message does. The recovery still completes once the session takes its copy, so
      `COMPLETED` and the producer's up do not mean that no message was lost to the length limit.
      Ask for the limit that applies to you and keep your listeners fast enough for it.
- [ ] **A memory budget per session.** The broker hands a session at most `prefetch` unacknowledged
      messages. The ones the SDK has queued are at most `maximumMessageSize` each, so they hold at
      most 200 x 1 MiB = 200 MiB by default. But the AMQP client assembles a body, and queues it for the
      session's consumer thread, before the SDK can see its size, and it accepts one of up to
      `max(64 MiB, maximumMessageSize + 1 MiB)` (its inbound limit; the alive channel has the same).
      So the worst case is the prefetch times that limit: 200 x 64 MiB = 12 800 MiB (12.5 GiB) per
      session with the defaults, if the broker sent bodies of that size back to back while the
      session's consumer thread was behind. A body over the maximum is not decoded, is counted, and
      is reported as unparsable; the limit sits above the maximum on purpose, so an oversized
      message is counted instead of closing the connection. The ceiling is not a figure for a feed
      of ordinary messages, which are far smaller, but it is what the settings allow: size the heap for
      all sessions together, and lower `setAmqpPrefetch` (1 to 10 000) to lower it, or ask the broker's
      operator for the largest body it publishes. Each gzip body being decoded adds up to twice
      `maximumMessageSize` on a consumer thread of the connection for the moment it takes.
- [ ] **Your IP address and token allowed by Oddin**, for the API and the broker.
- [ ] **Resume points saved and restored** ([above](#resuming-after-a-restart)).
- [ ] **Listeners that do not block.** A callback holds its session; watch `getHealth()` and
      `onHealthEvent` for a stalled one ([Health and logging](health-and-logging.md)). A session that
      falls more than the maximum inactivity behind takes its producers down until what the broker may
      have dropped meanwhile is recovered ([a slow listener](#a-slow-listener-and-the-processing-delay)).
- [ ] **Metrics and logs.** Export `getHealth().counters()` and keep the SDK's WARN and ERROR
      lines. The access token is the AMQP user name; see [the logging page](health-and-logging.md#logging).
- [ ] **A plan for `close()`.** After a fatal error (`onFatalError`) the client closes the feed
      and builds a new one.

## Delivery guarantees

Delivery is **at most once**. The broker's queues are exclusive and die with their connection, so a
message that was not acknowledged is never redelivered. The SDK acknowledges a message after your
callback returns, which gives backpressure (a slow listener slows its own queue on the broker, not
your heap) but not at-least-once.

The gap is closed by recovery. When a connection or a session's channel is lost, or a session is
reset by the safety net, or a producer goes silent, or a session that fell behind is on time again, the
SDK asks the API for a recovery of what the producer sent since the point the sessions had reached. Recovery messages arrive on the sessions
like any others, and the producer is reported up again once the snapshot is complete. A message
that arrives after `close()` has begun is dropped unacknowledged, and the resume point covers it.

So a correct client treats `onProducerStatusChange` (down and up) as part of the data stream: down
means messages may be missing, and up means they have been recovered.

What is ordered against what, for a client that buffers live messages until the recovery is done:

- The up of `onProducerStatusChange` after a recovery, and `onEventRecoveryCompleted` for an event
  recovery, are called only after **every session has returned from the callback of every message of that
  recovery that it took before the recovery's `snapshot_complete`**. The feed sends a recovery's messages,
  then a `snapshot_complete`. Every session
  that can receive the recovery, the low priority session next to a high priority one included, is bound to
  the `snapshot_complete` too, so each session's queue holds its own copy right behind the recovery's
  messages that queue took. A session hands its copy to the SDK when its thread takes it from the queue,
  which is after the callbacks of every message before it have returned, and the SDK waits for the copy of
  every session that was open and could receive the recovery when it was asked for. So nothing is judged by
  a clock, and nothing is waited for longer than the sessions' own callbacks take: the producer is up, and an
  event recovery completes, when the last session has got to its copy. This holds for what the feed sent
  before the `snapshot_complete`, not for the whole of the request: the feed can publish an ordinary
  `snapshot_complete` when the request's recovery deadline passes, or when part of the request failed,
  while replay of it is still on its way or is missing, and the SDK cannot tell that one from a full one.
  The up, and `onEventRecoveryCompleted`, can then come before a late replay message of the same request. A session bound to the alives alone (a
  specified matches session with no events) is not waited for, as no replay reaches it. Nor is a session opened
  after the request: the recovery that covers what it missed is its own.
- A session that closes, or whose queue is lost (a channel the broker took, a reset of the safety net), leaves
  the wait: a closed session delivers nothing more, and the recoveries of a producer that waited for a lost
  queue's copy are given up and asked for again. An event recovery that waited for it is not: it ends as `FAILED`,
  and the client asks for the event again if it still needs it. A `snapshot_complete` that a full queue refuses
  counts as that queue's loss.
- A slow callback keeps the completion back for as long as it runs, within the recovery's deadline: a request
  whose snapshot complete the SDK has not seen from a session it still waits for, nor anything of the request on
  that session's queue, for five minutes (the snapshot complete timeout, as for any recovery) times out, as does
  one that runs past the maximum recovery time (`setMaxRecoveryExecutionMinutes`). A recovery of a producer is
  then asked for again; an event recovery ends as `TIMED_OUT` and is not asked for again. A session that keeps
  taking messages, or tells the SDK it dropped one while the producer is disabled, is a sign of life and puts the
  deadline off. The deadline is what ends the
  wait for a copy the broker dropped: a queue that is longer than its length limit loses its oldest messages
  without telling anyone.
- The status of an event recovery (`getEventRecoveryStatus`) reads completed, and `onEventRecoveryCompleted` is
  queued for the events thread, at the same moment: when the last awaited copy has been taken. Neither is
  before it. The status is set first and the callback is delivered afterwards, on the events thread, so a status
  that reads completed does not say the callback has run: it may still wait behind other events, or behind a
  callback of yours that is running, and an ended status is forgotten five minutes after it ended, whether or not
  the callback has run. Use the callback, not the status, as the sign that it ran.
- The producer's coming up is not told while the client has it disabled. The sessions drop what a disabled
  producer sends, and tell the SDK so with the first message of a recovery they drop and with each copy of the
  `snapshot_complete`, after the callback they were running returned. An event recovery waits for each session
  to get through what it queued, and a session that dropped part of the replay has not delivered it: the recovery
  completes (`COMPLETED`, and `onEventRecoveryCompleted` is called) only when at least one session that dropped
  nothing has taken its copy. When every session it waited for dropped part of the replay, it ends as `FAILED`
  once the last of them has taken its copy, and `onEventRecoveryCompleted` is not called: read its end with
  `getEventRecoveryStatus`, and do not wait for the callback.
- `onEventRecoveryCompleted` is never dropped for a full events queue: it is queued whatever the queue
  holds, after the events reported before it. The producer's status is never dropped either, but a
  newer status replaces one still queued.
- The completions waiting are bounded, so that a global listener that falls behind does not make the SDK
  queue them without end. From the request until the listener's callback is taken from the events
  queue, an event recovery counts against a limit of 1024 across all producers (those in flight,
  including those waiting for a session's copy, and those queued for the listener). A request made when the
  limit is reached is refused with a null request id, as one past the per-producer limit is; every
  completion of an accepted request is heard. A request that times out or fails, after the caller has its id,
  produces no callback: read its end with `getEventRecoveryStatus`, and do not wait for a callback to flush
  what a client buffers.
- Nothing is ordered between sessions, or between the messages of one session and callbacks of the
  global listener beyond that: a live message another session takes meanwhile may be heard before or
  after the up.

Fixture changes are the one place the SDK drops a message itself: the same change (producer, event
id and change timestamp) is delivered once per feed, whichever session it comes in, for as long as
the feed remembers it: an hour, and no more than 100 000 changes at a time. A change forgotten for
room before its hour is up is delivered again if it comes again (`caches.dedup_evictions` in
`getHealth().counters()` counts them), so handle a repeated fixture change as harmless.

## A slow listener and the processing delay

A producer is **delayed** for a session when the session takes one of its messages, or an alive, more
than the maximum inactivity (20 s by default, `setMaxInactivitySeconds`) after the producer generated it,
or takes nothing for that long while the producer's alives say it sends. Then the producer is down, with
`onProducerStatusChange` reason `PROCESSING_QUEUE_DELAY_VIOLATION` and `ProducerStatus.isDelayed()` true,
as in 0.0.x.

What 1.0 adds is what happens when the session is on time again. While it fell behind, the broker may have
dropped the oldest messages of its queue, if the operator set a queue length limit (the
[checklist](#onboarding-checklist) item on the broker's queue length limit), and nothing tells the
session. So the SDK asks for a recovery from where the session was late from, and **the producer stays
down until that recovery completes**; it is then up again, reason `RETURNED_FROM_INACTIVITY`. The usual
rule holds: down means messages may be missing, up means they have been recovered. Three things are new
for a client that watched 0.0.x:

- The producer comes up later than the delay itself, by the time the recovery takes, and
  `getTimestampForRecovery()` goes back to where the session was late from while it is late
  ([resuming](#resuming-after-a-restart)).
- At most one such recovery is asked for per producer in three times the maximum inactivity (a minute by
  default), whatever became of the last, so a listener that keeps slowing down and recovering costs one
  recovery in that time, not one per spell. It goes to every session that receives the producer, so it
  also waits until none of them is late: one recovery then covers them all.
- `ProducerStatus.isDelayed()` turns false at the cause level only: `onProducerCauseChange` hears
  `delayed()` false once every session is on time, while the producer is still down for the recovery.
  `onProducerStatusChange` is not called for it, as in 0.0.x, and `getProducerStatus()` gives the status
  that callback was last told, so it reads delayed until the recovery completes.

The time a session spends on the messages of a recovery's own replay does not count as delay, up to a
second for each replayed message, measured to the end of your callback: a recovery's snapshot, which your
listener works through at its own speed, is no delay by itself, and a delay that was only that asks for no
recovery. A listener that needs much more than a second for one replayed message is counted as slow for the
rest.

**To avoid it, keep listeners fast.** The callback of a session is a place to hand the message on, not to
work: put it on a queue of your own and return, and do the slow work (a database, a call to your own
services) on your own threads, with your own bound. Preload the entities your callbacks read, since a
getter on a cold cache calls the API on your thread
([the FAQ](faq.md#matchgetname-is-slow-inside-my-callback)). Watch `getHealth()` for a session that lags.

What is not covered:

- A session steadily behind by less than the maximum inactivity is not late, so what the broker drops from
  it is not recovered or noticed. Keep the broker's queue length limit larger than the backlog your slowest
  listener can build in that time.
- A replay larger than the queue's length limit and the prefetch together is cut by the broker as it is
  sent, and no recovery refills that.

## Replay

A replay session plays events the API recorded. It is the only session of its `OddsFeed`: build
it instead of live sessions, on a feed of its own. A replay feed runs no recovery and accepts none.

```java
oddsFeed.getSessionBuilder()
        .setListener(listener)
        .buildReplay();

oddsFeed.open();

var replay = oddsFeed.getReplayManager();
replay.addSportEvent(URN.parse("od:match:1"));
replay.play();                     // or play(speed, maxDelayInMs)

// ...
replay.stop();                     // stop playing
replay.clear();                    // stop and empty the list
```

`getReplayStatus()` tells what the replay server is doing.

**Replaying the same events again on the same feed within an hour delivers their fixture changes
only the first time.** The SDK drops a fixture change it has delivered already, and it keys that
on producer, event id and the change's timestamp, which a replayed event repeats. The dropped
ones are counted in `getHealth()` (`session.<id>.repeated_fixture_changes`), and 0.0.x does the
same. Odds changes, settlements and the rest are not affected. To see the fixture changes of a
replay again, close the feed and open a new one, or wait for the hour to pass.

A replay's messages are old by design: they write the caches in the order they come, and the safety
net is off for a replay session. As in 0.0.x, a field a new run leaves out keeps the earlier run's
value until a message of the new run replaces it.
