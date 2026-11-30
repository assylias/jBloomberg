package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Bloomberg;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.FieldData;
import com.assylias.jbloomberg.api.Fields;
import com.assylias.jbloomberg.api.History;
import com.assylias.jbloomberg.api.Ref;
import com.assylias.jbloomberg.api.Result;
import com.assylias.jbloomberg.api.Subscription;
import com.assylias.jbloomberg.api.SubscriptionOptions;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The entitlement ids Bloomberg attaches to the data of each security when a request sets {@code returnEids}, as
 * {@link Result#eids()} hands them over.
 */
@Tag("unit")
@Unrecorded("No answer to a request that sets returnEids was recorded, so the ids each security carries are made up")
class EntitlementIdsTest {

    private static final String IBM = "IBM US Equity";
    private static final String SIEMENS = "SIE GY Equity";
    private static final String FUTURE = "ESA Index";
    private static final LocalDate DAY = LocalDate.of(2026, 8, 24);
    private static final Ref WITH_EIDS = Ref.defaults().with("returnEids", true);
    private static final History WEEK_WITH_EIDS = History.between(DAY, DAY.plusDays(4)).with("returnEids", true);

    record Price(double pxLast) {}

    /**
     * A security's block with its last price and the ids given, and no {@code eidData} at all when none is given.
     */
    private static Invented.Seq security(String security, double price, int... eids) {
        Invented.Seq block = Invented.securityData(security);
        if (eids.length > 0) block.with(eidData(eids));
        return block.with(Invented.seq("fieldData").with(Invented.number("PX_LAST", price)));
    }

    private static Invented.Arr eidData(int... eids) {
        Invented.Arr ids = Invented.arr("eidData");
        for (int eid : eids) ids.add(Invented.integer("eidData", eid));
        return ids;
    }

    private static Element reference(Invented.Seq... securities) {
        Invented.Arr data = Invented.arr("securityData");
        for (Invented.Seq security : securities) data.add(security);
        return Invented.seq("ReferenceDataResponse").with(data).build();
    }

    private static Element history(int... eids) {
        Datetime date = new Datetime();
        date.setYear(DAY.getYear());
        date.setMonth(DAY.getMonthValue());
        date.setDayOfMonth(DAY.getDayOfMonth());
        return Invented.seq("HistoricalDataResponse")
                .with(Invented.securityData(IBM).with(eidData(eids)).with(Invented.arr("fieldData")
                        .add(Invented.seq("row").with(Invented.date("date", date))
                                .with(Invented.number("PX_LAST", 1.5)))))
                .build();
    }

    @Test
    void aReferenceRequestThatAsksForThemHasTheIdsOfEachSecurityInTheOrderAsked() {
        FakeTerminal terminal = new FakeTerminal().answersInvented(RequestName.REFERENCE_DATA,
                reference(security(IBM, 1.5, 14005, 14006), security(SIEMENS, 2.5)));
        try (BloombergSession session = terminal.connect()) {
            Result<Map<String, FieldData>> result = session.get(List.of(SIEMENS, IBM), List.of(Fields.PX_LAST),
                    WITH_EIDS);

            assertEquals(Map.of(IBM, Set.of(14005, 14006), SIEMENS, Set.of()), result.eids());
            assertEquals(List.of(SIEMENS, IBM), List.copyOf(result.eids().keySet()));
        }
    }

    @Test
    void recordsCarryThemToo() {
        FakeTerminal terminal = new FakeTerminal().answersInvented(RequestName.REFERENCE_DATA,
                reference(security(IBM, 1.5, 14005)));
        try (BloombergSession session = terminal.connect()) {
            Result<Map<String, Price>> result = session.get(List.of(IBM), Price.class, WITH_EIDS);

            assertEquals(1.5, result.value().get(IBM).pxLast());
            assertEquals(Map.of(IBM, Set.of(14005)), result.eids());
        }
    }

    @Test
    void aSecurityBloombergRefusedHasNone() {
        FakeTerminal terminal = new FakeTerminal().answersInvented(RequestName.REFERENCE_DATA, reference(
                security(IBM, 1.5, 14005),
                Invented.securityData("XXX").with(Invented.errorInfo("securityError", "BAD_SEC", "INVALID_SECURITY",
                        15, "Unknown/Invalid Security"))));
        try (BloombergSession session = terminal.connect()) {
            Result<Map<String, FieldData>> result = session.get(List.of(IBM, "XXX"), List.of(Fields.PX_LAST),
                    WITH_EIDS);

            assertEquals(Map.of(IBM, Set.of(14005)), result.eids());
        }
    }

    /**
     * A call sends one request per set of overrides, and a security's ids are those of all its answers.
     */
    @Test
    void theIdsOfSeveralAnswersAreJoined() {
        Parsers.Reference parser = new Parsers.Reference(List.of(Fields.PX_LAST), true);

        parser.add(reference(security(IBM, 1.5, 14005)));
        parser.add(reference(security(IBM, 1.5, 7, 14005)));

        assertEquals(Map.of(IBM, Set.of(7, 14005)), parser.result().eids());
    }

    /**
     * Bloomberg sends an empty {@code eidData} for every security of a request that does not ask for ids, which
     * would read as data that needs no entitlement: there is no entry at all instead.
     */
    @Test
    void aRequestThatDoesNotAskForThemHasNone() {
        try (BloombergSession session = new FakeTerminal().connect()) {
            Result<Map<String, FieldData>> result = session.get(List.of(IBM, SIEMENS), List.of(Fields.PX_LAST));

            assertEquals(Set.of(IBM, SIEMENS), result.value().keySet());
            assertTrue(result.eids().isEmpty(), result.eids().toString());
        }
    }

    @Test
    void aHistoricalRequestThatAsksForThemHasThemToo() {
        FakeTerminal terminal = new FakeTerminal().answersInvented(RequestName.HISTORICAL_DATA, history(14005, 7));
        try (BloombergSession session = terminal.connect()) {
            Result<Map<String, NavigableMap<LocalDate, Price>>> records = session.history(List.of(IBM), Price.class,
                    WEEK_WITH_EIDS);
            Result<Map<String, NavigableMap<LocalDate, Double>>> series = session.history(List.of(IBM),
                    Fields.PX_LAST, WEEK_WITH_EIDS);

            assertEquals(1.5, records.value().get(IBM).get(DAY).pxLast());
            assertEquals(Map.of(IBM, Set.of(14005, 7)), records.eids());
            assertEquals(Map.of(IBM, Set.of(14005, 7)), series.eids());
        }
    }

    /**
     * Records that read the {@code EID} field of a subscription message, as a field like any other.
     */
    record Live(@Nullable Double lastPrice, @Nullable Integer eid) {}

    /**
     * What the library hands over on the Desktop API, printed for the person running it: the ids of a reference
     * request that sets {@code returnEids}, and the {@code EID} a subscription record reads, with the fields Bloomberg
     * refused. Only the shape of the answer is asserted.
     */
    @Test
    @Tag("requires-bloomberg")
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    void onTheTerminalAReferenceRequestAndASubscriptionHandOverTheirIds() throws Exception {
        try (BloombergSession session = Bloomberg.connect(Connection.desktop())) {
            Result<Map<String, FieldData>> result = session.get(List.of(IBM, FUTURE), List.of(Fields.PX_LAST),
                    WITH_EIDS);
            System.out.println("Result.eids() on the Desktop API: " + result.eids());
            assertEquals(result.value().keySet(), result.eids().keySet());

            try (Subscription<Live> subscription = session.subscribe(List.of(FUTURE), Live.class,
                    SubscriptionOptions.defaults(), event -> { })) {
                Thread.sleep(15_000);
                System.out.println("Subscription to " + FUTURE + " on the Desktop API: latest "
                        + subscription.latest(FUTURE) + ", refused " + subscription.rejectedFields());
            }
        }
    }
}
