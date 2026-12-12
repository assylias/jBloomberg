package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Status;
import com.assylias.jbloomberg.api.Subscription;
import com.assylias.jbloomberg.api.SubscriptionEvent;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.bloomberglp.blpapi.CorrelationID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What {@link Subscription#status(String)} answers and the {@link SubscriptionEvent.StatusChanged} events that tell a
 * consumer the same thing without polling.
 * <p>
 * Every message pushed here is one Bloomberg sent, from the recording of the subscription the library builds, as in
 * {@link SubscriptionTest}, whose records and securities these are.
 */
@Tag("unit")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
public class SubscriptionStatusTest {

    private static final String SECURITY = "ESA Index";
    private static final String OTHER_SECURITY = "SIE GY Equity";
    private static final String UNKNOWN_SECURITY = "ZZZZZZ Equity";
    private static final String OUTAGE = OutageRecording.nameOf(OutageRecording.SESSION_NAME, true);
    private static final String SUBSCRIPTION_THROUGH_THE_OUTAGE =
            OutageRecording.nameOf(OutageRecording.SUBSCRIPTION_NAME, true);

    record Quote(@Nullable Double lastPrice, @Nullable Double ask, @Nullable Integer askSize) {}

    /**
     * A subset of {@link Quote}'s fields, for a consumer that shares its subscription and declares no field of a
     * message carrying only the ask.
     */
    record Last(@Nullable Double lastPrice) {}

    record Bid(@Nullable Double bid) {}

    /**
     * {@link Quote} with a primitive last price, which a subscription refuses.
     */
    record PrimitiveQuote(double lastPrice, @Nullable Double ask, @Nullable Integer askSize) {}

    /**
     * The ask fields of {@link Quote} only, for a consumer sharing its subscription: what a quote of a security whose
     * summary carries no bid or ask declares.
     */
    record AskOnly(@Nullable Double ask, @Nullable Integer askSize) {}

    private static void awaitDelivery(BloombergSession session) {
        ((DefaultSession) session).awaitDelivery();
    }

    private static <T> List<String> kinds(List<SubscriptionEvent<T>> events) {
        return events.stream().map(SubscriptionStatusTest::kind).toList();
    }

    private static String kind(SubscriptionEvent<?> event) {
        if (event instanceof SubscriptionEvent.StatusChanged<?> changed) {
            return "StatusChanged(" + changed.status().getClass().getSimpleName() + ")";
        }
        return event.getClass().getSimpleName();
    }

    // ---- a security not in the subscription ------------------------------------------------------------------------

    /**
     * A misspelt security reads as what it is, not as one waiting for its first price: a loop waiting for it to be
     * live logs a status that names the problem.
     */
    @Test
    public void aSecurityNeverAddedIsNotSubscribed() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> {});

            assertInstanceOf(Status.NotSubscribed.class, subscription.status("ESA Indx"));
            assertNull(subscription.latest("ESA Indx"));
            assertNull(subscription.latestTimed("ESA Indx"));
        }
    }

    @Test
    public void aRemovedSecurityIsNotSubscribed() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> {});
            terminal.push(terminal.correlationIdOf(SECURITY), quote -> quote.set("LAST_PRICE", 10.0));

            subscription.remove(SECURITY);

            assertInstanceOf(Status.NotSubscribed.class, subscription.status(SECURITY));
            assertNull(subscription.latest(SECURITY));
        }
    }

    /**
     * Once closed, a subscription holds nothing: what it last said about a security is not still answered as if the
     * security were live.
     */
    @Test
    public void everySecurityOfAClosedSubscriptionIsNotSubscribed() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> {});
            terminal.push(terminal.correlationIdOf(SECURITY), quote -> quote.set("LAST_PRICE", 10.0));
            awaitDelivery(session);

            subscription.close();

            assertInstanceOf(Status.NotSubscribed.class, subscription.status(SECURITY));
            assertNull(subscription.latest(SECURITY));
            assertNull(subscription.latestTimed(SECURITY));
            assertTrue(subscription.rejectedFields().isEmpty());
        }
    }

    @Test
    public void everySecurityOfAClosedSessionIsNotSubscribed() {
        FakeTerminal terminal = new FakeTerminal();
        BloombergSession session = terminal.connect();
        Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                SubscriptionOptions.defaults(), e -> {});
        terminal.push(terminal.correlationIdOf(SECURITY), quote -> quote.set("LAST_PRICE", 10.0));
        awaitDelivery(session);

        session.close();

        assertInstanceOf(Status.NotSubscribed.class, subscription.status(SECURITY));
        assertNull(subscription.latest(SECURITY));
    }

    // ---- what a status says -----------------------------------------------------------------------------------------

    /**
     * A security is pending only until its first message, whatever fields that message lacks: then it is live, and
     * the field it lacked reads null.
     */
    @Test
    public void aSecurityIsPendingUntilItsFirstMessageWhateverItCarries() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> {});
            assertEquals(new Status.Pending(), subscription.status(SECURITY));

            terminal.pushRecorded(terminal.correlationIdOf(SECURITY), 9); // an ask and its size, no last price

            assertInstanceOf(Status.Live.class, subscription.status(SECURITY));
            Quote quote = subscription.latest(SECURITY);
            assertNotNull(quote);
            assertNull(quote.lastPrice());
            assertNotNull(quote.ask());
        }
    }

    /**
     * A message for another consumer of the same subscription, which carries none of this one's fields, says nothing
     * about this one's security: a live one stays live with the time of its own last message.
     */
    @Test
    public void aLiveSecurityStaysLiveOnAMessageCarryingNoneOfItsFields() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {});
            Subscription<Last> last = session.subscribe(List.of(SECURITY), Last.class, SubscriptionOptions.defaults(),
                    e -> {});
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.push(id, quote -> quote.set("LAST_PRICE", 10.0));
            Status live = last.status(SECURITY);
            assertInstanceOf(Status.Live.class, live);

            terminal.pushRecorded(id, 9); // an ask and its size, then a bid

            assertEquals(live, last.status(SECURITY));
        }
    }

    /**
     * Nor does such a message end an outage: a disconnected security stays disconnected, and the streams coming back
     * still give it back the status it had.
     */
    @Test
    public void aDisconnectedSecurityStaysDisconnectedOnAMessageCarryingNoneOfItsFields() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {});
            Subscription<Last> last = session.subscribe(List.of(SECURITY), Last.class, SubscriptionOptions.defaults(),
                    e -> {});
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.push(id, quote -> quote.set("LAST_PRICE", 10.0));
            Status live = last.status(SECURITY);
            terminal.pushRecordedStatus(id, SUBSCRIPTION_THROUGH_THE_OUTAGE, "SubscriptionStreamsDeactivated");
            assertInstanceOf(Status.Disconnected.class, last.status(SECURITY));

            terminal.pushRecorded(id, 9); // an ask and its size, then a bid
            assertInstanceOf(Status.Disconnected.class, last.status(SECURITY));

            terminal.pushRecordedStatus(id, SUBSCRIPTION_THROUGH_THE_OUTAGE, "SubscriptionStreamsActivated");
            assertEquals(live, last.status(SECURITY));
        }
    }

    /**
     * A security disconnected before its first message is given back its pending status when the streams come back:
     * nothing has been received for it yet.
     */
    @Test
    public void aSecurityDisconnectedBeforeItsFirstMessageIsPendingAgainWhenTheStreamsComeBack() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> {});
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.pushRecordedStatus(id, SUBSCRIPTION_THROUGH_THE_OUTAGE, "SubscriptionStreamsDeactivated");
            assertInstanceOf(Status.Disconnected.class, subscription.status(SECURITY));

            terminal.pushRecordedStatus(id, SUBSCRIPTION_THROUGH_THE_OUTAGE, "SubscriptionStreamsActivated");

            assertEquals(new Status.Pending(), subscription.status(SECURITY));
            assertNull(subscription.latest(SECURITY));
        }
    }

    /**
     * A security Bloomberg refuses is let go of: the subscription Bloomberg holds for it is unsubscribed.
     */
    @Test
    public void aFailedSecurityIsUnsubscribed() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(UNKNOWN_SECURITY), Bid.class, SubscriptionOptions.defaults(), e -> {});
            CorrelationID id = terminal.correlationIdOf(UNKNOWN_SECURITY);

            terminal.pushRecordedStatus(id, "SubscriptionFailure");

            assertEquals(List.of(id), terminal.unsubscribed());
        }
    }

    // ---- a field the security does not send -----------------------------------------------------------------------

    /**
     * A security's first message carries the fields it has a value for at that moment, which before the open may be
     * none of the bid and ask fields a quote declares. A primitive component could not be built from it, so a record
     * with one is refused before anything is asked of Bloomberg, with a message that says what to declare instead.
     */
    @Test
    public void aRecordWithAPrimitiveComponentIsRefusedAtSubscribe() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> session.subscribe(List.of(SECURITY), PrimitiveQuote.class, SubscriptionOptions.defaults(),
                            event -> {}));

            assertTrue(e.getMessage().contains(PrimitiveQuote.class.getName()), e.getMessage());
            assertTrue(e.getMessage().contains("lastPrice"), e.getMessage());
            assertTrue(e.getMessage().contains("@Nullable Double"), e.getMessage());
            assertEquals(List.of(), terminal.subscribed());
        }
    }

    /**
     * A field the security never publishes is not waited for: every message gives a snapshot, the component reads
     * null in each, and nothing is reported refused, since Bloomberg refused nothing.
     */
    @Test
    public void aFieldTheSecurityNeverSendsReadsNullInEverySnapshot() {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), events::add);
            CorrelationID id = terminal.correlationIdOf(SECURITY);

            terminal.pushRecorded(id, 3); // two trades: a last price, no ask
            terminal.pushRecorded(id, 4);
            awaitDelivery(session);

            assertEquals(List.of("StatusChanged(Live)", "Update", "Update"), kinds(events));
            for (SubscriptionEvent<Quote> event : events) {
                if (event instanceof SubscriptionEvent.Update<Quote> update) {
                    assertNull(update.snapshot().ask());
                    assertNull(update.snapshot().askSize());
                }
            }
            assertInstanceOf(Status.Live.class, subscription.status(SECURITY));
            assertEquals(List.of(), subscription.rejectedFields());
        }
    }

    /**
     * The summary of an equity can come in several messages, the first of which lacks the ask fields it publishes. A
     * record declaring only such fields still gets its first snapshot from that message, every component null, and
     * the security is live: Bloomberg is serving it.
     */
    @Test
    public void aSummaryCarryingNoneOfTheRecordsFieldsStillGivesASnapshot() {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<AskOnly>> events = new CopyOnWriteArrayList<>();
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(OTHER_SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {});
            Subscription<AskOnly> asks = session.subscribe(List.of(OTHER_SECURITY), AskOnly.class,
                    SubscriptionOptions.defaults(), events::add);
            CorrelationID id = terminal.correlationIdOf(OTHER_SECURITY);

            terminal.pushRecorded(id, 0); // the summary's first message: a last price and a bid, no ask
            awaitDelivery(session);

            assertEquals(new AskOnly(null, null), asks.latest(OTHER_SECURITY));
            assertInstanceOf(Status.Live.class, asks.status(OTHER_SECURITY));
            assertEquals(List.of("StatusChanged(Live)", "Update"), kinds(events));
        }
    }

    // ---- the connection -------------------------------------------------------------------------------------------

    /**
     * The session's connection coming back is not the security being served again: Bloomberg says that of each
     * subscription, a second or more later, and only then is the security given back its status.
     */
    @Test
    public void aSecurityIsGivenBackItsStatusWhenBloombergServesItAgainNotWhenTheConnectionComesBack() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> {});
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.push(id, quote -> quote.set("LAST_PRICE", 10.0));
            Status live = subscription.status(SECURITY);

            terminal.pushState(OUTAGE, "SessionConnectionDown");
            terminal.pushRecordedStatus(id, SUBSCRIPTION_THROUGH_THE_OUTAGE, "SubscriptionStreamsDeactivated");
            terminal.pushState(OUTAGE, "SessionConnectionUp");
            assertInstanceOf(Status.Disconnected.class, subscription.status(SECURITY));

            terminal.pushRecordedStatus(id, SUBSCRIPTION_THROUGH_THE_OUTAGE, "SubscriptionStreamsActivated");
            assertEquals(live, subscription.status(SECURITY));
        }
    }

    /**
     * A security subscribed while the connection is down is not merely waiting for its first price: it is
     * disconnected, as a security subscribed before the outage is, until Bloomberg serves it.
     */
    @Test
    public void aSecuritySubscribedWhileTheConnectionIsDownIsDisconnected() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            terminal.pushState(OUTAGE, "SessionConnectionDown");
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> {});
            assertInstanceOf(Status.Disconnected.class, subscription.status(SECURITY));

            terminal.pushState(OUTAGE, "SessionConnectionUp");
            terminal.pushRecordedStatus(terminal.correlationIdOf(SECURITY), SUBSCRIPTION_THROUGH_THE_OUTAGE,
                    "SubscriptionStreamsActivated");
            assertEquals(new Status.Pending(), subscription.status(SECURITY));
        }
    }

    /**
     * Nor is a consumer that joins, during the outage, a subscription Bloomberg has not yet said is stopped.
     */
    @Test
    public void aConsumerJoiningWhileTheConnectionIsDownIsDisconnected() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {});
            terminal.pushState(OUTAGE, "SessionConnectionDown");

            Subscription<Last> joiner = session.subscribe(List.of(SECURITY), Last.class,
                    SubscriptionOptions.defaults(), e -> {});

            assertInstanceOf(Status.Disconnected.class, joiner.status(SECURITY));
        }
    }

    /**
     * Bloomberg failing a security while the connection is down, with the session surviving the outage, fails it:
     * the consumer is told, and adding it again subscribes it again. A logout has not been seen to do this; a
     * subscription blpapi ends while the connection is down would.
     */
    @Test
    @Unrecorded("No recorded outage fails a subscription while the connection is down: the failure and the session's "
            + "messages are recorded ones, put in the order such a case would send them")
    public void aSecurityBloombergFailsWhileTheConnectionIsDownFails() {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Bid>> events = new CopyOnWriteArrayList<>();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Bid> subscription = session.subscribe(List.of(UNKNOWN_SECURITY), Bid.class,
                    SubscriptionOptions.defaults(), events::add);
            terminal.pushState(OUTAGE, "SessionConnectionDown");
            terminal.pushRecordedStatus(terminal.correlationIdOf(UNKNOWN_SECURITY), "SubscriptionFailure");
            terminal.pushState(OUTAGE, "SessionConnectionUp");
            awaitDelivery(session);

            assertInstanceOf(Status.Failed.class, subscription.status(UNKNOWN_SECURITY));
            assertEquals(List.of("StatusChanged(Disconnected)", "StatusChanged(Failed)", "Failed"), kinds(events));
            subscription.add(UNKNOWN_SECURITY);
            assertEquals(2, terminal.subscribed().size(), "added again, subscribed again");
        }
    }

    /**
     * A subscription Bloomberg ends during a failover, whose streams never come back, is not reported live with its
     * old time once the session's connection blips.
     */
    @Test
    @Unrecorded("No recording ends a subscription during a failover: the messages are recorded ones, put in the order "
            + "such a case would send them")
    public void aSecurityEndedDuringAFailoverIsNotLiveAfterTheConnectionComesBack() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), e -> {});
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.push(id, quote -> quote.set("LAST_PRICE", 10.0));
            terminal.pushRecordedStatus(id, SUBSCRIPTION_THROUGH_THE_OUTAGE, "SubscriptionStreamsDeactivated");
            terminal.pushRecordedStatus(id, "SubscriptionTerminated");

            terminal.pushState(OUTAGE, "SessionConnectionDown");
            terminal.pushState(OUTAGE, "SessionConnectionUp");

            assertInstanceOf(Status.Failed.class, subscription.status(SECURITY));
        }
    }

    // ---- status changes as events ---------------------------------------------------------------------------------

    /**
     * The first complete snapshot makes the security live, and the consumer is told before the update that carries
     * it.
     */
    @Test
    public void aSecurityBecomingLiveIsAnnouncedBeforeItsFirstUpdate() {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), events::add);
            CorrelationID id = terminal.correlationIdOf(SECURITY);

            terminal.push(id, quote -> quote.set("LAST_PRICE", 10.0));
            terminal.push(id, quote -> quote.set("LAST_PRICE", 11.0));
            awaitDelivery(session);

            assertEquals(List.of("StatusChanged(Live)", "Update", "Update"), kinds(events));
        }
    }

    /**
     * An outage and the recovery reach the consumer as events, in order with the updates, so that a screen can grey
     * out a price without polling.
     */
    @Test
    public void theStreamsStoppingAndComingBackAreAnnounced() {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), events::add);
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.push(id, quote -> quote.set("LAST_PRICE", 10.0));
            awaitDelivery(session);
            Instant lastUpdate = ((Status.Live) ((SubscriptionEvent.StatusChanged<Quote>) events.get(0)).status())
                    .lastUpdate();
            events.clear();

            terminal.pushRecordedStatus(id, SUBSCRIPTION_THROUGH_THE_OUTAGE, "SubscriptionStreamsDeactivated");
            terminal.pushRecordedStatus(id, SUBSCRIPTION_THROUGH_THE_OUTAGE, "SubscriptionStreamsActivated");
            awaitDelivery(session);

            assertEquals(List.of("StatusChanged(Disconnected)", "StatusChanged(Live)"), kinds(events));
            assertEquals(new Status.Live(lastUpdate), ((SubscriptionEvent.StatusChanged<Quote>) events.get(1)).status());
        }
    }

    /**
     * A status change is never dropped by a full buffer: an update can be replaced by the next one, the news that the
     * data stopped cannot.
     */
    @Test
    public void aStatusChangeIsNotDroppedByAFullBuffer() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults().bufferSize(1), e -> {
                events.add(e);
                if (blocked.getCount() > 0) {
                    blocked.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            CorrelationID id = terminal.correlationIdOf(SECURITY);
            terminal.push(id, quote -> quote.set("LAST_PRICE", 1.0));
            assertTrue(blocked.await(5, TimeUnit.SECONDS)); // the consumer is held on its first event
            terminal.push(id, quote -> quote.set("LAST_PRICE", 2.0));
            terminal.push(id, quote -> quote.set("LAST_PRICE", 3.0));
            terminal.pushRecordedStatus(id, SUBSCRIPTION_THROUGH_THE_OUTAGE, "SubscriptionStreamsDeactivated");
            release.countDown();
            awaitDelivery(session);

            assertTrue(kinds(events).contains("StatusChanged(Disconnected)"), kinds(events).toString());
        }
    }

    /**
     * A failure is a status change too, and the consumer hears of it once.
     */
    @Test
    public void aFailedSecurityIsAnnouncedOnce() {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Bid>> events = new CopyOnWriteArrayList<>();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Bid> subscription = session.subscribe(List.of(UNKNOWN_SECURITY), Bid.class,
                    SubscriptionOptions.defaults(), events::add);

            terminal.pushRecordedStatus(terminal.correlationIdOf(UNKNOWN_SECURITY), "SubscriptionFailure");
            awaitDelivery(session);

            assertEquals(List.of("StatusChanged(Failed)", "Failed"), kinds(events));
            assertEquals(((SubscriptionEvent.Failed<Bid>) events.get(1)).error(),
                    ((Status.Failed) subscription.status(UNKNOWN_SECURITY)).error());
        }
    }

    /**
     * Neither adding a security nor removing it is announced as a status change: both are the caller's own act. The
     * removed security ends with its {@code Terminated}.
     */
    @Test
    public void addingAndRemovingASecurityIsNotAnnounced() {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), events::add);
            subscription.remove(SECURITY);
            subscription.add(SECURITY);
            awaitDelivery(session);

            assertEquals(List.of("Terminated"), kinds(events));
        }
    }
}
