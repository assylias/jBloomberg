package com.assylias.jbloomberg.facts;

import com.assylias.jbloomberg.facts.Blpapi.Feed;
import com.assylias.jbloomberg.facts.Blpapi.Seen;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Schema;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.Subscription;
import com.bloomberglp.blpapi.SubscriptionList;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The entitlement ids Bloomberg attaches to data, seen through blpapi alone on the Desktop API (blpapi 3.26.10.1, first
 * observed in November 2026): the {@code eidData} of a reference or historical answer, with and without
 * {@code returnEids}, and the {@code EID} element of a subscription message, asked for as a field or not. The ids
 * themselves, and the messages of each subscription, are written to {@code build/terminal-facts/entitlement-ids.txt}.
 * <p>
 * Run with {@code ./gradlew test -Pgroups=requires-bloomberg --tests "*EntitlementIdsFactsTest"}.
 */
@Tag("requires-bloomberg")
@SuppressWarnings("deprecation")
class EntitlementIdsFactsTest {

    private static final String REPORT = "entitlement-ids";
    private static final List<String> SECURITIES = List.of("IBM US Equity", "VOD LN Equity", "ESA Index");

    /**
     * With {@code returnEids}, every security's block of a reference answer has an {@code eidData} array of 32-bit
     * integers: one id for an equity ({@code 14003} for IBM US Equity, {@code 14014} for VOD LN Equity when first
     * observed), none for an index future (ESA Index). Without it, every {@code eidData} is empty.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void referenceAnswersCarryIdsForEquitiesAndNoneForAnIndexFuture() throws Exception {
        Session session = Blpapi.desktop(null, Blpapi.REFDATA);
        try {
            Map<String, List<Integer>> asked = eidData(answer(session, reference(session, true)));
            Map<String, List<Integer>> notAsked = eidData(answer(session, reference(session, false)));
            Blpapi.report(REPORT, "reference, returnEids=true: " + asked + "; not set: " + notAsked);
            assertEquals(SECURITIES, List.copyOf(asked.keySet()), "a security block without eidData");
            assertFalse(asked.get("IBM US Equity").isEmpty(), "no id for IBM US Equity: " + asked);
            assertFalse(asked.get("VOD LN Equity").isEmpty(), "no id for VOD LN Equity: " + asked);
            assertTrue(asked.get("ESA Index").isEmpty(), "ids for ESA Index: " + asked);
            for (Map.Entry<String, List<Integer>> e : notAsked.entrySet()) {
                assertTrue(e.getValue().isEmpty(), "ids without returnEids for " + e.getKey() + ": " + e.getValue());
            }
        } finally {
            session.stop();
        }
    }

    /**
     * With {@code returnEids}, the security's block of a historical answer has the same {@code eidData} as a reference
     * answer for an equity: one id.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void historicalAnswersCarryIdsForAnEquity() throws Exception {
        Session session = Blpapi.desktop(null, Blpapi.REFDATA);
        try {
            Request request = session.getService(Blpapi.REFDATA).createRequest("HistoricalDataRequest");
            request.append("securities", SECURITIES.get(0));
            request.append("fields", "PX_LAST");
            DateTimeFormatter format = DateTimeFormatter.BASIC_ISO_DATE;
            request.set("startDate", LocalDate.now(ZoneOffset.UTC).minusDays(10).format(format));
            request.set("endDate", LocalDate.now(ZoneOffset.UTC).format(format));
            request.set("returnEids", true);
            Map<String, List<Integer>> ids = eidData(answer(session, request));
            Blpapi.report(REPORT, "history, returnEids=true: " + ids);
            assertEquals(List.of(SECURITIES.get(0)), List.copyOf(ids.keySet()), "no eidData in the security block");
            assertFalse(ids.get(SECURITIES.get(0)).isEmpty(), "no id: " + ids);
        } finally {
            session.stop();
        }
    }

    /**
     * Two subscriptions to each security: one asks for {@code EID} as a field and one does not. Bloomberg accepts
     * {@code EID} as a field, with no exception in {@code SubscriptionStarted}, but no data message of either
     * subscription carries an {@code EID} element: on the Desktop API a subscription gives no entitlement id.
     */
    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void eidIsAcceptedAsASubscriptionFieldButNoMessageCarriesIt() throws Exception {
        Feed feed = new Feed();
        Session session = Blpapi.desktop(feed, Blpapi.MKTDATA);
        try {
            SubscriptionList list = new SubscriptionList();
            List<String> plain = List.of("LAST_PRICE", "BID", "ASK");
            List<String> withEid = List.of("LAST_PRICE", "BID", "ASK", "EID");
            for (int i = 0; i < SECURITIES.size(); i++) {
                list.add(new Subscription(SECURITIES.get(i), plain, List.of(), new CorrelationID(10 + i)));
                list.add(new Subscription(SECURITIES.get(i), withEid, List.of(), new CorrelationID(20 + i)));
            }
            session.subscribe(list);
            for (int i = 0; i < SECURITIES.size(); i++) {
                for (long cid : new long[]{10 + i, 20 + i}) {
                    assertTrue(feed.await(s -> s.has(cid) && s.isData(), Duration.ofSeconds(30)),
                            "no data for correlation " + cid);
                }
            }
            Thread.sleep(15_000);
            for (int i = 0; i < SECURITIES.size(); i++) {
                for (long cid : new long[]{10 + i, 20 + i}) {
                    List<Seen> seen = feed.of(cid);
                    assertFalse(seen.stream().anyMatch(s -> s.is("SubscriptionFailure")),
                            "correlation " + cid + " failed");
                    Element started = seen.stream().filter(s -> s.is("SubscriptionStarted")).findFirst()
                            .orElseThrow(() -> new AssertionError("no SubscriptionStarted for correlation " + cid))
                            .element();
                    String refused = "SubscriptionStarted exceptions " + started.getElement("exceptions")
                            .toString().replaceAll("\\s+", " ").trim();
                    assertEquals(0, started.getElement("exceptions").numValues(), refused);
                    List<Seen> data = seen.stream().filter(Seen::isData).toList();
                    List<Object> eids = new ArrayList<>();
                    for (Seen s : data) {
                        Element message = s.element();
                        if (!message.hasElement("EID")) continue;
                        Element eid = message.getElement("EID");
                        assertEquals(Schema.Datatype.INT32, eid.datatype(), "EID of " + SECURITIES.get(i));
                        eids.add(eid.isNull() ? "null" : eid.getValueAsInt32());
                    }
                    Blpapi.report(REPORT, "subscription " + SECURITIES.get(i) + (cid >= 20 ? " with" : " without")
                            + " EID among the fields: " + data.size() + " data messages, " + eids.size()
                            + " with an EID element " + eids.stream().distinct().toList() + "; " + refused);
                    assertTrue(eids.isEmpty(), "messages of " + SECURITIES.get(i) + " carry an EID: " + eids);
                }
            }
        } finally {
            session.stop();
        }
    }

    private static Request reference(Session session, boolean returnEids) {
        Request request = session.getService(Blpapi.REFDATA).createRequest("ReferenceDataRequest");
        for (String security : SECURITIES) request.append("securities", security);
        request.append("fields", "PX_LAST");
        if (returnEids) request.set("returnEids", true);
        return request;
    }

    /**
     * The messages of the answer to a request sent on a session with no handler of its own.
     */
    private static List<Message> answer(Session session, Request request) throws Exception {
        session.sendRequest(request, new CorrelationID(9_000));
        List<Message> messages = new ArrayList<>();
        while (true) {
            Event event = session.nextEvent(60_000);
            Event.EventType type = event.eventType();
            assertTrue(type != Event.EventType.TIMEOUT, "no answer in 60 s");
            if (type != Event.EventType.RESPONSE && type != Event.EventType.PARTIAL_RESPONSE) continue;
            for (Message m : event) messages.add(m);
            if (type == Event.EventType.RESPONSE) return messages;
        }
    }

    /**
     * The {@code eidData} of each security block that has one, by security. No block may carry a security error, and
     * every value must be a 32-bit integer.
     */
    private static Map<String, List<Integer>> eidData(List<Message> messages) {
        Map<String, List<Integer>> ids = new LinkedHashMap<>();
        for (Message m : messages) {
            assertFalse(m.hasElement("responseError"), Blpapi.oneLine(m));
            Element securityData = m.getElement("securityData");
            int count = securityData.isArray() ? securityData.numValues() : 1;
            for (int i = 0; i < count; i++) {
                Element block = securityData.isArray() ? securityData.getValueAsElement(i) : securityData;
                assertFalse(block.hasElement("securityError"), Blpapi.oneLine(m));
                if (!block.hasElement("eidData")) continue;
                Element eidData = block.getElement("eidData");
                assertTrue(eidData.isArray(), "eidData is not an array: " + eidData);
                String security = block.getElementAsString("security");
                List<Integer> values = ids.computeIfAbsent(security, s -> new ArrayList<>());
                for (int j = 0; j < eidData.numValues(); j++) {
                    assertEquals(Schema.Datatype.INT32, eidData.datatype(), "eidData of " + block);
                    values.add(eidData.getValueAsInt32(j));
                }
            }
        }
        return ids;
    }
}
