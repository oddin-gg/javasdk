package com.oddin.oddsfeedsdk.subscribe;

import com.oddin.oddsfeedsdk.OddsFeedSession;
import com.oddin.oddsfeedsdk.api.entities.sportevent.SportEvent;
import com.oddin.oddsfeedsdk.mq.entities.BetCancel;
import com.oddin.oddsfeedsdk.mq.entities.BetSettlement;
import com.oddin.oddsfeedsdk.mq.entities.BetStop;
import com.oddin.oddsfeedsdk.mq.entities.FixtureChange;
import com.oddin.oddsfeedsdk.mq.entities.OddsChange;
import com.oddin.oddsfeedsdk.mq.entities.RollbackBetCancel;
import com.oddin.oddsfeedsdk.mq.entities.RollbackBetSettlement;
import com.oddin.oddsfeedsdk.mq.entities.UnparsableMessage;

/** The messages of one session, one callback per message type. */
public interface BaseOddsFeedListener<T extends SportEvent> {
    void onOddsChange(OddsFeedSession session, OddsChange<T> message);

    void onBetStop(OddsFeedSession session, BetStop<T> message);

    void onBetSettlement(OddsFeedSession session, BetSettlement<T> message);

    void onRollbackBetSettlement(OddsFeedSession session, RollbackBetSettlement<T> message);

    void onRollbackBetCancel(OddsFeedSession session, RollbackBetCancel<T> message);

    void onBetCancel(OddsFeedSession session, BetCancel<T> message);

    void onFixtureChange(OddsFeedSession session, FixtureChange<T> message);

    /**
     * A message the SDK could not decode, one over the maximum message size, which is not decoded, or one that
     * decoded but names no single event: the event id of its body is missing, is no URN or is not the event of its
     * routing key. Such a message is handled no further: no typed event callback runs and no event cache is written
     * for it. A message that decoded still reaches the extended listener's raw callbacks, before this one, as
     * every decoded message does; one that did not decode does not. One whose routing key names no usable event is
     * not delivered here either, as there is no event to name; it is counted and logged. A decode failure, and a
     * message that decoded but names no single event, is also reported to the global listener's {@code
     * onCallbackFailure} with the callback {@code decode} and {@code clientCode} false. Does nothing unless
     * overridden, as in 0.0.x. A message that decoded and names one event, but that the SDK failed to write to its
     * caches or to build, is reported to the global listener's {@code onCallbackFailure} instead, where 0.0.x
     * called this.
     */
    default void onUnparsableMessage(OddsFeedSession session, UnparsableMessage<T> message) {}
}
