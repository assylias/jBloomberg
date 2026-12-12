package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Conflation;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldError;
import com.assylias.jbloomberg.api.Status;
import com.assylias.jbloomberg.api.Subscription;
import com.assylias.jbloomberg.api.SubscriptionEvent;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.bloomberglp.blpapi.CorrelationID;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a consumer is told when a value cannot reach its record: a field Bloomberg refused, a value the component
 * cannot hold, an element the library cannot read, a record that will not build. The component reads null and is
 * listed in {@link Subscription#rejectedFields()}, and nothing else is lost; only a record whose constructor refuses
 * the values ends that security, with a {@link SubscriptionEvent.Failed}, for its own consumer and no other.
 */
@Tag("unit")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
public class SubscriptionDataErrorTest {

    private static final String SECURITY = "ESA Index";
    private static final Field<Double> NOT_A_FIELD = Field.of("NOT_A_FIELD", Double.class);

    record Quote(@Nullable Double lastPrice, @Nullable Double ask, @Nullable Integer askSize) {}

    /**
     * The fields of the recorded refusal of {@code NOT_A_FIELD}.
     */
    record QuoteWithUnknownField(@Nullable Double lastPrice, @Nullable Double notAField) {}

    /**
     * {@link Quote}'s fields with the price a whole number, which a fractional price does not fit.
     */
    record NullableWholePrice(@Nullable Long lastPrice, @Nullable Double ask, @Nullable Integer askSize) {}

    /**
     * {@link Quote}'s fields, with a constructor that refuses one price.
     */
    record Unlucky(@Nullable Double lastPrice, @Nullable Double ask, @Nullable Integer askSize) {
        Unlucky {
            if (lastPrice != null && lastPrice == 13.0) throw new IllegalArgumentException("not 13");
        }
    }

    /**
     * {@link Quote}'s fields, with a constructor whose check of one price fails as an {@code assert} does.
     */
    record Asserting(@Nullable Double lastPrice, @Nullable Double ask, @Nullable Integer askSize) {
        Asserting {
            if (lastPrice != null && lastPrice == 13.0) throw new AssertionError("not 13");
        }
    }

    private static void awaitDelivery(BloombergSession session) {
        ((DefaultSession) session).awaitDelivery();
    }

    private static <T> List<String> kinds(List<SubscriptionEvent<T>> events) {
        return events.stream().map(e -> e instanceof SubscriptionEvent.StatusChanged<?> c
                ? "StatusChanged(" + c.status().getClass().getSimpleName() + ")"
                : e.getClass().getSimpleName()).toList();
    }

    private static <T> List<T> snapshots(List<SubscriptionEvent<T>> events) {
        List<T> snapshots = new ArrayList<>();
        for (SubscriptionEvent<T> event : events) {
            if (event instanceof SubscriptionEvent.Update<T> update) snapshots.add(update.snapshot());
        }
        return snapshots;
    }

    // ---- a field Bloomberg refused ---------------------------------------------------------------------------------

    /**
     * A nullable component of a refused field reads null and is listed once, under the field the record declares,
     * however often Bloomberg repeats the refusal; the other fields keep updating.
     */
    @Test
    public void aRefusedFieldOfANullableComponentIsListedOnceAndTheRestKeepsUpdating() {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<QuoteWithUnknownField>> events = new CopyOnWriteArrayList<>();
        try (BloombergSession session = terminal.connect()) {
            Subscription<QuoteWithUnknownField> subscription = session.subscribe(List.of(SECURITY),
                    QuoteWithUnknownField.class, SubscriptionOptions.defaults(), events::add);
            CorrelationID id = terminal.correlationIdOf(SECURITY);

            terminal.pushRecordedStatus(id, "SubscriptionStarted");
            terminal.pushRecordedStatus(id, "SubscriptionStarted");
            terminal.push(id, quote -> quote.set("LAST_PRICE", 10.0));
            awaitDelivery(session);

            assertEquals(1, subscription.rejectedFields().size(), subscription.rejectedFields().toString());
            assertEquals(NOT_A_FIELD, subscription.rejectedFields().get(0).field());
            assertEquals(List.of(new QuoteWithUnknownField(10.0, null)), snapshots(events));
        }
    }

    /**
     * What was refused for a security goes with it when it is removed, and is not listed twice when it comes back.
     */
    @Test
    public void aRefusedFieldIsNoLongerListedOnceItsSecurityIsRemoved() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            Subscription<QuoteWithUnknownField> subscription = session.subscribe(List.of(SECURITY),
                    QuoteWithUnknownField.class, SubscriptionOptions.defaults(), e -> {});
            terminal.pushRecordedStatus(terminal.correlationIdOf(SECURITY), "SubscriptionStarted");

            subscription.remove(SECURITY);
            assertEquals(List.of(), subscription.rejectedFields());

            subscription.add(SECURITY);
            List<com.bloomberglp.blpapi.Subscription> subscribed = terminal.subscribed();
            terminal.pushRecordedStatus(subscribed.get(subscribed.size() - 1).correlationID(), "SubscriptionStarted");
            assertEquals(1, subscription.rejectedFields().size(), subscription.rejectedFields().toString());
        }
    }

    // ---- a value the component cannot hold -----------------------------------------------------------------------

    /**
     * A price with a fraction cannot go into a whole number: the component reads null, listed once however many such
     * prices follow, and the security stays live; the message still arrives whole, with the fields it changed, so
     * that nothing else of it is lost.
     */
    @Test
    public void aValueANullableComponentCannotHoldReadsNullAndTheMessageArrives() {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<NullableWholePrice>> events = new CopyOnWriteArrayList<>();
        try (BloombergSession session = terminal.connect()) {
            Subscription<NullableWholePrice> subscription = session.subscribe(List.of(SECURITY),
                    NullableWholePrice.class, SubscriptionOptions.defaults().conflation(Conflation.CHANGED_ONLY),
                    events::add);
            CorrelationID id = terminal.correlationIdOf(SECURITY);

            terminal.push(id, quote -> quote.set("LAST_PRICE", 10.5));
            terminal.push(id, quote -> quote.set("LAST_PRICE", 11.5));
            terminal.pushRecorded(id, 3); // the ask and its size
            awaitDelivery(session);

            assertEquals(1, subscription.rejectedFields().size(), subscription.rejectedFields().toString());
            assertEquals("BAD_RESPONSE", subscription.rejectedFields().get(0).category());
            assertInstanceOf(Status.Live.class, subscription.status(SECURITY));
            List<NullableWholePrice> snapshots = snapshots(events);
            assertNull(snapshots.get(0).lastPrice());
            assertTrue(snapshots.get(snapshots.size() - 1).ask() != null, snapshots.toString());
        }
    }

    // ---- an element the library cannot read --------------------------------------------------------------------------

    /**
     * A field whose element the session could not read, as {@link SessionHandler} hands it over: the component reads
     * null and the field is listed with why, so the consumer hears that a value arrived and could not reach it. Every
     * field of the recorded subscriptions has a datatype the library reads, so the message is given to the session's
     * subscriptions directly.
     */
    @Test
    public void aDeclaredFieldThatCouldNotBeReadReadsNullAndIsListed() {
        FakeTerminal terminal = new FakeTerminal();
        Subscriptions subscriptions = new Subscriptions(new RecordedSession(terminal));
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
        SubscriptionImpl<Quote> subscription = new SubscriptionImpl<>(Snapshots.forRecord(Quote.class),
                SubscriptionOptions.defaults(), events::add, subscriptions, null, 1, closed -> {});
        subscription.start(List.of(SECURITY));

        subscriptions.dispatch(terminal.correlationIdOf(SECURITY), SubscriptionMessage.of(java.util.Map.of(
                "LAST_PRICE", new SubscriptionMessage.Unreadable("Not a valid date time")), java.time.Instant.now()));
        subscription.awaitDelivery();

        assertEquals(List.of("StatusChanged(Live)", "Update"), kinds(events));
        assertEquals(List.of(new Quote(null, null, null)), snapshots(events));
        assertEquals(1, subscription.rejectedFields().size(), subscription.rejectedFields().toString());
        FieldError error = subscription.rejectedFields().get(0);
        assertEquals("LAST_PRICE", error.field().name());
        assertTrue(error.message().contains("Not a valid date time"), error.message());
        subscription.close();
    }

    /**
     * An element no consumer declared that cannot be read costs nothing: the fields around it arrive.
     */
    @Test
    @Unrecorded("Bloomberg has never sent a value that cannot be read; the recorded summary here carries one more "
            + "element, a trade stamp that is a year on its own, which blpapi accepts")
    public void anUndeclaredElementThatCannotBeReadCostsNothing() {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Quote>> events = new CopyOnWriteArrayList<>();
        try (BloombergSession session = terminal.connect()) {
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), events::add);
            CorrelationID id = terminal.correlationIdOf(SECURITY);

            terminal.pushRecorded(id, 0, message -> withElement(message, invalidDate("TRADE_UPDATE_STAMP_RT")));
            awaitDelivery(session);

            assertEquals(List.of("StatusChanged(Live)", "Update"), kinds(events));
        }
    }

    static Recording.Element invalidDate(String name) {
        ObjectNode value = JsonNodeFactory.instance.objectNode();
        value.put("year", 2026).put("month", 9).put("day", 7).put("hour", 12).put("minute", 0).put("second", 0)
                .put("nanosecond", 0).put("offsetMinutes", 0);
        value.putArray("parts").add("YEAR");
        return new Recording.Element(name, "DATETIME", false, false, value, null, null);
    }

    /**
     * The message with that element in place of the one of the same name, or added at the end.
     */
    static Recording.Message withElement(Recording.Message message, Recording.Element element) {
        List<Recording.Element> children = new ArrayList<>();
        boolean replaced = false;
        for (Recording.Element child : java.util.Objects.requireNonNull(message.element().children())) {
            if (child.name().equals(element.name())) {
                children.add(element);
                replaced = true;
            } else {
                children.add(child);
            }
        }
        if (!replaced) children.add(element);
        Recording.Element root = new Recording.Element(message.element().name(), message.element().datatype(), false,
                false, null, children, null);
        return new Recording.Message(message.messageType(), message.topic(), message.correlationSlot(), root);
    }

    // ---- a record that will not build ------------------------------------------------------------------------------

    /**
     * A record whose constructor refuses the values fails that security for its consumer, which is told; another
     * consumer of the same security gets that message and the next one.
     */
    @Test
    public void aRecordThatWillNotBuildFailsItsSecurityAndNoOtherConsumerLosesAnything() {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Unlucky>> unlucky = new CopyOnWriteArrayList<>();
        List<SubscriptionEvent<Quote>> other = new CopyOnWriteArrayList<>();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Unlucky> subscription = session.subscribe(List.of(SECURITY), Unlucky.class,
                    SubscriptionOptions.defaults(), unlucky::add);
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), other::add);
            CorrelationID id = terminal.correlationIdOf(SECURITY);

            terminal.push(id, quote -> quote.set("LAST_PRICE", 13.0));
            terminal.push(id, quote -> quote.set("LAST_PRICE", 14.0));
            awaitDelivery(session);

            assertEquals(List.of("StatusChanged(Failed)", "Failed"), kinds(unlucky));
            assertTrue(((Status.Failed) subscription.status(SECURITY)).error().message().contains("not 13"),
                    subscription.status(SECURITY).toString());
            assertEquals(List.of(13.0, 14.0), snapshots(other).stream().map(Quote::lastPrice).toList());
            assertEquals(List.of(), terminal.unsubscribed(), "the other consumer keeps the subscription");
        }
    }

    /**
     * The same for a constructor whose assertion fails: the other consumer of the security still gets the message.
     */
    @Test
    public void aRecordWhoseAssertionFailsFailsItsSecurityAndNoOtherConsumerLosesAnything() {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Asserting>> asserting = new CopyOnWriteArrayList<>();
        List<SubscriptionEvent<Quote>> other = new CopyOnWriteArrayList<>();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Asserting> subscription = session.subscribe(List.of(SECURITY), Asserting.class,
                    SubscriptionOptions.defaults(), asserting::add);
            session.subscribe(List.of(SECURITY), Quote.class, SubscriptionOptions.defaults(), other::add);
            CorrelationID id = terminal.correlationIdOf(SECURITY);

            terminal.push(id, quote -> quote.set("LAST_PRICE", 13.0));
            terminal.push(id, quote -> quote.set("LAST_PRICE", 14.0));
            awaitDelivery(session);

            assertEquals(List.of("StatusChanged(Failed)", "Failed"), kinds(asserting));
            assertTrue(((Status.Failed) subscription.status(SECURITY)).error().message().contains("not 13"),
                    subscription.status(SECURITY).toString());
            assertEquals(List.of(13.0, 14.0), snapshots(other).stream().map(Quote::lastPrice).toList());
        }
    }

    /**
     * A security that failed for its only consumer is let go of: the subscription Bloomberg holds for it is
     * unsubscribed.
     */
    @Test
    public void aSecurityWhoseRecordWillNotBuildIsReleasedWhenNobodyElseReadsIt() {
        FakeTerminal terminal = new FakeTerminal();
        List<SubscriptionEvent<Unlucky>> events = new CopyOnWriteArrayList<>();
        try (BloombergSession session = terminal.connect()) {
            Subscription<Unlucky> subscription = session.subscribe(List.of(SECURITY), Unlucky.class,
                    SubscriptionOptions.defaults(), events::add);
            CorrelationID id = terminal.correlationIdOf(SECURITY);

            terminal.push(id, quote -> quote.set("LAST_PRICE", 13.0));
            terminal.push(id, quote -> quote.set("LAST_PRICE", 14.0));
            awaitDelivery(session);

            assertEquals(List.of("StatusChanged(Failed)", "Failed"), kinds(events));
            assertTrue(subscription.securities().isEmpty(), subscription.securities().toString());
            assertEquals(List.of(id), terminal.unsubscribed());
        }
    }
}
