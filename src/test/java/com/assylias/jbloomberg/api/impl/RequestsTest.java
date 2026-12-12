package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Adjustment;
import com.assylias.jbloomberg.api.Bars;
import com.assylias.jbloomberg.api.Ccy;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.Fields;
import com.assylias.jbloomberg.api.History;
import com.assylias.jbloomberg.api.Ref;
import com.assylias.jbloomberg.api.TickType;
import com.assylias.jbloomberg.api.Ticks;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Name;
import com.bloomberglp.blpapi.Request;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import static com.assylias.jbloomberg.api.Adjustment.Type.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Ported from {@code ReferenceRequestBuilderTest}, {@code HistoricalRequestBuilderTest},
 * {@code AbstractIntradayRequestBuilderTest}, {@code IntradayBarRequestBuilderTest},
 * {@code PortfolioRequestBuilderTest} and {@code UserEntitlementsRequestBuilderTest}.
 * <p>
 * Those tests checked two things: that a builder rejects nonsense (null and empty tickers and fields, a start after an
 * end, a bar period outside Bloomberg's range), and that the options end up on the wire as Bloomberg expects. Both
 * still matter, so both are here; what has moved is where the validation lives. There is no builder any more: a
 * request's options are a {@link History} or a {@link Bars} record, which can hold any values a caller likes, so the
 * checks happen when the request is built, which is the last moment they can and the first moment they must.
 */
@Tag("unit")
public class RequestsTest {

    private static final LocalDate TODAY = LocalDate.of(2021, 6, 15);
    private static final Instant NOW = Instant.parse("2021-06-15T12:00:00Z");
    private static final List<Field<?>> ONE_FIELD = List.of(Fields.PX_LAST);
    private static final Map<String, String> NO_OVERRIDES = Map.of();

    private static Name n(String name) {
        return Name.getName(name);
    }

    /**
     * A request whose appended and set values are recorded, so a test can read back what would go on the wire.
     */
    private static final class Recorder {
        private final Request request = mock(Request.class, RETURNS_DEEP_STUBS);
        private final Map<String, List<String>> appended = new java.util.LinkedHashMap<>();

        Recorder(String... elements) {
            for (String name : elements) {
                List<String> values = new ArrayList<>();
                appended.put(name, values);
                Element element = mock(Element.class);
                doAnswer(invocation -> {
                    values.add(invocation.getArgument(0));
                    return null;
                }).when(element).appendValue(anyString());
                when(request.getElement(n(name))).thenReturn(element);
            }
        }

        List<String> appendedTo(String element) {
            return appended.get(element);
        }
    }

    // ---- securities and fields ------------------------------------------------------------------------------------

    @Test
    public void nullSecurities() {
        assertThrows(NullPointerException.class, () -> Requests.securities(null));
    }

    @Test
    public void securitiesContainingNull() {
        Collection<String> securities = java.util.Arrays.asList((String) null);
        assertThrows(NullPointerException.class, () -> Requests.securities(securities));
    }

    @Test
    public void noSecuritiesAreAnEmptyList() {
        assertEquals(List.of(), Requests.securities(List.of()));
    }

    @Test
    public void securitiesContainingAnEmptyString() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Requests.securities(List.of("")));
        assertTrue(e.getMessage().matches(".*empty\\sstring.*"), e.getMessage());
    }

    @Test
    public void nullFields() {
        assertThrows(NullPointerException.class, () -> Requests.fields(null));
    }

    @Test
    public void fieldsContainingNull() {
        Collection<Field<?>> fields = java.util.Arrays.asList((Field<?>) null);
        assertThrows(NullPointerException.class, () -> Requests.fields(fields));
    }

    @Test
    public void emptyFields() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Requests.fields(List.of()));
        assertTrue(e.getMessage().matches(".*empty.*"), e.getMessage());
    }

    @Test
    public void nullSecurity() {
        assertThrows(NullPointerException.class, () -> Requests.security(null));
    }

    @Test
    public void emptySecurity() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Requests.security(""));
        assertTrue(e.getMessage().matches(".*empty.*"), e.getMessage());
    }

    // ---- reference ------------------------------------------------------------------------------------------------

    @Test
    public void referenceRequestCarriesSecuritiesAndFields() {
        Recorder recorder = new Recorder("securities", "fields", "overrides");
        Requests.reference(recorder.request, List.of("IBM US Equity", "SIE GY Equity"),
                List.of(Fields.PX_LAST, Fields.NAME), NO_OVERRIDES);

        assertEquals(List.of("IBM US Equity", "SIE GY Equity"), recorder.appendedTo("securities"));
        assertEquals(List.of("PX_LAST", "NAME"), recorder.appendedTo("fields"));
    }

    @Test
    public void overridesGoOnTheWireAsFieldIdAndValue() {
        Recorder recorder = new Recorder("securities", "fields");
        Element overrides = mock(Element.class, RETURNS_DEEP_STUBS);
        when(recorder.request.getElement(n("overrides"))).thenReturn(overrides);

        Requests.reference(recorder.request, List.of("IBM US Equity"), ONE_FIELD, Map.of("EQY_FUND_CRNCY", "EUR"));

        verify(overrides.appendElement()).setElement(n("fieldId"), "EQY_FUND_CRNCY");
        verify(overrides.appendElement()).setElement(n("value"), "EUR");
    }

    // ---- override groups ------------------------------------------------------------------------------------------

    /**
     * Bloomberg has no per-field overrides on the wire, so fields travel in groups sharing the same overrides: one
     * request per group.
     */
    @Test
    public void fieldsAreGroupedByTheirOverrides() {
        Field<Double> thisYear = Fields.BEST_EPS.override("BEST_FPERIOD_OVERRIDE", "1FY");
        Field<Double> nextYear = Fields.BEST_EPS.override("BEST_FPERIOD_OVERRIDE", "2FY");
        Field<Double> alsoThisYear = Fields.PX_LAST.override("BEST_FPERIOD_OVERRIDE", "1FY");

        Map<Map<String, String>, List<Field<?>>> groups =
                Requests.groupByOverrides(List.of(thisYear, Fields.NAME, nextYear, alsoThisYear), NO_OVERRIDES);

        assertEquals(List.of(Map.of("BEST_FPERIOD_OVERRIDE", "1FY"), Map.of(), Map.of("BEST_FPERIOD_OVERRIDE", "2FY")),
                new ArrayList<>(groups.keySet()), "groups in order of first appearance");
        assertEquals(List.of(thisYear, alsoThisYear), groups.get(Map.of("BEST_FPERIOD_OVERRIDE", "1FY")));
        assertEquals(List.of(Fields.NAME), groups.get(Map.of()));
        assertEquals(List.of(nextYear), groups.get(Map.of("BEST_FPERIOD_OVERRIDE", "2FY")));
    }

    /**
     * Neither a field's override nor the request's wins: one key with two values cannot be sent, and Bloomberg
     * applies overrides to a whole request, so the call is refused, naming the key and both values.
     */
    @Test
    public void oneOverrideKeyWithTwoValuesOnAFieldAndTheRequestIsRefused() {
        Field<Double> eps = Fields.BEST_EPS.override("BEST_FPERIOD_OVERRIDE", "1FY");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Requests.groupByOverrides(
                List.of(eps, Fields.NAME), Ref.defaults().override("BEST_FPERIOD_OVERRIDE", "2FY").overrides()));
        assertTrue(e.getMessage().contains("BEST_FPERIOD_OVERRIDE") && e.getMessage().contains("1FY")
                && e.getMessage().contains("2FY") && e.getMessage().contains("BEST_EPS"), e.getMessage());
    }

    /**
     * The keys are compared once normalised, so a key spelt differently on the field and on the request is still
     * one key: refused with two values, one override with one.
     */
    @Test
    public void twoSpellingsOfOneOverrideKeyAreOneKey() {
        Field<Double> eps = Fields.BEST_EPS.override("best_fperiod_override", "1FY");
        assertThrows(IllegalArgumentException.class, () -> Requests.groupByOverrides(
                List.of(eps), Ref.defaults().override("BEST_FPERIOD_OVERRIDE", "2FY").overrides()));

        Map<Map<String, String>, List<Field<?>>> groups = Requests.groupByOverrides(
                List.of(eps, Fields.NAME), Ref.defaults().override("Best Fperiod Override", "1FY").overrides());
        assertEquals(1, groups.size(), "the same value on the field and the request is one override");
        assertEquals(List.of(eps, Fields.NAME), groups.get(Map.of("BEST_FPERIOD_OVERRIDE", "1FY")));
    }

    /**
     * Two spellings of one key on two fields make one group, so one request, rather than two requests asking the
     * same thing.
     */
    @Test
    public void fieldsWhoseOverridesDifferOnlyInSpellingShareAGroup() {
        Field<Double> eps = Fields.BEST_EPS.override("best_fperiod_override", "1FY");
        Field<Double> price = Fields.PX_LAST.override("BEST_FPERIOD_OVERRIDE", "1FY");
        assertEquals(1, Requests.groupByOverrides(List.of(eps, price), NO_OVERRIDES).size());
    }

    /**
     * A group's overrides are the field's in the order they were set, then the request's, so what goes on the wire
     * is the same from one run to the next.
     */
    @Test
    public void aGroupKeepsTheOrderOfItsOverrides() {
        List<String> keys = List.of("K", "J", "I", "H", "G", "F", "E", "D", "C", "B");
        Field<Double> field = Fields.BEST_EPS;
        for (String key : keys) field = field.override(key, "1");
        Map<Map<String, String>, List<Field<?>>> groups =
                Requests.groupByOverrides(List.of(field), Ref.defaults().override("A", "2").overrides());
        List<String> expected = new ArrayList<>(keys);
        expected.add("A");
        assertEquals(expected, List.copyOf(groups.keySet().iterator().next().keySet()));
    }

    @Test
    public void fieldsThatDifferOnlyByScaleShareAGroup() {
        Map<Map<String, String>, List<Field<?>>> groups =
                Requests.groupByOverrides(List.of(Fields.EQY_SH_OUT, Fields.EQY_SH_OUT.scaled(1e6)), NO_OVERRIDES);
        assertEquals(1, groups.size());
        assertEquals(2, groups.get(Map.of()).size());
    }

    // ---- history --------------------------------------------------------------------------------------------------

    @Test
    public void historyWithoutALimitSendsNoMaximumNumberOfPoints() {
        Recorder recorder = new Recorder("securities", "fields", "overrides");
        Requests.history(recorder.request, List.of("IBM US Equity"), ONE_FIELD, History.between(TODAY, TODAY), NO_OVERRIDES);
        verify(recorder.request, never()).set(n("maxDataPoints"), 0);
    }

    @Test
    public void historyRequestCarriesItsOptions() {
        Recorder recorder = new Recorder("securities", "fields", "overrides");
        History options = History.between(TODAY.minusYears(1), TODAY)
                .monthly()
                .fill(History.Fill.PREVIOUS_VALUE)
                .days(History.Days.ALL_CALENDAR_DAYS)
                .maxPoints(20)
                .currency(Ccy.of("GBp"));

        Requests.history(recorder.request, List.of("IBM US Equity"), ONE_FIELD, options, options.overrides());

        verify(recorder.request).set(n("periodicitySelection"), "MONTHLY");
        verify(recorder.request).set(n("periodicityAdjustment"), "ACTUAL");
        verify(recorder.request).set(n("nonTradingDayFillMethod"), "PREVIOUS_VALUE");
        verify(recorder.request).set(n("nonTradingDayFillOption"), "ALL_CALENDAR_DAYS");
        verify(recorder.request).set(n("maxDataPoints"), 20);
        verify(recorder.request).set(n("currency"), "GBp");
        verify(recorder.request).set(n("startDate"), "20200615");
        verify(recorder.request).set(n("endDate"), "20210615");
    }

    @ParameterizedTest @org.junit.jupiter.params.provider.EnumSource(History.PeriodAdjustment.class)
    public void thePeriodAdjustmentIsSentAsItIsNamed(History.PeriodAdjustment adjustment) {
        Recorder recorder = new Recorder("securities", "fields", "overrides");
        Requests.history(recorder.request, List.of("IBM US Equity"), ONE_FIELD,
                History.between(TODAY, TODAY).quarterly().periodAdjustment(adjustment), NO_OVERRIDES);
        verify(recorder.request).set(n("periodicityAdjustment"), adjustment.name());
    }

    @Test
    public void theElementsOfTheCallersOwnFollowTheOptions() {
        Request request = Schemas.service("//blp/refdata").createRequest("HistoricalDataRequest");
        Requests.history(request, List.of("IBM US Equity"), ONE_FIELD,
                History.between(TODAY, TODAY).with("calendarCodeOverride", "US"), NO_OVERRIDES);
        assertEquals("US", request.asElement().getElementAsString(n("calendarCodeOverride")));
    }

    /**
     * The three wire forms of the price adjustments: the terminal's own settings, which is what a request that says
     * nothing sends; the flags a request asks for, which turn the terminal's settings off; and no adjustment at all,
     * which is every element off.
     */
    static Object[][] adjustments() {
        // the request sets the flags as normal, abnormal, split, follow-DPDF
        return new Object[][] {
                {(UnaryOperator<History>) h -> h, false, false, false, true},
                {(UnaryOperator<History>) h -> h.adjustment(Adjustment.terminalDefaults()), false, false, false, true},
                {(UnaryOperator<History>) h -> h.adjustment(Adjustment.only(NORMAL_DIVIDENDS)), true, false, false, false},
                {(UnaryOperator<History>) h -> h.adjustment(Adjustment.only(ABNORMAL_DIVIDENDS)), false, true, false, false},
                {(UnaryOperator<History>) h -> h.adjustment(Adjustment.only(SPLITS)), false, false, true, false},
                {(UnaryOperator<History>) History::adjusted, true, true, true, false},
                {(UnaryOperator<History>) h -> h.adjustment(Adjustment.none()), false, false, false, false},
        };
    }

    @ParameterizedTest @MethodSource("adjustments")
    public void historyAdjustments(UnaryOperator<History> options, boolean normal, boolean abnormal, boolean split, boolean dpdf) {
        Recorder recorder = new Recorder("securities", "fields", "overrides");
        Requests.history(recorder.request, List.of("ABC"), ONE_FIELD, options.apply(History.between(TODAY, TODAY)), NO_OVERRIDES);

        verify(recorder.request).set(n("adjustmentNormal"), normal);
        verify(recorder.request).set(n("adjustmentAbnormal"), abnormal);
        verify(recorder.request).set(n("adjustmentSplit"), split);
        verify(recorder.request).set(n("adjustmentFollowDPDF"), dpdf);
    }

    // ---- intraday bars --------------------------------------------------------------------------------------------

    @Test
    public void barsRejectAnEndBeforeTheirStart() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Bars.between(NOW, NOW.minus(Duration.ofDays(1)), Duration.ofMinutes(1)));
        assertTrue(e.getMessage().matches(".*time.*"), e.getMessage());
    }

    @Test
    public void barsRejectAPeriodOutsideBloombergsRange() {
        assertThrows(IllegalArgumentException.class,
                () -> Bars.between(NOW, NOW, Duration.ZERO));
        assertThrows(IllegalArgumentException.class,
                () -> Bars.between(NOW, NOW, Duration.ofMinutes(1441)));
        assertThrows(IllegalArgumentException.class,
                () -> Bars.between(NOW, NOW, Duration.ofHours(25)));
    }

    @Test
    public void barsRejectAnIntervalThatIsNotAWholeNumberOfMinutes() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Bars.between(NOW, NOW, Duration.ofSeconds(90)));
        assertTrue(e.getMessage().contains("PT1M30S"), e.getMessage());
    }

    @Test
    public void barsAcceptTheWholeRange() {
        Bars.between(NOW, NOW, Duration.ofMinutes(1));
        Bars.between(NOW, NOW, Duration.ofDays(1));
        Bars.between(NOW, NOW, Duration.ofHours(24));
        Bars.between(NOW, NOW, Duration.ofDays(1));
        Bars.between(NOW, NOW, Duration.ofSeconds(60));
    }

    @Test
    public void barRequestCarriesItsOptions() {
        Request request = mock(Request.class);
        Requests.bars(request, "IBM US Equity",
                Bars.between(NOW.minus(Duration.ofDays(1)), NOW, Duration.ofHours(4)).eventType(Bars.EventType.BID).fillInitialBar(true));

        verify(request).set(n("security"), "IBM US Equity");
        verify(request).set(n("eventType"), "BID");
        verify(request).set(n("interval"), 240);
        verify(request).set(n("gapFillInitialBar"), true);
    }

    @ParameterizedTest @MethodSource("barAdjustments")
    public void barAdjustments(UnaryOperator<Bars> options, boolean normal, boolean abnormal, boolean split, boolean dpdf) {
        Request request = mock(Request.class);
        Requests.bars(request, "ABC", options.apply(Bars.between(NOW, NOW, Duration.ofMinutes(1))));

        verify(request).set(n("adjustmentNormal"), normal);
        verify(request).set(n("adjustmentAbnormal"), abnormal);
        verify(request).set(n("adjustmentSplit"), split);
        verify(request).set(n("adjustmentFollowDPDF"), dpdf);
    }

    static Object[][] barAdjustments() {
        return new Object[][] {
                {(UnaryOperator<Bars>) b -> b, false, false, false, true},
                {(UnaryOperator<Bars>) b -> b.adjustment(Adjustment.terminalDefaults()), false, false, false, true},
                {(UnaryOperator<Bars>) b -> b.adjustment(Adjustment.only(SPLITS)), false, false, true, false},
                {(UnaryOperator<Bars>) Bars::adjusted, true, true, true, false},
                {(UnaryOperator<Bars>) b -> b.adjustment(Adjustment.none()), false, false, false, false},
        };
    }

    // ---- intraday ticks -------------------------------------------------------------------------------------------

    @Test
    public void tickRequestCarriesItsTypesAndFlags() {
        Request request = mock(Request.class);
        Instant from = Instant.parse("2021-06-14T00:00:00Z");
        Instant to = Instant.parse("2021-06-15T00:00:00Z");

        Requests.ticks(request, "SPX Index",
                Ticks.between(from, to, TickType.TRADE, TickType.BID).conditionCodes(true).exchangeCodes(true));

        verify(request).set(n("security"), "SPX Index");
        verify(request).append(n("eventTypes"), "TRADE");
        verify(request).append(n("eventTypes"), "BID");
        verify(request).set(n("includeConditionCodes"), true);
        verify(request).set(n("includeExchangeCodes"), true);
    }

    // ---- field service --------------------------------------------------------------------------------------------

    @Test
    public void fieldInfoRequestCarriesTheIds() {
        Request request = mock(Request.class);
        Requests.fieldInfo(request, List.of("PX_LAST", "NAME"));
        verify(request).append(n("id"), "PX_LAST");
        verify(request).append(n("id"), "NAME");
        verify(request).set(n("returnFieldDocumentation"), false);
    }

    @Test
    public void fieldSearchRequestCarriesTheText() {
        Request request = mock(Request.class);
        Requests.fieldSearch(request, "last price");
        verify(request).set(n("searchSpec"), "last price");
        assertThrows(IllegalArgumentException.class, () -> Requests.fieldSearch(request, " "));
    }

    // ---- entitlements ---------------------------------------------------------------------------------------------

    @Test
    public void userEntitlementsRequestCarriesTheUuid() {
        Request request = mock(Request.class, RETURNS_DEEP_STUBS);
        Requests.userEntitlements(request, 1234);
        verify(request.getElement(n("userInfo"))).setElement(n("uuid"), 1234);
    }

    // ---- services -------------------------------------------------------------------------------------------------

    @Test
    public void everyRequestKnowsItsService() {
        assertEquals(ServiceUri.REFERENCE_DATA, RequestName.REFERENCE_DATA.service());
        assertEquals(ServiceUri.REFERENCE_DATA, RequestName.HISTORICAL_DATA.service());
        assertEquals(ServiceUri.REFERENCE_DATA, RequestName.INTRADAY_BAR.service());
        assertEquals(ServiceUri.REFERENCE_DATA, RequestName.INTRADAY_TICK.service());
        assertEquals(ServiceUri.FIELD_INFORMATION, RequestName.FIELD_INFO.service());
        assertEquals(ServiceUri.FIELD_INFORMATION, RequestName.FIELD_SEARCH.service());
        assertEquals(ServiceUri.AUTHORIZATION, RequestName.USER_ENTITLEMENTS.service());

        assertEquals("//blp/refdata", ServiceUri.REFERENCE_DATA.uri());
        assertEquals("//blp/mktdata", ServiceUri.MARKET_DATA.uri());
        assertEquals("//blp/apiflds", ServiceUri.FIELD_INFORMATION.uri());
        assertEquals("//blp/apiauth", ServiceUri.AUTHORIZATION.uri());
        assertEquals("HistoricalDataRequest", RequestName.HISTORICAL_DATA.toString());
        assertEquals("IntradayBarRequest", RequestName.INTRADAY_BAR.toString());
    }
}
