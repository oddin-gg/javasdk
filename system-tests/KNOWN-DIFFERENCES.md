# Known differences between 0.0.x and 1.0

The system tests run unchanged against the old 0.0.x SDK and the new 1.0 SDK. Where 0.0.x
behaves in a way 1.0 changes on purpose, or has a bug the 1.0 design fixes, the tests do not
assert the old behaviour as if it were the contract. They list it here and pin it with
`KnownDifference` (in `src/test/java/.../support`):

```java
KnownDifference.EVENT_RECOVERY_NOT_REPORTED.expect(
    () -> /* what 0.0.x does */,
    () -> /* what 1.0 does */);
```

Only the expectation for the SDK under test runs. The line comes from the `sdk.version` the
build resolved, checked against the jar the SDK was loaded from. The 0.0.x run proves the
scenario observes what it claims to; the 1.0 run checks the new behaviour. Where this list says
"To be decided", the scenario uses `expectLegacy` instead: it checks 0.0.x and, on 1.x, skips the
rest of the scenario with the entry's id as the reason, until someone decides and writes the 1.0
expectation.

The differences are listed, not fixed: 0.0.x stays as it is. They are behaviour the system tests
found; the API-level differences 1.0 accepts are in NEXT.md, section 3. `KnownDifferenceListTest`
keeps this file and the code in step: every `KnownDifference` has an entry here, every entry that
names a test has a `KnownDifference`, the named tests exist, and "To be decided" here matches the
code.

Each entry says what 0.0.x does, what 1.0 does and where NEXT.md says so, why it matters, which
test pins it, and whether it was found by a test against 0.0.56 or by reading the 0.0.56 source.
The 0.0.x side is that of 0.0.61, the release the system tests run against; where an older 0.0.x
release behaved otherwise, the entry says so.

## Scenarios only 1.0 has

A `KnownDifference` is for behaviour both lines have and handle differently: the scenario runs on
both, with an expectation for each. Behaviour only 1.0 has - a feed's health, which 0.0.x cannot
report - is no difference to list: there is nothing 0.0.x does to pin, and a scenario that calls
API 0.0.x lacks does not even compile against it. Such a scenario is a class of its own, in the
package `systemtests.next`, annotated `@NextOnly` (in `support`, which tags it `next-only`). The
`legacy-sdk` profile of `pom.xml` leaves the package out of the compilation and the tag out of
surefire and failsafe, so the 0.0.x run never sees it, and `build.sh <worktree> next` and the CI job
against 1.0 run it with every other scenario. `NextOnlyGuardTest` fails if a class of the group is
not tagged, if a tagged class is outside the package, or if the POM stops leaving the group out of
the 0.0.x run; it also fails if the group is empty. To run these scenarios alone against 1.0, add
`-Dgroups=next-only`. A scenario that is mostly shared and differs in one step stays a shared class
with a `KnownDifference`.

## KD-1 An event recovery is never reported complete

- **0.0.x:** `onEventRecoveryCompleted` is never called. The event recovery request goes out with
  the id `initiateEventOddsMessagesRecovery` returns, and the snapshot complete carrying that id
  arrives, but 0.0.x counts it only on sessions that are neither live-only nor prematch-only,
  while completing an event recovery needs a live-only or prematch-only snapshot complete for each
  of the producer's scopes. By the source, the one exception is a producer listed `live|prematch`:
  KD-18 leaves it with no scope, so it needs none, and on such a session its event recovery
  completes.
- **1.0:** Called once the snapshot complete of the request has been seen. Recovery completion is
  one of the events-dispatcher callbacks (NEXT.md section 4, Threads). An event recovery completes
  as a producer's does: once every session that receives the producer and takes snapshot
  completions has seen its snapshot complete (KD-37; section 4, Recovery and producers).
- **Why:** A client that asks for an event recovery cannot tell when it is done.
- **Pinned by:** `ProducerStatusScenarioIT.theSnapshotCompleteOfAnEventRecoveryCompletesIt`
- **Found:** by test against 0.0.56, and in the source (`validateEventSnapshotComplete`).

## KD-2 A producer that is still down reports nothing when an alive says it is unsubscribed

- **0.0.x:** Every producer starts down. An alive with `subscribed="0"` for a producer that is
  down changes neither the down flag nor the reason, so `onProducerStatusChange` is not called.
  The SDK does ask for a recovery.
- **1.0:** As 0.0.x. Every producer starts down, and the status callback fires only when the
  down flag or the public reason changes, so it is not called here; the recovery is asked for.
  The cause changes, to unsubscribed, and `onProducerCauseChange`, which 1.0 adds, hears it
  with the cause `UNSUBSCRIBED` (NEXT.md section 4, Recovery and producers).
- **Why:** A client waiting for a first status event after `open()` sees none; the choice was
  made on purpose, to keep 0.0.x's callback as clients know it.
- **Pinned by:** `ProducerRecoveryScenarioIT.anUnsubscribedAliveForAProducerStillDownIsNotReported`
- **Found:** by test against 0.0.56.

## KD-3 A producer the producer list does not have is made up

- **0.0.x:** A message from such a producer is dropped with only a warning in the log, "Creating
  unknown producer: 7". `ProducerManager.getProducer(7)` returns a made-up producer named
  "unknown", described as "unknown producer" - and, by the source, enabled and in both scopes.
- **1.0:** "Unknown producer ids are an error, not a fabricated producer" (section 4, Recovery and
  producers). The message is still not delivered; `getProducer` for an unknown id returns null,
  as its signature allows (ticket 23). The other `ProducerManager` methods keep 0.0.x's answers for
  it: not enabled, down, and setters that change nothing.
- **Why:** A made-up producer hides a wrong id or a producer list the SDK did not load.
- **Pinned by:** `ProducerRecoveryScenarioIT.aMessageFromAnUnknownProducerIsNotDelivered`
- **Found:** by test against 0.0.56.

## KD-4 A fixture change starts at 1 January 1970

- **0.0.x:** `FixtureChange.getStartTime()` returns `new Date(0)`. The feed schema has no
  `start_time` on `fixture_change`, and 0.0.x reads the absent attribute as 0.
- **1.0:** Returns null and is deprecated: getters for attributes the feed never sends stay,
  deprecated, and return null (NEXT.md section 3, difference 3).
- **Why:** 1970 reads as a real date.
- **Pinned by:** `FeedMessageScenarioIT.aFixtureChangeReachesOnFixtureChange`
- **Found:** by test against 0.0.56.

## KD-5 A cancelled market's void reason is always null

- **0.0.x:** `MarketCancel.getVoidReason()` always returns null. It is deprecated in favour of
  `getVoidReasonId()` and `getVoidReasonParams()`, which work, although the market carries
  `void_reason` too - it is in the schema and in the bet cancel fixture.
- **1.0:** Returns the `void_reason` the market carries, null when it carries none (ticket 22).
  Difference 3 in NEXT.md section 3 covers attributes the feed never sends; `void_reason` is one
  it sends.
- **Why:** A client still on the deprecated getter gets nothing.
- **Pinned by:** `FeedMessageScenarioIT.aBetCancelReachesOnBetCancelWithItsWindowAndVoidReasons`
- **Found:** by test against 0.0.56, and in the source (`MarketCancelImpl`).

## KD-6 Bet stop groups separated by a pipe are not split

- **0.0.x:** Kotlin's `split("\\|")` takes its argument literally, so it splits on the two
  characters `\|`, not on `|`. A bet stop with `groups="winner|handicap"` has one group,
  `winner|handicap`. The same split leaves a producer in both scopes with none (KD-18).
- **1.0:** The groups are split on the pipe, as the schema documents them: `winner|handicap` is
  two groups, `winner` and `handicap`. The bet stop groups come with the message factory
  (ticket 22).
- **Why:** A client matching bet stop groups one by one never matches.
- **Pinned by:** `FeedMessageScenarioIT.aBetStopForSeveralGroupsNamesEach`
- **Found:** by test against 0.0.56.

## KD-7 The producer watchdog first runs a minute after open

- **0.0.x:** The recovery watchdog runs first 60 s after `open()`, then every 10 s. Its first run
  reports every producer without an alive in the last 20 s down with `ALIVE_INTERVAL_VIOLATION`,
  including producers that were never up. The processing-delay check waits the same minute: a
  producer processed late during its first recovery goes up with `FIRST_RECOVERY_COMPLETED`, is
  taken down by the next run, and comes back with `RETURNED_FROM_INACTIVITY`.
- **1.0:** The checks run every second from the start of the recovery actor, just before the
  connection opens, so a producer without an alive for longer than the maximum inactivity, 20 s
  unless the builder's `setMaxInactivitySeconds`, new in 1.0, sets it, is reported down with
  `ALIVE_INTERVAL_VIOLATION` just past it, one never up included. There is no minute of grace for the processing delay either: a producer processed late
  during its first recovery stays down, now with `PROCESSING_QUEUE_DELAY_VIOLATION`, and comes up
  with `FIRST_RECOVERY_COMPLETED` once its messages are on time and the recovery of what the delay may
  have dropped, if one is due, has completed (KD-47; NEXT.md section 4, Recovery and producers).
- **Why:** Any scenario longer than a minute sees these status changes on top of what it drives;
  `ReconnectScenarioIT` stays under the minute because of it. A client hears of a silent producer
  20 s after `open()` rather than 60 s.
- **Pinned by:** none; a minute-long scenario in every run is not worth it.
- **Found:** by reading the source (`RecoveryManagerImpl.open`, `timerTick`), and seen once in a
  scenario, not kept, that opened the feed and waited 75 s: both producers reported down with
  `ALIVE_INTERVAL_VIOLATION` 60 s after `open()`, neither of them ever up.

KD-8, a replay session next to a live one, was withdrawn: 0.0.x refuses that setup and 1.0 keeps
refusing it, so it is no difference (NEXT.md section 13, 2026-09-28).

## KD-9 A callback that throws is reported as an unparsable message

- **0.0.x:** Logs "Failed to process message" and hands the same message to
  `onUnparsableMessage`, as if the feed had sent something it could not read. The session goes
  on. The same catch hands it a message the SDK itself failed on after decoding it: a cache write
  that threw, an event type in the routing key it does not know, an id that is not a URN.
- **1.0:** The exception is caught, counted and reported through the listener-exception hook on
  the global listener, `onCallbackFailure`, flagged as coming from client code. A failure of the
  SDK's own after the decode, in the cache write or the build, goes to the same hook, flagged as
  the SDK's, and reaches no session callback. The unparsable callback is only for a message that
  did not decode, was over the maximum message size (KD-41), or is a message of an event that
  names no event id, no usable event in its routing key, or another event in its routing key than
  in its body (the callback and the caches would not be for one event), which also reach the hook
  (section 4, Delivery).
- **Why:** A client bug shows up as a feed problem. A client that counts unparsable messages to
  see the SDK's own failures hears of them on the global listener instead.
- **Pinned by:** `ThrowingCallbackScenarioIT.aCallbackThatThrowsDoesNotStopTheSession`
- **Found:** by test against 0.0.56.

KD-10, a collection that cannot load being null under `CATCH` where 0.0.x had it empty, was
withdrawn: 1.0 keeps 0.0.x's answer. A match's competitors are none, and so are the lists 0.0.x
answered an outage with, under either strategy (NEXT.md section 3, Behaviour that stays).
`ExceptionStrategyScenarioIT.underCatchAGetterTheApiCannotServeReturnsNull` checks it on both lines.

## KD-11 A recovery request the API refused is asked for again only after five minutes

- **0.0.x:** When the API refuses the recovery request, the recovery stays marked as started.
  Nothing of it arrives, so it is lost for 0.0.58's five-minute rule (KD-25): the first alive
  more than five minutes after the request asks for another, and so on every five minutes while
  the API refuses, with no backoff and no cap. The producer stays down meanwhile. 0.0.57 and
  older asked again only once the maximum recovery time, 360 minutes by default, had passed.
- **1.0:** Re-issued with backoff, at most three times in a row, re-armed after ten minutes or
  when an alive arrives after a gap (section 4, Recovery and producers). The test keeps the API
  down through the HTTP client's own attempts of the first request, which carry its request id,
  and allows 30 s for a request with a new one.
- **Why:** A short API outage at the wrong moment keeps a producer down for five minutes on
  0.0.58, for hours on 0.0.57 and older.
- **Pinned by:** `RestOutageScenarioIT.aRecoveryRequestTheApiRefusedIsAskedForAgain`, with the whole API
  down, and `RecoveryRefusalScenarioIT.aProducersRecoveryRefusedTwiceIsAskedForAgainAndTheProducerComesUpOnceItIsAccepted`,
  with the API refusing the one request
- **Found:** by test against 0.0.56.

## KD-12 A reconnect does not lead to a recovery

- **0.0.x:** After the AMQP client reconnects, a producer that was up stays up and its alives do
  not lead to a recovery, so what was sent while the connection was down is not recovered -
  unless the watchdog (KD-7) takes the producer down first.
- **1.0:** "Exclusive queues are always re-declared; whatever the broker buffered for the old
  queue is gone, and recovery covers it" (section 4, Connection). The test expects the producer
  to go down, another recovery request after the reconnect, starting where the session had got to
  before the connection went, and the producer back up once that recovery completes. An outage
  longer than the maximum inactivity tells a producer down twice: with `OTHER` as the connection
  goes, its cause `CONNECTION_LOST`, then with `ALIVE_INTERVAL_VIOLATION` once 20 s have passed
  since its last alive.
- **Why:** Messages lost with the old queue stay lost.
- **Pinned by:** `ReconnectScenarioIT.afterAReconnectMessagesFlowAgainAndTheGapIsRecovered`
- **Found:** by test against 0.0.56.

## KD-13 An older message overwrites the status of a newer one

- **0.0.x:** An odds change stamped earlier than one already handled writes its match status -
  scores, status - over the newer one's.
- **1.0:** "A message from the same producer with an older timestamp does not write feed-owned
  fields. It is still built and delivered" (section 4, Caches and loaders, Ownership and
  ordering). A replay session's messages write in the order they come, as on 0.0.x: a match
  played again repeats the timestamps of its last run. A stamp in the producer's
  future - a component's fast clock - does not hold the correct messages that follow back for
  long: one that is older than the watermark, was received after every message that wrote before
  it, was generated before it by an amount that, with the time since the latest receipt of a write before it, is more than
  30 seconds, is itself timely (its age by
  the producer's alives at most 10 seconds), and is not older than the update the status had
  before the bad stamp raised it, writes, and the watermark goes down to its stamp. A
  stamp ahead by less than those 30 seconds still holds the following updates back until the
  stamps catch up, at most that long, and they are still delivered; of two stamps ahead, the one
  received last writes when the same rule holds for it, and with the stamps closer than
  the margin the first stays in charge until they catch up. Both numbers are settings (`setFutureStampMargin`,
  `setTimelyMessageAge`). A message that answers a recovery request never takes the status over
  this way: a recovery must not move the live state back, and the next live message repairs a
  bad stamp. 0.0.x wrote every one. As on 0.0.x, a winner or a score the new
  run leaves out keeps the last run's value until a message replaces it; so do period scores and
  whether a scoreboard is available, which 0.0.x emptied and set false (KD-39).
- **Why:** Out-of-order delivery turns a score back.
- **Pinned by:** `StaleFeedScenarioIT.anOlderMessageDoesNotReplaceTheStatusOfANewerOne`
- **Found:** by test against 0.0.56.

## KD-14 A message from half an hour ago writes the status as current

- **0.0.x:** An odds change stamped 30 minutes ago writes its match status as if it were current.
- **1.0:** "A feed message whose corrected age exceeds the same 20 minutes does not write
  feed-owned fields either. A message that old is a delayed backlog message, and REST has since
  taken over. It is still delivered" (section 4, Caches and loaders); the status comes from the
  match summary.
- **Why:** A backlog replaces fresher state with old.
- **Pinned by:** `StaleFeedScenarioIT.aMessageFromHalfAnHourAgoIsStillDelivered`
- **Found:** by test against 0.0.56.

## KD-15 Closing a feed that failed to start logs an error

- **0.0.x:** `close()` on a feed whose start failed before the bookmaker details loaded logs
  "Failed to close" at ERROR, with a provisioning error for "missing bookmaker detail": the timer
  it shuts down is only created at that point and needs the bookmaker details. By the source,
  what `close()` releases after the timer - the caches and the API client - is left as it is.
- **1.0:** A failed start keeps nothing, and the next call on the same feed starts it again
  (KD-36). A failed `open()` closes whatever it created, and the feed cannot be opened again
  (KD-34): the client's exit is then `close()` and a new `OddsFeed` (section 4, Connection, and
  section 3, Behaviour that stays). A failed start has released what it built, so that `close()`
  has nothing to release and logs nothing; the test expects nothing logged by it.
- **Why:** Closing after a failure is what clients are told to do; it should not look like a
  second failure.
- **Pinned by:** `StartupScenarioIT.withTheApiDownTheFeedDoesNotStart`
- **Found:** by test against 0.0.56.

## KD-16 A login the broker refuses escapes as the AMQP client's own exception

- **0.0.x:** `open()` throws the AMQP client's `com.rabbitmq.client.AuthenticationFailureException`,
  not an SDK exception; its message carries the broker's `ACCESS_REFUSED`. The SDK tries once and
  does not retry. That is when the client built no `SYSTEM_ALIVE_ONLY` session, as the test: the
  SDK's own alive session opens first, outside the catch of the sessions' opens. With one, `open()`
  throws `InitException("Failed to init feed")` with the AMQP client's exception as its cause. A
  broker that cannot be reached fails the same way: the AMQP client's `IOException` itself, or
  wrapped as above.
- **1.0:** `open()` throws the SDK's `InitException`, saying the broker refused the login or the
  virtual host, or could not be reached (ticket 21). Its cause is a copy of the AMQP client's
  exception, not the exception itself: an `IOException` whose message names the original class
  and carries the broker's reason, with the access token taken out of both messages, so
  `getCause() instanceof AuthenticationFailureException` no longer matches. It tries once:
  `open()` is all or nothing. Once the feed is open, refusals while reconnecting end it only once
  at least three have gone on for a whole minute with no connection in between, with a fatal event.
- **Why:** A client catching the SDK's exceptions misses this one.
- **Pinned by:** `StartupScenarioIT.aTokenTheBrokerRefusesStopsTheStart`
- **Found:** by test against 0.0.56.

## KD-17 Nothing acts on a feed that is far behind

- **0.0.x:** No safety net: a backlog of old messages is processed one by one. The watchdog can
  mark the producer down with `PROCESSING_QUEUE_DELAY_VIOLATION` (from its first run, KD-7), but
  that asks for no recovery; the producer comes back up once messages are on time again.
- **1.0:** The stale-message safety net (section 4, Recovery and producers): when the age of live
  messages from a producer stays above a limit, two minutes unless set, for a window, one minute
  unless set, a recovery from the oldest checkpoint, then the session's channel is replaced; capped
  at three resets per session per ten-minute cool-down, then the session is marked lagging. A reset
  tells the producer down with `PROCESSING_QUEUE_DELAY_VIOLATION`, its cause `SAFETY_NET_RESET`.
  The builder's `setStaleMessageLimit` and `setStaleMessageWindow`, new in 1.0, set the limit and
  the window. A session late by less than that is recovered too, once it is on time again (KD-47).
- **Why:** Past a point one snapshot is cheaper than working through the backlog.
- **Pinned by:** `StaleFeedScenarioIT.aSessionFarBehindHasItsChannelReplaced`: producer 1's live
  messages a minute behind for three seconds. On 1.0 the scenario sets the limit to 30 seconds and
  the window to one, by reflection, so only the options make the net act; it sees the net's
  recovery request and the session's new queue. On 0.0.x, which has neither setter, it sees every
  message delivered, no second recovery request and the same queue; the watchdog's delay check
  does not run within the scenario (KD-7). The recovery machine's unit tests (`SafetyNetTest`)
  cover the rest of the rule.
- **Found:** by reading the source (`RecoveryManagerImpl.timerTick`, `systemSessionAliveReceived`).

## KD-18 A producer listed in both scopes has none

- **0.0.x:** The producer list names a producer's scopes as `live|prematch`, and the same literal
  split as in KD-6 leaves such a producer with no scope at all - so, by the source, a live-only or
  prematch-only session never enables it and drops its messages.
- **1.0:** The scopes are split: a producer listed as `live|prematch` has both (ticket 23).
- **Why:** A producer with no scope is lost to every session that names one.
- **Pinned by:** `ProducerRecoveryScenarioIT.aProducerListedWithBothScopesHasBoth`
- **Found:** by test against 0.0.56; the effect on sessions by reading the source
  (`MessageInterest`).

## KD-19 The feed's broker connection trusted any certificate up to 0.0.58

- **0.0.x:** Up to 0.0.58 the AMQP connection is made with `useSslProtocol()` and no trust of its
  own, which in the client 0.0.x uses accepts any certificate and checks no host name. Since 0.0.59
  the certificate is checked against the JVM's default trust (`SSLContext.getDefault()`, so the
  default store or the one `javax.net.ssl.trustStore` names) and the host name against the
  certificate. It has no setting for another context: a client behind a proxy that inspects TLS
  adds the proxy's CA to the JVM's trust.
- **1.0:** The same check, as 0.0.59 makes it (ticket 21). A client with a truststore of its own, or
  behind a proxy that inspects TLS, may give its own context with
  `OddsFeedConfigurationBuilder.setMessagingSslContext`, which 0.0.59 has no equivalent of. A
  broker that fails the check fails `open()` with an `InitException` saying it could not be
  trusted.
- **Why:** Over a connection that trusts any certificate, anyone on the path can take the login,
  whose user name is the access token. Only a client on 0.0.58 or older, which the system tests no
  longer run against, is still open to it.
- **Pinned by:** none; the fake broker's certificate is trusted by the JVM default in every test, so
  both lines connect. `AmqpTransportTest` has the 1.0 checks of an untrusted certificate and of a
  host name the certificate does not name; the system tests have no scenario with a broker either
  line must refuse.
- **Found:** by reading the source (`AMQPConnectionProvider`).

## KD-20 Home and away are taken by position, and only for a classic match

- **0.0.x:** `Match.getHomeCompetitor()` is the first competitor the API lists and
  `getAwayCompetitor()` the second, whatever their `qualifier`. For a match whose `sport_format`
  is not `classic` - `esports`, which the API's fixtures carry, reads as `UNKNOWN` - or that does
  not have exactly two competitors, both throw an `IllegalArgumentException` under `THROW` and
  return null under `CATCH`.
- **1.0:** Home is the competitor qualified `home` and away the one qualified `away`, in whatever
  order the API lists them, for any format but a race (ticket 20). `getSportFormat()` still reads
  `esports` as `UNKNOWN`. A race, or a match without one competitor of each qualifier, has neither,
  and both return null under either strategy: there is nothing that failed to load. A market or
  outcome name that names home or away is filled in for an esports match too, where 0.0.x's
  getter threw under `THROW` and the name with it.
- **Why:** A summary listing away first swaps the teams, and every esports match has no home or
  away at all.
- **Pinned by:** none; the fixtures the system tests use list home first, as a classic match.
- **Found:** by reading the source (`MatchImpl.homeAwayCompetitor`).

## KD-21 The feed's winner is dropped

- **0.0.x:** The `winner_id` an `odds_change` carries in its `sport_event_status` is dropped: the
  0.0.x binding of that element has no such attribute. `MatchStatus.getWinnerId()` is the match
  summary's: taken from a summary loaded for any reason, and loaded for the status only once it
  has gone 20 minutes without a write. A settlement right after the closing odds change reads no
  winner for a match whose summary was loaded before it ended.
- **1.0:** The winner is in the live state with the other feed-owned fields (NEXT.md section 4,
  Caches and loaders, Ownership and ordering). A message that carries one writes it, and a message
  without one keeps it. The summary retracts it once the feed has been quiet for the match status
  age; while the feed is live, a summary's winner fills one the feed has not sent. The Go and .NET
  SDKs take the feed's winner too.
- **Why:** A client that settles bets on the winner gets it with the settlement, not 20 minutes
  later.
- **Pinned by:** `MatchStatusScenarioIT.aSettlementRightAfterTheClosingOddsChangeReadsTheFeedsWinner`
- **Found:** by test against 0.0.57, and in the source (`MatchStatusCache.applyFeedSnapshot`,
  `OFSportEventStatus`).

## KD-22 A getter of several locales fails when one of them cannot load

- **0.0.x:** An entity read in several locales loads each one it does not hold, skips one
  that fails, and answers from the others: a match in English and German, with the German
  summary failing, still has its scheduled time and its English name, and a match status
  description is the one of the locales it holds.
- **1.0:** The locales load side by side, and a getter of every locale fails as a whole when
  one fails: an `ItemNotFoundException` under `THROW`, null under `CATCH`. A match status
  description is null (NEXT.md section 3, Behaviour that stays: never a partial collection). A
  getter of one locale reads that locale only. When that locale fails while another is held, 0.0.x
  returned null, even under `THROW`: it fell back to the held locale's entry, which has no value
  in the asked one. 1.0 throws an `ItemNotFoundException` under `THROW`, and returns null under
  `CATCH`.
- **Why:** An answer from part of the locales reads as complete.
- **Pinned by:** none; the system tests read every entity in one locale, but the unit tests
  pin it (`MatchViewTest`, `ProfileViewsTest`, `StatusDescriptionsTest`).
- **Found:** by reading the source (`Cache.loadFromCache`, `LocalizedStaticDataCache.get`).

## KD-23 Closing the feed is reported as the connection down

- **0.0.x:** `onConnectionDown` is called whenever the AMQP connection shuts down, also when the
  client's own `close()` shuts it: the SDK's shutdown listener does not look at who closed it.
- **1.0:** Called for a connection lost, not one the feed closed: "No duplicate 'down' on a normal
  close" (NEXT.md section 4, Connection). The events dispatcher calls it when the transport reports
  a loss, which it does not on `close()` (ticket 22).
- **Why:** A client that alerts on a lost connection alerts on every shutdown and every deploy.
- **Pinned by:** `ReconnectScenarioIT.closingTheFeedIsNotReportedAsTheConnectionDown`
- **Found:** in the source (`AMQPConnectionProvider`, `addShutdownListener`), and by test against
  0.0.57.

## KD-24 American odds from 2 are the decimal odds less 100

- **0.0.x:** `OutcomeOdds.getOdds(OddsDisplayType.AMERICAN)` gives the decimal odds less 100 for
  odds of 2 and over: 2.5 reads -97.5. Under 2 it gives `-100 / (odds - 1)`, which is right; 1 reads
  null, NaN reads NaN, and odds under 1 read as a positive number.
- **1.0:** The moneyline odds, as the Go SDK gives them: `(odds - 1) * 100` from 2 (2.5 reads 150),
  `-100 / (odds - 1)` under 2, and null for odds of 1 or less or not finite, which have no American
  odds (ticket 22).
- **Why:** Every American price of an underdog is wrong, and negative where it should be positive.
- **Pinned by:** `OddsChangeScenarioIT.americanOddsAreMoneylineOdds`
- **Found:** in the source (`OutcomeOddsImpl.convertOdds`, which subtracts `1.0 * 100`), and by test
  against 0.0.57.

## KD-25 A lost snapshot complete is given up only at an alive, and asked for again without backoff

- **0.0.x:** Since 0.0.58, a recovery whose `snapshot_complete` never arrives is given up once
  five minutes have passed since the request, or since the last message a session took that
  carries the request's id or was generated before the request. The check runs only when an alive
  arrives on the SDK's alive channel, and the recovery is asked for again at once, with a new
  request id and no backoff. 0.0.57 and older asked again only once the maximum recovery time had
  passed, 360 minutes with no setter, and the producer stayed down meanwhile; the .NET SDK does the
  same, with a setter.
- **1.0:** A producer's recovery waits five minutes at most for its `snapshot_complete`, counted
  from the request, or from the last message of its snapshot, or message or alive sent before the
  request, or of an earlier recovery of the producer that failed or was given up, that a session
  awaiting it took; an event recovery's snapshot message counts only when that event recovery was
  asked for first. The deadline is checked every second. Then it is asked for again with backoff,
  as one the API refused (KD-11). The maximum recovery time still bounds a recovery that keeps
  coming, and event recoveries (NEXT.md section 4, Recovery and producers): 360 minutes unless the
  builder's `setMaxRecoveryExecutionMinutes`, new in 1.0, sets more; it refuses less. 0.0.x's public
  configuration constructor still takes any value, as 0.0.x did.
- **Why:** The Go SDK saw a `snapshot_complete` that never arrived on a bound, consuming queue;
  until the recovery is given up, the client drops or buffers the producer's live feed. Against
  0.0.58 the five minutes are the same; a recovery is given up up to an alive interval later
  there, asked for again sooner, and kept waiting by less of the traffic before it.
- **Pinned by:** none in the system tests; the fake feed cannot lose one message of a recovery,
  and a scenario of five minutes is not worth it. The recovery actor's unit tests pin the
  deadline.
- **Found:** by reading the source (`RecoveryManagerImpl.systemSessionAliveReceived`), after the
  Go SDK's unmerged fix for it; 0.0.58 has the five minutes too, and the source of that release
  (`RecoveryManagerImpl.systemSessionAliveReceived`, `onRecoveryTraffic`) shows how they differ.

## KD-26 An unsubscribed alive during a recovery asks again at once

- **0.0.x:** Every alive with `subscribed="0"` asks for a new recovery at once, which replaces
  the one in flight: an alive sent before the producer saw the request replaces it too, and so
  does every further alive while the producer stays unsubscribed. A producer silent for longer
  than the maximum inactivity interrupts the recovery, and its next alive asks again. An
  unsubscribed alive does not count as an alive, so a producer unsubscribed for longer than the
  maximum inactivity is also reported down with `ALIVE_INTERVAL_VIOLATION`.
- **1.0:** One recovery in flight per producer. An unsubscribed alive that arrives after the API
  accepted the recovery means the producer lost it: the recovery is given up, uncounted, and the
  next alive asks again, about one alive interval later. One that arrives before the API's
  answer joins the recovery, and one more is asked for once it completes. Silence gives the
  recovery up, and the next alive asks again, as in 0.0.x (NEXT.md section 4, Recovery and
  producers). An unsubscribed alive counts as an alive, so it never leads to
  `ALIVE_INTERVAL_VIOLATION`; the producer is down with `OTHER`, its cause `UNSUBSCRIBED`.
- **Why:** A client that counts recovery requests, or watches their ids, sees fewer of them, and
  the new request ten seconds later than on 0.0.x.
- **Pinned by:** none in the system tests; the recovery actor's unit tests pin it.
- **Found:** by reading the source (`RecoveryManagerImpl.systemSessionAliveReceived`).

## KD-27 A channel the broker takes on a live connection is not opened again

- **0.0.x:** The AMQP client's automatic recovery opens a lost connection again, with its
  channels, but not a channel the broker closes or a consumer it cancels while the connection
  stays up - a deleted queue, say. The session then receives nothing more, and nothing is
  recovered. The SDK's alive-only queue still gets the alives, so the producer stays up until
  the watchdog runs (KD-7); then the session's missing alives take it down with
  `PROCESSING_QUEUE_DELAY_VIOLATION`, which asks for no recovery, and it stays down.
- **1.0:** The transport opens such a channel again, tells the session of the loss and of the
  new channel, and recovery covers what the old queue held, once the new one is bound (NEXT.md
  section 4, Connection, and Recovery and producers). The test expects the producer to go down,
  the second recovery to start where the session had got to before the loss, and the producer
  back up once that recovery completes.
- **Why:** A session that silently stops receiving keeps its producers up with stale state,
  and once the watchdog notices, down for good: only a restart brings them back.
- **Pinned by:** `ReconnectScenarioIT.afterTheBrokerTakesTheSessionsQueueMessagesFlowAgainAndTheGapIsRecovered`
- **Found:** by reading the source (`ChannelConsumer`, `AMQPConnectionProvider`) and the AMQP
  client's documentation of automatic recovery, which a channel-level error does not start;
  confirmed by test against 0.0.57, the watchdog's part in a run of two minutes.

## KD-28 A producer's recovery timestamp runs ahead of what was processed

- **0.0.x:** `Producer.getTimestampForRecovery()` reports the generation time of the last alive
  on the SDK's alive channel while the producer is up, and the client's recovery-from timestamp
  before the first. That alive is newer than the messages still queued, or in a callback, when
  the client stops: a client that persists the value and passes it back after a restart never
  gets those messages again.
- **1.0:** The client's value until the feed opens; then the producer's resume point, the oldest
  point any session that receives the producer still needs: the oldest start of a gap no
  recovery has covered yet, or the oldest point up to which a session has processed the
  producer's messages. It is not clamped to the stateful recovery window, so after a long
  downtime `setProducerRecoveryFromTimestamp` refuses it, as 0.0.x refuses any timestamp that
  old; the getter's documentation says to pass 0 then. While a session is late the point goes
  back to where its lane was late from (KD-47) (NEXT.md section 4, Recovery and producers).
- **Why:** Resuming from 0.0.x's value can miss messages without a word; resuming from 1.0's can
  repeat some, and misses none while the producer's clock only moves forward. After the
  producer's clock steps back the point stays at the newest stamp before the step, capped at the
  producer's now (KD-33), so a restart can skip what was still queued from the stretch the clock
  went back over. A client that reads the value to see whether the producer is
  alive sees it fall behind, or stand still while a gap is open.
- **Pinned by:** `ProducerRecoveryScenarioIT.theRecoveryTimestampIsWhatTheSessionProcessedNotALaterAlive`,
  with a session in the callback of a message after the one it processed and an alive after
  both; the recovery machine's and the producers' unit tests pin the rest.
- **Found:** in the source (`ProducerImpl.timestampForRecovery`,
  `ProducerRecoveryData.systemAliveReceived`).

## KD-29 A session built after open() never receives anything

- **0.0.x:** The session builder's `build()` and `buildReplay()` return a session after `open()`
  as before, but only `open()` binds sessions to the feed, so the session never gets a message,
  and nothing says so.
- **1.0:** `build()` and `buildReplay()` throw `IllegalStateException` once the feed is open:
  "the feed is already open; build sessions before open()". `open()` binds every session's queue
  once (NEXT.md section 3, difference 7).
- **Why:** A session that silently receives nothing looks like a quiet feed; the client finds
  out only when it misses what it was built for.
- **Pinned by:** `SessionScenarioIT.aSessionBuiltAfterOpenIsRefused`
- **Found:** by reading the source (`OddsFeedSessionBuilderImpl.build`, `OddsFeed.open`), and by
  test against 0.0.57.

## KD-30 An event recovery asked for before open() is sent, and what it recovers is lost

- **0.0.x:** `initiateEventOddsMessagesRecovery` and `initiateEventStatefulMessagesRecovery`
  before `open()` send the request at once, after the feed's lazy start, and return its request
  id. No session's queue exists yet, so the messages the recovery sends reach no queue and are
  lost, and nothing says so. After `open()` every request is sent and its id returned.
- **1.0:** Before `open()` both return null and log a warning; nothing is sent (section 3,
  Behaviour that stays: "an event recovery asked for before it is not accepted (null), since no
  queue exists yet for its messages"). The Go SDK refuses too, with an error saying the manager is
  not open, which a caller may retry. After `open()` a request is refused, null at once, while
  the connection is down, with 128 of the producer's event recoveries in flight, or when no session
  can receive the event: no session receives the producer, or every one that does is of specified
  matches only and none was given the event, so nothing would deliver its messages. An event
  recovery waits only for the sessions that can receive the event, so a session that was given other
  events neither holds it back nor fails it. A priority-only session always counts as a receiver
  and takes the `snapshot_complete`, which has no priority, though an odds event recovery replays
  high-priority messages and a stateful one low-priority ones: `COMPLETED` does not say that each
  session held messages of the event. While a
  session's channel is lost or being reset it is held, and sent only if the channel is back before
  the caller's wait, the HTTP timeout and a second, ends; otherwise the caller gets null and it is
  not sent. A request already on its way to the API when that wait ends can still be accepted:
  the caller has null, and `onEventRecoveryCompleted` later names an id it never got. While the feed is
  running, when the last session that could receive the event closes while the request waits for a
  channel, it is refused at once and nothing is sent; before the API has answered, the caller hears
  null unless a session's marker had already claimed the reply, and the status reads `FAILED` unless
  an awaited session took its marker without discarding its replay, which completes it; after the API
  has answered, the status reads `FAILED` too unless an awaited session took its marker without
  discarding its replay before it closed, which completes it. When the feed closes, a request still
  queued for the actor at the final actor close gets null (the actor can still take a queued one
  after the shutdown began), as does a caller still waiting for the API's answer or a session's
  channel when the actor has not assigned its reply by then, and every event recovery still pending at the final actor close ends `FAILED` with the
  reason `the feed closed`, even one whose snapshot complete some session already saw.
- **Why:** A request id the client keeps for a recovery whose messages can never arrive is a
  recovery it waits for in vain.
- **Pinned by:** `BeforeOpenScenarioIT.anEventRecoveryAskedForBeforeOpenIsNotSent`
- **Found:** by reading the source (`RecoveryManagerImpl.makeEventRecovery`, `OddsFeed.open`).

## KD-31 Raw API data before open() does not reach the extended listener

- **0.0.x:** The extended listener's `onRawApiDataReceived` is subscribed only inside `open()`
  (`ApiClient.subscribeForData`), so the responses of the calls a client makes through the
  managers before it, and of the feed's own start, are not handed to it.
- **1.0:** The events dispatcher starts with the feed, on the first call that starts it, so the
  extended listener gets the raw data of every response from then on, before and after `open()`,
  and the global listener's `onApiCall` hears every call as it is made, as the Go SDK reports its
  API events from the start. The raw data is handed over on the events thread, after the getter
  has returned, where 0.0.x called the listener on the calling thread before it returned, and it
  can be dropped: past 1,000 queued entries the oldest goes, and a response with no room under
  32 MiB of queued raw data is dropped, each counted and logged (NEXT.md section 4, Threads).
- **Why:** A client that logs or audits the raw API data misses what came before `open()`, the
  start's own whoami and producer list among it. On 1.0 a client whose raw-data callback is slow
  can miss responses, and one that reads them on the calling thread finds them elsewhere.
- **Pinned by:** `BeforeOpenScenarioIT.rawApiDataBeforeOpenReachesTheExtendedListener`
- **Found:** by reading the source (`OddsFeed.open`, `ApiClientImpl.subscribeForData`).

## KD-32 A recovery-from timestamp set before open() is forgotten

- **0.0.x:** `setProducerRecoveryFromTimestamp` writes the timestamp into the producer list the
  managers loaded, and `open()` fetches the list again and replaces it, so a timestamp set before
  `open()` is lost: the first recovery asks for a full snapshot, or for the initial snapshot
  interval when one is configured. The same refetch enables every producer again, so one
  disabled with `setProducerState` before `open()` is enabled. Set once the feed is open, the
  timestamp is taken until the producer's first up: the next recovery starts from it, and
  `getTimestampForRecovery` reports it.
- **1.0:** The timestamp seeds every session's checkpoint at `open()`, and the first recovery
  starts from it, clamped to the producer's stateful recovery window (NEXT.md section 4,
  Recovery and producers). A producer disabled before `open()` stays disabled. Set once `open()`
  has begun, the timestamp is ignored with a warning, and `getTimestampForRecovery` goes on
  reporting the resume point.
- **Why:** A client that persists the recovery point and passes it back after a restart gets a
  full snapshot instead of what it missed. A client that set it just after `open()`, the way
  around this on 0.0.x, now has to set it before.
- **Pinned by:** `ProducerRecoveryScenarioIT.theRecoveryTimestampTheClientSetsIsWhereTheFirstRecoveryStarts`;
  the producers' unit tests pin the warning (`ProducersTest`).
- **Found:** by test against 0.0.57; the source (`OddsFeed.open`, `ProducerManagerImpl.open`)
  explains it.

## KD-33 A recovery after a producer gap starts from the last alive received, not the newest

- **0.0.x:** When an alive says the producer is no longer subscribed, the recovery starts from the
  timestamp of the last alive it received before. It records none while the producer is down, so
  for a producer down for another reason, being processed late say, that is the last alive from
  before it went down.
- **1.0:** It starts from the newest subscribed alive by its timestamp, the running maximum, which
  says everything sent before it has been sent, but no later than the producer's now as far as
  the SDK has evidence for it: the earliest of the producer's clock as the alives of the last
  minute show it, and no later than the SDK's own clock (NEXT.md section 4, Recovery and
  producers). With the producer up, the two differ in three cases. When its clock goes back
  between alives, 1.0 starts later than 0.0.x, from the producer's now as it asks, but no later
  than what the producer stamped before the step back, and misses what the producer stamped
  between its last subscribed alive and that now: about one alive interval, never more than the
  step back. When an alive is stamped ahead of the producer's clock as an earlier alive of the
  minute shows it, 1.0 starts earlier, at that clock. When the producer's clock runs ahead of
  the SDK's, 1.0 starts at the SDK's clock, so it asks again for up to that lead. For a producer
  that was down, 1.0 starts from a newer alive than 0.0.x.
- **Why:** A producer's alives arrive in the order it sent them, so with a clock that only moves
  forward the last received is the newest. A clock that steps back is the one case they part
  while the producer is up; 1.0 then misses a short stretch where 0.0.x asks for it again. One
  alive stamped ahead, or a clock ahead that later steps back, would otherwise put the start
  after what the producer sends next; asking for more costs duplicates, not a gap.
- **Pinned by:** `ProducerRecoveryScenarioIT.aProducerWhoseClockWentBackRecoversFromTheNewestAliveCappedAtItsNowOn10`,
  `ProducerRecoveryScenarioIT.aProducerThatWentDownRecoversFromTheLastAliveItSawWhileUp`, with alives
  stamped a second apart and sent in a moment, and
  `ClockSkewScenarioIT.aProducerWhoseClockIsOffComesUpStaysUpAndRecoversFromItsOwnTime`, with a
  producer 30 seconds ahead
- **Found:** by test against 1.0, a scenario that stamped its first alive later than the ones after
  it; the 0.0.x side read in the source (`RecoveryManager.systemSessionAliveReceived`).

## KD-34 A failed open() cannot be tried again on the same feed

- **0.0.x:** `open()` marks the feed opened only once it has succeeded, so after an `open()` that
  failed, on a broker it could not reach say, the next `open()` on the same feed tries again.
- **1.0:** `open()` is one-shot: once it has taken the sessions, a second call throws
  `InitException("feed cannot already opened")`, 0.0.x's words, whatever came of the first; only
  an `open()` without sessions leaves the feed as it was (NEXT.md section 3, Behaviour that
  stays). A failed `open()` closes what it created. The last connection state it told through
  `onConnectionStateChange` is `CONNECTING`: no state says the open failed, the exception does.
- **Why:** A client that retries `open()` on the same feed gets the same exception every time; it
  closes the feed and builds a new one instead.
- **Pinned by:** none in the system tests, where a failed `open()` is followed by `close()`; the
  unit tests pin it (`OddsFeedOpenTest`'s `anOpenTheBrokerRefusesLeavesNoThreadAndNoConnection`).
- **Found:** by reading the source (`OddsFeed.open`, `feedOpened`).

## KD-35 Global events run in order on one thread, and a queued status gives way to the newest

- **0.0.x:** `onProducerStatusChange` and `onEventRecoveryCompleted` each run in a coroutine of
  their own: at once, in no set order, every change delivered. `onConnectionDown` runs once per
  loss, on the AMQP client's thread.
- **1.0:** Every global-listener callback runs on the events dispatcher's one thread (NEXT.md
  section 4, Threads), from two queues, each in the order things happened: the control queue,
  with the connection's state, the producers' status and cause, fatal errors, health, the safety
  net's events, sessions lagging and recovery completions, and the telemetry queue, with the API
  calls, the callback failures and the raw API data. The control queue goes first: a telemetry
  event is delivered only while no control event waits, so an API call reported before a
  connection change can be heard after it. A producer's status, its cause, a session's
  lagging, a part's health, the connection's state and each source of fatal errors have one slot
  each: a report still queued is replaced by the newest. A client that falls behind hears the
  state as it is now, so a producer's down and up both queued behind a slow callback reach it as
  the newest alone, and connection losses queued together as one `onConnectionDown`. Recovery
  completions and safety-net events are each delivered.
- **Why:** A client that counts every status change sees fewer, and one slow callback delays the
  others.
- **Pinned by:** none in the system tests; the events dispatcher's unit tests pin it
  (`EventsDispatcherTest`'s `aFloodOfReportsForOneSlotKeepsOneEntryQueued` and
  `controlEventsGoBeforeTelemetryQueuedEarlier`).
- **Found:** by reading the source (`RecoveryManagerImpl`, `GlobalScope.launch`).

## KD-36 A start with the API down takes 90 seconds to fail, and needs the producer list too

- **0.0.x:** The feed's start, on the first manager call, fetches whoami once; with the API down
  it fails within seconds. The producer list loads later, when first needed.
- **1.0:** The start fetches whoami and the producer list, and tries again, a second apart, until
  both have answered or the startup deadline has passed: three HTTP timeouts, 90 s by default,
  which `setStartupTimeout` changes. Then it throws `InitException`, also when only the producer
  list is down. A failed start keeps nothing, and the next call on the same feed starts again and
  waits as long (NEXT.md section 3, Behaviour that stays, and section 4, REST). The events thread
  and the watchdog's timer stay from the first start until `close()`, so a client that gives up
  on a feed closes it.
- **Why:** A first call, or a readiness check, that failed fast during an API outage now waits up
  to 90 s, and so does each retry. A client that wants a quick failure sets a shorter startup
  timeout, which also rides out a shorter outage.
- **Pinned by:** none; `StartupScenarioIT` runs into the 90 s on 1.0 without asserting it, and the
  REST client's unit tests pin the retries (`ApiClientTest`'s `startupTriesAgainUntilTheApiAnswers`
  and `startupFailsClearlyAtItsDeadline`).
- **Found:** by test against 0.0.57 and 1.0: the scenarios with the API down took about 4 s on
  0.0.57 and about 93 s on 1.0.

## KD-37 A producer's recovery completes once every session that takes it has its snapshot complete

- **0.0.x:** The first `snapshot_complete` of the request that a session neither live-only nor
  prematch-only sees completes it, a client `SYSTEM_ALIVE_ONLY` session or one for specified
  matches included; live-only and prematch-only sessions complete it once each of the producer's
  scopes has had one. So the producer can go up while another session is still receiving its
  snapshot.
- **1.0:** A producer is up again when every session that receives it and takes snapshot
  completions has seen its `snapshot_complete`; every session takes them but a
  specified-matches one without events (a low-priority session beside a high-priority one does
  too), and a recovery no session takes completions for completes once the API has accepted it
  (NEXT.md section 4, Recovery and producers).
- **Why:** A producer reported up while one of its sessions is still behind tells that session's
  client a state it does not have yet. On 1.0 the producer comes up later, once all are done.
- **Pinned by:** none in the system tests: `MultiSessionScenarioIT` runs two sessions, but each
  producer goes to one of them, where the two lines agree. The recovery machine's unit tests
  pin it (`RecoveryMachineTest`'s
  `aProducerIsUpOnceEverySessionThatReceivesItHasSeenItsSnapshotComplete`).
- **Found:** by reading the source (`ProducerRecoveryData.validateSnapshotComplete`,
  `snapshotValidationNeeded`).

## KD-38 The processing delay is the client's sessions' own

- **0.0.x:** `getLastProcessedMessageGenTimestamp` and `getProcessingQueDelay` move with every alive
  on the SDK's own alive session, and with the alives, bet stops and odds changes of the client's
  sessions. With a session stuck in a callback, the delay stays near the age of the last alive.
- **1.0:** Only the client's sessions move them, with every message they process and their
  alives; the SDK's alive channel does not (NEXT.md section 4, Recovery and producers). With a
  session stuck, the delay keeps growing. The samples reach the recovery actor through a bounded
  queue, which drops one when full and counts it.
- **Why:** A client that alerts on the delay sees it grow while a session is stuck, which is what
  it is for; one that reads it as the age of the last alive sees larger numbers.
- **Pinned by:** none; no test compares what feeds it on the two lines.
- **Found:** by reading the source (`OddsFeedSessionImpl`, `RecoveryManagerImpl`).

## KD-39 A live-state field a message leaves out keeps its value

- **0.0.x:** An odds change or a match summary without `period_scores` empties the period scores,
  and one without `scoreboard_available` reads false; a summary without `match_status_code` sets
  the status code null. The scores and the scoreboard are kept. A summary without
  `sport_event_status` stores no status, so the match status getters throw under `THROW` and
  return null under `CATCH`.
- **1.0:** A field a message or a summary leaves out keeps its value, the period scores, whether a
  scoreboard is available and the status code included; the status itself is always written
  (`odds-feed/CACHE-FIELDS.md`, question 6). A summary without `sport_event_status`, which the
  schema requires, leaves the held values as they are and counts as a fresh read: with nothing
  held, the status and the scoreboard are null, the scores 0.0, the period scores empty, and
  nothing throws.
- **Why:** A client that reads an empty list as "no periods yet" sees the last ones instead.
- **Pinned by:** none in the system tests; the unit tests pin it (`MatchWritesTest`'s
  `periodScoresAndAScoreboardLeftOutAreKeptFromEitherSide`, `MatchCachesTest`'s
  `aSummaryWithoutAStatusKeepsTheWinnerAndIsNotAskedAgainForTheLiveState`).
- **Found:** by reading the source (`MatchStatusCache`); 1.0's rule was decided with ticket 17.

## KD-40 A tournament that lists no competitors has an empty list

- **0.0.x:** `Tournament.getCompetitors()` for a tournament whose info lists none throws an
  `ItemNotFoundException` under `THROW` and returns null under `CATCH`, and asks the API again on
  every call.
- **1.0:** An empty list under either strategy, as a match's competitors are none, and nothing is
  asked again while the tournament is fresh, 12 hours. A tournament whose info cannot load fails
  as before.
- **Why:** A client that catches the exception, or tests for null, to see "no competitors" gets an
  empty list.
- **Pinned by:** none; every tournament in the fixtures lists competitors.
- **Found:** by reading the source (`TournamentCache.getCompetitors`).

## KD-41 Small changes

- **0.0.x:** Item by item:
  1. Message callbacks run on the AMQP client's consumer thread.
  2. A REST call is one attempt, with the HTTP library's own timeouts and no limit on calls at
     once.
  3. A message of any size is decoded and delivered.
  4. `open()` disables the producers no session asks for, then checks the interests, so an
     `open()` they fail leaves those producers disabled.
  5. `RecoveryInfo.getSuccessful()` records only the API's answer to the request.
  6. A feed whose only session is `SYSTEM_ALIVE_ONLY` asks for recoveries; its producers go up,
     then down at the watchdog's first run, for the processing delay.
  7. A producer whose stateful recovery window is 0 has its recovery start clamped to now.
  8. `getNames()`, `getCountries()` and the other maps per locale are the cache's own, with every
     locale anyone loaded; a player's or competitor's outcome name is the first of them, in any
     locale.
  9. `getActiveTournaments(sportName, locale)` returns the tournaments in the default locale.
  10. `getAvailableTournaments(sportId)` asks the API on every call, and the sport list never
      expires.
  11. Market descriptions and void reasons are never refreshed, and every market missing from the
      list fetches the whole list again.
  12. A summary, fixture or schedule response overwrites the match's fields, nulls included, and a
      schedule serves the matches' names.
  13. A TV channel without `stream_url` fails the whole fixture.
  14. A competitor without players loads its profile again on every `getPlayers()`.
  15. A match status description without a locale is in the first locale ever cached for its id;
      other locales come only from what is cached, and nothing is loaded.
  16. `getFixtureChanges` reads `update_time` in the JVM's time zone, and one bad id fails the
      list.
- **1.0:** Item by item:
  1. They run on a daemon thread of the session's own, `oddsfeed-session-<id>` (NEXT.md section
     2, decision 10): a `ThreadLocal`, an MDC or a thread name a callback relies on sees another
     thread.
  2. One deadline, the HTTP timeout, covers the wait for a permit, every attempt and the pauses
     between them; up to three attempts; at most 16 entity calls at once by default. A burst of
     cold getters can fail "waiting for its turn" where 0.0.x was only slow, and a getter that
     loads twice can wait about twice the timeout. A recovery request is retried after a 5xx too,
     with the same request id (NEXT.md section 4, REST).
  3. A message over the maximum message size, 1 MiB unless `setMaxMessageSize` says otherwise, is
     not decoded, has no raw callback, and is reported to `onUnparsableMessage` and
     `onCallbackFailure`.
  4. The interests are checked first; a refused `open()` disables nothing.
  5. It is false too for a recovery given up for a lost `snapshot_complete` or the maximum
     recovery time.
  6. No session receives a producer, so no recovery is asked for, and the producers stay down,
     never told up.
  7. No clamp for a window of 0; the start is still capped at the producer's now.
  8. They are a copy with the entity's own locales; the outcome name is in the asked locale.
  9. They are in `locale`, and the sport's name is matched in it.
  10. Both are cached for 24 hours, and `clearTournament` does not reach a sport's list; only a full
      clear does. A tournament new upstream shows up up to a day late, and with the list held an
      API outage no longer throws.
  11. Each list is refreshed an hour after its fetch. A market missing from it fetches the list
      again, whenever the list held is at least a minute old and however often the market was
      asked for before, so a market new upstream can read no name for up to a minute plus the
      fetch, and markets that are never there cost one fetch of the list a minute at most.
      `clearMarketDescription` for a market without dynamic outcomes
      drops every locale's list.
  12. A field a response leaves out is kept, and a schedule fills only what is not held, so the
      name of a listed match loads its summary: one call per match and locale.
  13. The channel has an empty stream URL.
  14. The empty list is kept as long as the profile.
  15. `getMatchStatus()` describes the status in the match's own locales, loading the ones not
      held, and `getDescription()` reads the first that has it; a failed load is null under
      either strategy.
  16. A time without a zone is UTC; a change whose id is not a URN, or without a time, is left out.
- **Why:** Each is small or rare, but a client can see it; this list is where the upgrade guide
  takes them from.
- **Pinned by:** none in the system tests. On 1.0 unit tests pin several: 3
  (`SessionDispatcherTest`'s `aBodyOverTheMaximumSizeIsUnparsableWithoutItsBytes`), 6
  (`RecoveryMachineTest`'s
  `aFeedWhoseOnlySessionIsAliveOnlyAsksForNoRecoveryAndTellsNoProducerUp`), 11 (`CatalogTest`'s
  `anItemMissingFromAValueRefetchesItWheneverTheValueIsAMinuteOld`) and 14 (`ProfileViewsTest`'s
  `aCompetitorWithoutPlayersHasNoneAndIsNotLoadedAgainForThem`).
- **Found:** by reading the source of both lines, for the review of 1.0 against 0.0.58.

## KD-42 A message stamped 0 or less does not move the last processed timestamp

- **0.0.x:** A message whose timestamp is 0 or less sets the producer's last processed message
  timestamp to that value.
- **1.0:** Such a stamp is ignored for the timestamp, the checkpoint and the safety net's sample,
  as an alive stamped so is; the message is still delivered, counted and processed, the
  producer's last message timestamp still moves to when it was taken, and a snapshot message of a
  recovery still puts off the deadline for its snapshot complete.
- **Why:** A client that reads the last processed timestamp as how far the feed has got sees it go
  back to the epoch after such a message.
- **Pinned by:** none in the system tests; the unit tests pin it (`RecoveryMachineTest`'s
  `aMessageStampedNoPositiveTimeDoesNotMoveTheLastProcessedTimestamp`,
  `aMessageStampedNoPositiveTimeIsNoAgeForTheSafetyNet` and
  `aSnapshotMessageStampedNoPositiveTimeStillPutsOffTheDeadlineForItsSnapshotComplete`).
- **Found:** by reading the source (`RecoveryMachine.processed`, against its `sessionAlive`).

## KD-43 A step of the wall clock does not move the recovery's deadlines

- **0.0.x:** The recovery manager measures its durations on the wall clock: its `clock` is
  `System::currentTimeMillis`, and its timer, every 10 seconds, takes a producer down for an alive
  interval over the maximum inactivity as that clock minus the time the producer's last alive was
  received, also by `System.currentTimeMillis` (`ChannelConsumer.handleDelivery`). The deadlines for
  a recovery's snapshot complete and its maximum time, and the age of a processed message, use the
  same clock. So a wall clock that steps forward by more than the maximum inactivity, or a
  virtual machine that resumes after a pause, takes every producer down at the next timer, with
  the reason `ALIVE_INTERVAL_VIOLATION`, and asks for recoveries when their alives come back; a
  step back puts every deadline off by as much.
- **1.0:** Every duration between two local events - a producer's inactivity, the deadlines of a
  recovery and of an event recovery, the backoffs, the cool-down, the safety net's windows, and how
  long an event recovery's status is kept - runs on the monotonic clock, so a step of the wall clock
  takes no producer down, fires no deadline and holds none back (NEXT.md section 4, Recovery and
  producers, Clocks). What is published stays wall time: the last message's timestamp, the resume
  point, a recovery's start, the instants of status changes. A message's age is still the wall
  clock against the producer's, so a real step shows in it until the next alive measures the
  offset again.
- **Why:** A client that runs on a host whose clock is corrected by more than the maximum
  inactivity, 20 seconds unless set, or that resumes from a suspend, sees every producer go down
  and recover with 0.0.x, and none with 1.0. This is an improvement, not a behaviour a client
  should rely on either way.
- **Pinned by:** none in the system tests, which cannot step the JVM's clocks; the unit and
  feed-level tests pin it (`RecoveryClockTest`, `EventRecoveryStatusTest` and
  `OddsFeedClockStepTest`).
- **Found:** by reading the 0.0.58 source (`RecoveryManager`, `ChannelConsumer`); the 0.0.x side
  was not run with a stepped clock.

## KD-44 A negative initial snapshot recovery interval is refused

- **0.0.x:** `setInitialSnapshotRecoveryInterval` takes any `Duration`. A negative one makes the first
  recovery of a producer with no resume point start at the clock plus the interval, a moment in the
  future (`RecoveryManager.makeSnapshotRecovery`), and the request is sent with it; the stateful
  recovery window only moves a start that is too early. Zero starts at now, with no history.
- **1.0:** The setter throws `IllegalArgumentException` for a negative interval, as the builder's
  other setters do for a value the feed cannot work with, and keeps the value it had. Zero is still
  accepted and starts at the producer's now, as in 0.0.x. The Go SDK refuses a negative interval
  too, and reads zero as not set, which asks for a full snapshot; 1.0 keeps 0.0.x's zero rather
  than that, as a client of 0.0.x that set zero asked for no history.
- **Why:** A client that computes the interval, say from a stored time that lies ahead of the clock,
  gets an exception when it builds the configuration instead of a cold start that silently asks for
  no history; the capped start would have hidden the mistake. The caller of 0.0.x that passed a
  negative value now has to fix it.
- **Pinned by:** none in the system tests; the unit tests pin it (`OddsFeedConfigurationBuilderTest`'s
  `aNegativeInitialSnapshotRecoveryIntervalIsRefusedAndChangesNothing`).
- **Found:** by reading the source of both lines, for the review of 1.0 against 0.0.58.

## KD-45 An access token that is not visible ASCII only is refused when it is set

- **0.0.x:** `setAccessToken` takes any string. A token with a character that is not allowed in an HTTP
  header value, such as the line break at the end of a secret read from a file, is accepted; the start
  then fails inside the JDK's HTTP client, whose exception quotes the token.
- **1.0:** `setAccessToken` throws `IllegalArgumentException` unless the token is one or more visible
  ASCII characters (U+0021 to U+007E), and keeps the token it had. A space, a tab, a line break or any
  other control character, a character beyond ASCII and the empty string are refused, and a token is
  never trimmed. The message is fixed and holds no part of the token. The REST transport, which a token
  from 0.0.x's public configuration constructor can still reach, checks the token by the same rule
  before the HTTP client is handed it, and throws an `IllegalArgumentException` of its own wording for
  one that fails, so the client never sees the value: a configuration built that way with such a token,
  or an empty one, fails the start at once, where 0.0.x sent a token the HTTP client takes - an inner
  space, a tab or a character from U+0080 to U+00FF - to the API. An API host the client cannot use is
  reported separately, as a request that could not be built, and does not blame the token.
- **Why:** The refusal comes at the call that is wrong, not as a start that fails, and the token
  never reaches an exception message, a stack trace or a log. A client that logs the stack trace of a
  failed start used to write the credential into its logs. A token is a generated string without
  spaces or control characters, so a client that is refused has a misconfigured value, usually a
  trailing newline, to fix.
- **Pinned by:** none in the system tests; the unit tests pin it (`OddsFeedConfigurationBuilderTest`'s
  `aTokenThatIsNotVisibleAsciiIsRefusedWithoutBeingQuoted` and `AccessTokenLeakTest`).
- **Found:** by starting a feed with a token that ends in a newline and reading the exception and the log.

## KD-46 What a producer sent while the client had it disabled is not recovered

- **0.0.x:** `setProducerState(id, false)` makes the feed drop the producer's messages, and the recovery
  ignores its alives and its timer checks (`RecoveryManager.onAliveReceived`, `timerTick`). Enabled again
  after less than the maximum inactivity, the producer stays up and nothing is asked for, so what it sent
  meanwhile is lost. After a longer disable the next timer check takes it down with
  `ALIVE_INTERVAL_VIOLATION`, and the next alive asks for a recovery from the last alive the recovery read,
  from before the disable, not from what the client had processed.
- **1.0:** At the disable each session remembers where it had got to, and the resume point does not pass
  it. At the enable each session has a gap from there, the producer is down with the new cause
  `ENABLED_AGAIN` (reason `OTHER`), or with the cause of a stronger gap open then (a safety-net reset's,
  or the producer's own after an unsubscribed alive or a silence), and a recovery from the earliest start is asked for through the usual
  path; the producer is up once it completes. This holds for a disable of any length, one with nothing in
  between included; a disable longer than the stateful recovery window is asked from the window's start, as
  any gap that old. The inactivity counts from the enable, so a long disable is not `ALIVE_INTERVAL_VIOLATION`
  (NEXT.md section 4, Recovery and producers).
- **Why:** A client that disables a producer for a while, during a deployment of its own say, and enables it
  again misses on 0.0.x what came meanwhile, odds changes and settlements included, with nothing to tell it
  so. On 1.0 it hears a down and an up at every enable, and one recovery each.
- **Pinned by:** none in the system tests, which do not disable producers; the unit tests pin it
  (`DisabledPeriodTest`, and `RecoveryActorTest`'s
  `aDisableAndAnEnableReachTheMachineThroughTheActorAndAskForTheDisabledPeriod`).
- **Found:** by reading the source of both lines (`RecoveryManager.onAliveReceived` and `timerTick` of 0.0.61,
  `RecoveryMachine.tick` of 1.0).

## KD-47 A processing delay is followed by a recovery of what the broker dropped

- **0.0.x:** A session that processes a producer's messages later than the maximum inactivity takes
  the producer down with `PROCESSING_QUEUE_DELAY_VIOLATION`, and it comes back with
  `RETURNED_FROM_INACTIVITY` once the messages are on time again; nothing is asked for (KD-17). A
  queue length limit on the broker drops the oldest ready messages of a session that falls behind,
  and what it dropped is never recovered.
- **1.0:** A session is late on a producer when a live message or an alive it takes is older than the
  maximum inactivity, or when it takes nothing for that long while the producer's alives say it sends. The
  producer is down for the processing delay while it is, as in 0.0.x, and nothing is asked
  meanwhile; the session keeps where it was late from. Once it is on time again, a recovery from there is
  asked for, and the producer stays down until it completes: it is then up with `RETURNED_FROM_INACTIVITY`,
  with the cause `RECOVERY_COMPLETED`. The time a session spent on the messages of a recovery's replay
  excuses a delay it explains, at most a second for each replayed message; a delay that was only replay asks
  nothing. One such recovery goes out per producer per three maximum inactivities. While a session is late
  `getTimestampForRecovery()` goes back to where it was late from, as does the point a close keeps. A session
  steadily behind by less than the maximum inactivity is not late, and a replay larger than the queue's
  length limit and the prefetch is cut by the broker: neither is recovered (NEXT.md section 4, Recovery
  and producers).
- **Why:** A client with a slow listener and a queue length limit on the broker lost the dropped messages
  without a word on 0.0.x. On 1.0 the producer's status stays down for the recovery after the delay, so a
  listener that handles `onProducerStatusChange` sees an up only when what may have been dropped has been
  recovered, later than 0.0.x says it; a client that keeps its listeners fast sees no difference.
- **Pinned by:** none in the system tests, which cannot make a broker drop a queue's head; the unit tests
  pin it (`DelayGapTest`, its acceptance test
  `aLaneLateLongerThanTheLimitAndOnTimeAgainIsRecoveredFromItsLateStart`, and the randomized
  `DelayGapInvariantTest`).
- **Found:** by reading the source of 1.0 (`RecoveryMachine`), against what KD-17 says of 0.0.x, and by
  randomized runs of the 1.0 machine against a model of the queues.
