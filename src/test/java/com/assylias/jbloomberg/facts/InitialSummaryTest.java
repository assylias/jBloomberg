package com.assylias.jbloomberg.facts;

import com.assylias.jbloomberg.facts.Blpapi.Feed;
import com.assylias.jbloomberg.facts.Blpapi.Seen;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.Subscription;
import com.bloomberglp.blpapi.SubscriptionList;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The initial summary of a market data subscription (Desktop API, blpapi 3.26.10.1, first observed in November 2026,
 * on a Saturday, so with the values of the previous session).
 * <p>
 * The summary can be split over several messages, each with a different subset of the fields. All of them have the
 * market data event {@code SUMMARY/INITPAINT} and the recap type {@code SOLICITED}; the fragment type marks the first
 * one {@code START}, the last one {@code END}, those in between {@code INTERMEDIATE}, and a summary of one message
 * {@code NONE}. Updates, which may arrive between the messages of the summary, have the recap type {@code NONE}.
 * A field a security does not carry is absent from the summary, never present with a null value.
 * <p>
 * The securities of {@link #summaryOfTheSecuritiesYouChoose()} come from the environment variable
 * {@code SUMMARY_SECURITIES} (separated by semicolons) or the system property {@code summary.securities}, and are by
 * default {@value #DEFAULT_SECURITY}. Which of the fields each summary holds, and with which value, is written to
 * {@code build/terminal-facts/initial-summary.txt}: that is how to see whether a field that a security publishes only
 * later in the day, such as {@code VOLUME}, {@code BID} or {@code ASK}, is already in the summary before the first
 * trade. For the Gulf equities, before their opening (about 07:00 UTC, Sunday to Thursday):
 * <pre>{@code $env:SUMMARY_SECURITIES = '2222 AB Equity;QNBK QD Equity;ABK KK Equity'
 * ./gradlew test -Pgroups=requires-bloomberg --tests "*InitialSummaryTest.summaryOfTheSecuritiesYouChoose"}</pre>
 */
@Tag("requires-bloomberg")
@SuppressWarnings("deprecation")
class InitialSummaryTest {

    static final String DEFAULT_SECURITY = "IBM US Equity";

    private static final List<String> FIELDS = List.of("LAST_PRICE", "BID", "ASK", "VOLUME", "OPEN", "HIGH", "LOW",
            "BID_SIZE", "ASK_SIZE");

    private static List<String> chosenSecurities() {
        String text = System.getenv("SUMMARY_SECURITIES");
        if (text == null || text.isBlank()) text = System.getProperty("summary.securities", DEFAULT_SECURITY);
        return Arrays.stream(text.split(";")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /**
     * Subscribes to the securities and, once ten seconds have passed, returns what arrived for each of them.
     */
    private static Map<String, List<Seen>> subscribed(List<String> securities, Feed feed, Session session) throws Exception {
        SubscriptionList list = new SubscriptionList();
        for (int i = 0; i < securities.size(); i++) {
            list.add(new Subscription(securities.get(i), FIELDS, List.of("useGMT"), new CorrelationID(i)));
        }
        session.subscribe(list);
        Blpapi.await(() -> securities.size() == feed.where(s -> s.is("SubscriptionStarted") || s.is("SubscriptionFailure")).size(),
                Duration.ofSeconds(30));
        Thread.sleep(10_000);
        Map<String, List<Seen>> bySecurity = new LinkedHashMap<>();
        for (int i = 0; i < securities.size(); i++) bySecurity.put(securities.get(i), feed.of(i));
        return bySecurity;
    }

    private static List<Seen> summary(List<Seen> messages) {
        return messages.stream().filter(s -> s.isData() && s.recap().equals("SOLICITED")).toList();
    }

    private static Set<String> fieldsPresent(List<Seen> summary) {
        Set<String> present = new LinkedHashSet<>();
        for (Seen s : summary) {
            for (String field : FIELDS) {
                if (Blpapi.hasValue(s.element(), field)) present.add(field);
            }
        }
        return present;
    }

    /**
     * Checks, for each security of the choice, that its summary is bracketed by the fragment types as described above
     * and holds no null field, and writes down which fields it holds.
     */
    @Test
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    void summaryOfTheSecuritiesYouChoose() throws Exception {
        List<String> securities = chosenSecurities();
        Feed feed = new Feed();
        Session session = Blpapi.desktop(feed, Blpapi.MKTDATA);
        try {
            Map<String, List<Seen>> messages = subscribed(securities, feed, session);
            for (String security : securities) {
                List<Seen> all = messages.get(security);
                assertFalse(all.stream().anyMatch(s -> s.is("SubscriptionFailure")),
                        security + " was refused: " + all.stream().filter(s -> s.is("SubscriptionFailure"))
                                .map(s -> Blpapi.oneLine(s.message())).toList());
                List<Seen> summary = summary(all);
                assertFalse(summary.isEmpty(), security + ": no summary in 10 s");
                assertTrue(summary.get(0).fragment().equals("START") || summary.get(0).fragment().equals("NONE"),
                        security + ": the summary starts with fragment type " + summary.get(0).fragment());
                Seen last = summary.get(summary.size() - 1);
                assertTrue(last.fragment().equals("END") || last.fragment().equals("NONE"),
                        security + ": the summary ends with fragment type " + last.fragment());
                assertEquals(summary.size() == 1, last.fragment().equals("NONE"), security + ": " + summary.size()
                        + " messages, the last has fragment type " + last.fragment());
                for (Seen s : summary) {
                    assertEquals("SUMMARY/INITPAINT", s.marketDataEvent(), security);
                    for (String field : FIELDS) {
                        Element e = s.element();
                        assertTrue(!e.hasElement(field) || !e.getElement(field).isNull(), security + ": " + field + " is null");
                    }
                }
                for (Seen s : all) {
                    if (s.isData() && !s.recap().equals("SOLICITED")) {
                        assertEquals("NONE", s.recap(), security + ": " + s.marketDataEvent());
                        assertEquals("NONE", s.fragment(), security + ": " + s.marketDataEvent());
                    }
                }
                List<String> missing = new ArrayList<>(FIELDS);
                Set<String> present = fieldsPresent(summary);
                missing.removeAll(present);
                StringBuilder values = new StringBuilder();
                for (String field : present) {
                    for (Seen s : summary) {
                        if (Blpapi.hasValue(s.element(), field)) {
                            values.append(field).append('=').append(s.element().getElement(field).getValueAsString()).append(' ');
                            break;
                        }
                    }
                }
                Blpapi.report("initial-summary", security + ": " + summary.size() + " messages, fragments "
                        + summary.stream().map(Seen::fragment).toList() + ", " + all.stream().filter(Seen::isData).count()
                        + " data messages in all; absent from the summary: " + missing + "; values: " + values.toString().trim());
            }
        } finally {
            session.stop();
        }
    }

    /**
     * A field that a security does not carry is absent from its summary and from its updates, not present with a null
     * value: an index has no {@code VOLUME} and no quote sizes, a currency pair none either.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void aFieldTheSecurityDoesNotCarryIsAbsentNotNull() throws Exception {
        List<String> securities = List.of("SPX Index", "EURUSD Curncy");
        Feed feed = new Feed();
        Session session = Blpapi.desktop(feed, Blpapi.MKTDATA);
        try {
            Map<String, List<Seen>> messages = subscribed(securities, feed, session);
            for (String security : securities) {
                List<Seen> summary = summary(messages.get(security));
                assertFalse(summary.isEmpty(), security + ": no summary in 10 s");
                Set<String> present = fieldsPresent(summary);
                assertTrue(present.containsAll(List.of("LAST_PRICE", "BID", "ASK")), security + " holds only " + present);
                assertFalse(present.contains("VOLUME"), security + " holds VOLUME");
                for (Seen s : summary) {
                    assertFalse(s.element().hasElement("VOLUME"), () -> security + ": VOLUME is present");
                }
            }
        } finally {
            session.stop();
        }
    }

    /**
     * A security that does not exist is refused at the subscription with {@code SubscriptionFailure}, category
     * {@code BAD_SEC}, and no data follows. (A made-up ticker of the shape of a real one, such as ZZZZ US Equity, is on the contrary accepted and answered
     * with a placeholder summary with none of the fields, so the test uses a name of no shape at all.)
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void aSecurityThatDoesNotExistFailsWithBadSec() throws Exception {
        Feed feed = new Feed();
        Session session = Blpapi.desktop(feed, Blpapi.MKTDATA);
        try {
            SubscriptionList list = new SubscriptionList();
            list.add(new Subscription("NOT A SECURITY", FIELDS, List.of("useGMT"), new CorrelationID(1)));
            session.subscribe(list);
            assertTrue(feed.await(s -> s.is("SubscriptionFailure"), Duration.ofSeconds(30)), "no SubscriptionFailure");
            Seen failure = feed.where(s -> s.is("SubscriptionFailure")).get(0);
            assertEquals("BAD_SEC", failure.element().getElement("reason").getElementAsString("category"),
                    Blpapi.oneLine(failure.message()));
            Thread.sleep(3_000);
            assertTrue(feed.where(Seen::isData).isEmpty(), "data after the failure");
        } finally {
            session.stop();
        }
    }
}
