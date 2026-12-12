package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Authorisation;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Dated;
import com.assylias.jbloomberg.api.History;
import com.assylias.jbloomberg.api.Identity;
import com.assylias.jbloomberg.api.ResponseStream;
import com.assylias.jbloomberg.api.Status;
import com.assylias.jbloomberg.api.Subscription;
import com.assylias.jbloomberg.api.SubscriptionEvent;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Defects a review of this implementation found, each with the case that would have caught it. They are together
 * rather than spread through the suite because what they have in common is how they were found.
 */
@Tag("unit")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
public class RegressionTest {

    /**
     * The security the live subscription was recorded on.
     */
    private static final String SECURITY = "ESA Index";

    /**
     * The session sequence recorded by logging a terminal out by hand and logging it back in, with blpapi's restart
     * on.
     */
    private static final String OUTAGE = OutageRecording.nameOf(OutageRecording.SESSION_NAME, true);

    record Quote(@Nullable Double lastPrice, @Nullable Double ask, @Nullable Integer askSize) {}

    /**
     * A historical response arrives one security per message, which is how the recording of a request for three
     * securities was sent. Handing the caller everything the parser has accumulated, rather than what the last
     * message added, delivers the first security's rows again with every message that follows.
     */
    @Test
    public void historyStreamDeliversEachRowOnce() {
        FakeTerminal terminal = new FakeTerminal();
        List<String> securities = List.of("IBM US Equity", "SIE GY Equity", "VOD LN Equity");

        record Price(double pxLast) {}
        try (BloombergSession session = terminal.connect()) {
            List<Dated<Price>> rows = new ArrayList<>();
            try (ResponseStream<Dated<Price>> stream = session.historyStream(securities, Price.class,
                    History.between(RecordedWindows.HISTORY.from(), RecordedWindows.HISTORY.to()))) {
                stream.forEach(rows::add);
            }

            List<String> cells = rows.stream().map(row -> row.security() + " on " + row.date()).toList();
            assertEquals(cells.size(), java.util.Set.copyOf(cells).size(),
                    "one row per security and date, not one per message that followed it: " + cells);
            assertEquals(securities, rows.stream().map(Dated::security).distinct().toList());
        }
    }

    /**
     * Bloomberg sends {@code SubscriptionStreamsActivated} as a matter of course once a subscription starts, and
     * {@code SubscriptionStreamsDeactivated} around a failover. Reading either as an error tears down a subscription
     * that is working perfectly.
     */
    @Test
    public void aStreamsActivatedNoticeIsNotAFailure() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
        CountDownLatch update = new CountDownLatch(1);

        try (BloombergSession session = terminal.connect()) {
            Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class,
                    SubscriptionOptions.defaults(), event -> {
                        events.add(event);
                        if (event instanceof SubscriptionEvent.Update<Quote>) update.countDown();
                    });
            CorrelationID id = terminal.correlationIdOf(SECURITY);

            terminal.pushRecordedStatus(id, "SubscriptionStreamsActivated");
            terminal.push(id, quote -> quote.set("LAST_PRICE", 1.5));

            assertTrue(update.await(5, TimeUnit.SECONDS));
            assertTrue(events.stream().noneMatch(SubscriptionEvent.Failed.class::isInstance), events.toString());
            assertTrue(subscription.securities().contains(SECURITY), "still subscribed");
            assertInstanceOf(Status.Live.class, subscription.status(SECURITY));
        }
    }

    /**
     * A failure is the last thing a consumer hears about a security (the subscription is dropped with it) so it
     * cannot be the event that a full buffer discards. The message that ends a subscription is such a failure.
     */
    @Test
    public void aFailureIsDeliveredEvenWhenTheBufferIsFull() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
        CountDownLatch first = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch failed = new CountDownLatch(1);

        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults().bufferSize(1), event -> {
                events.add(event);
                if (first.getCount() > 0) {
                    first.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                if (event instanceof SubscriptionEvent.Failed<Quote>) failed.countDown();
            });
            CorrelationID id = terminal.correlationIdOf(SECURITY);

            terminal.push(id, quote -> quote.set("LAST_PRICE", 1.0));
            assertTrue(first.await(5, TimeUnit.SECONDS)); // the consumer is blocked, the buffer will fill
            for (int i = 2; i <= 5; i++) {
                double price = i;
                terminal.push(id, quote -> quote.set("LAST_PRICE", price));
            }
            terminal.pushRecordedStatus(id, "SubscriptionTerminated");
            release.countDown();

            assertTrue(failed.await(5, TimeUnit.SECONDS), "the failure was dropped with the overflow: " + events);
        }
    }

    /**
     * A subscription opened through an identity view belongs to that view. A session that only looks at its own
     * resources leaves such a subscription reporting live prices through an outage.
     */
    @Test
    @Unrecorded("A desktop terminal authorises no identity; the identity view is exercised against an invented AuthorizationSuccess")
    public void aSubscriptionInAnIdentityViewHearsAboutADisconnection() throws Exception {
        FakeTerminal terminal = new FakeTerminal()
                .authorisesWith(Invented.seq("AuthorizationSuccess").build());
        CountDownLatch received = new CountDownLatch(1);

        try (BloombergSession session = terminal.connect()) {
            Identity identity = session.authorise(Authorisation.user());
            try (BloombergSession view = session.as(identity)) {
                Subscription<Quote> subscription = view.subscribe(List.of(SECURITY), Quote.class,
                        SubscriptionOptions.defaults(), e -> received.countDown());
                terminal.push(terminal.correlationIdOf(SECURITY), quote -> quote.set("LAST_PRICE", 1.5));
                assertTrue(received.await(5, TimeUnit.SECONDS));
                assertInstanceOf(Status.Live.class, subscription.status(SECURITY));

                terminal.pushState(OUTAGE, "SessionConnectionDown");

                assertInstanceOf(Status.Disconnected.class, subscription.status(SECURITY));
                assertNotNull(subscription.latest(SECURITY), "the last snapshot is still readable");

                terminal.pushState(OUTAGE, "SessionConnectionUp");
                terminal.pushRecordedStatus(terminal.correlationIdOf(SECURITY),
                        OutageRecording.nameOf(OutageRecording.SUBSCRIPTION_NAME, true), "SubscriptionStreamsActivated");

                assertInstanceOf(Status.Live.class, subscription.status(SECURITY));
            }
        }
    }

    /**
     * A long-lived session must not accumulate the subscriptions it has finished with.
     */
    @Test
    public void closedResourcesAreForgotten() {
        FakeTerminal terminal = new FakeTerminal();

        try (BloombergSession session = terminal.connect()) {
            for (int i = 0; i < 100; i++) {
                session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {}).close();
            }
            assertEquals(0, ((DefaultSession) session).ownedCount(),
                    "everything closed itself and should have been forgotten");
        }
    }

    @Test
    public void addingADuplicateIsANoOp() {
        FakeTerminal terminal = new FakeTerminal();

        try (BloombergSession session = terminal.connect();
             Subscription<Quote> subscription = session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), e -> {})) {
            subscription.add(SECURITY, SECURITY);
            assertEquals(java.util.Set.of(SECURITY), subscription.securities());
            assertEquals(1, terminal.subscribed().size());
        }
    }

    /**
     * Closing from inside the consumer's own callback ("stop after this one") must not wait for the thread that is
     * doing the calling.
     */
    @Test
    public void closingFromTheCallbackDoesNotSelfJoin() throws Exception {
        FakeTerminal terminal = new FakeTerminal();
        CountDownLatch closed = new CountDownLatch(1);

        try (BloombergSession session = terminal.connect()) {
            java.util.concurrent.atomic.AtomicReference<Subscription<Quote>> handle = new java.util.concurrent.atomic.AtomicReference<>();
            handle.set(session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), event -> {
                if (event instanceof SubscriptionEvent.Update<Quote>) {
                    handle.get().close();
                    closed.countDown();
                }
            }));
            terminal.push(terminal.correlationIdOf(SECURITY), quote -> quote.set("LAST_PRICE", 1.5));

            assertTrue(closed.await(5, TimeUnit.SECONDS));
        }
    }

    /**
     * A bulk field can hold a value that reads back as nothing usable; that is one missing row, not a failed field.
     */
    @Test
    @Unrecorded("No recorded bulk row holds a date with no parts at all; the value the converter has to survive is "
            + "built here")
    public void aBulkFieldSurvivesAnUnusableValue() {
        Element unusable = Invented.date("value", new Datetime());
        Element array = Invented.arr("bulk").add(Invented.date("value", new Datetime(2021, 6, 15))).add(unusable).build();

        List<?> rows = Values.REFERENCE.convert(Values.REFERENCE.of(array), List.class, 1d, null);

        assertEquals(2, rows.size());
        assertEquals(LocalDate.of(2021, 6, 15), rows.get(0));
        org.junit.jupiter.api.Assertions.assertNull(rows.get(1));
    }
}
