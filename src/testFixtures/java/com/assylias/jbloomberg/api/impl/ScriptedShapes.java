package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Bar;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.SessionState;
import com.assylias.jbloomberg.api.Tick;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Name;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * The responses the consumer fake answers with: a recorded response of the same operation, carrying the values the
 * consumer scripted.
 * <p>
 * Nothing here builds an element Bloomberg has not sent. A scripted value takes the recorded element of its datatype
 * and is put in it under the scripted field's name, which is the one rename the recordings allow and only inside a
 * {@code fieldData}; a row of a bulk field, a bar, a tick or a real-time message is the recorded one with its own
 * values replaced. A value whose datatype no recording carries in that place fails saying which datatypes it does,
 * because a fake that answered it would be inventing what Bloomberg sends.
 * <p>
 * The recordings are named here by the request that produced them, so the shape a consumer sees can be traced to the
 * exchange it came from.
 */
final class ScriptedShapes {

    private static final String REFERENCE_DATA_SERVICE = "//blp/refdata";
    private static final String FIELD_SERVICE = "//blp/apiflds";

    /**
     * The reference response every scripted reference value comes out of: one security, a field of each datatype the
     * service answered with, a bulk field, and the exception of a field it does not know.
     */
    private static final Request REFERENCE = request(REFERENCE_DATA_SERVICE,
            """
            ReferenceDataRequest
            securities[0] = SIE GY Equity
            fields[0] = PX_LAST
            fields[1] = NAME
            fields[2] = CIE_DES_NUM_LINES
            fields[3] = NUM_OF_EMPLOYEES
            fields[4] = ID_BB_PRIM_SECURITY_FLAG
            fields[5] = LAST_UPDATE_DT
            fields[6] = LAST_UPDATE
            fields[7] = TRADING_DAY_START_TIME_EOD
            fields[8] = DVD_HIST
            overrides[0].fieldId = DVD_END_DT
            overrides[0].value = 20260630
            overrides[1].fieldId = DVD_START_DT
            overrides[1].value = 20260101
            """);

    /**
     * The reference response that carries a security Bloomberg rejected, which is where a scripted security error
     * comes from.
     */
    private static final Request REFERENCE_WITH_A_BAD_SECURITY = request(REFERENCE_DATA_SERVICE,
            """
            ReferenceDataRequest
            securities[0] = IBM US Equity
            securities[1] = SIE GY Equity
            securities[2] = XXX
            fields[0] = PX_LAST
            """);

    /**
     * The reference response that carries a field that does not apply to the security, which is where a scripted
     * field error saying so comes from.
     */
    private static final Request REFERENCE_OF_A_FIELD_NOT_APPLICABLE = request(REFERENCE_DATA_SERVICE,
            """
            ReferenceDataRequest
            securities[0] = EUR Curncy
            fields[0] = EQY_SH_OUT
            """);

    /**
     * A week of daily history: the rows a scripted series comes out of.
     */
    private static final Request HISTORY = request(REFERENCE_DATA_SERVICE,
            """
            HistoricalDataRequest
            securities[0] = IBM US Equity
            fields[0] = PX_LAST
            startDate = 20260824
            endDate = 20260830
            returnRelativeDate = false
            periodicityAdjustment = ACTUAL
            periodicitySelection = DAILY
            nonTradingDayFillOption = ACTIVE_DAYS_ONLY
            nonTradingDayFillMethod = NIL_VALUE
            adjustmentNormal = false
            adjustmentAbnormal = false
            adjustmentSplit = false
            adjustmentFollowDPDF = true
            """);

    /**
     * The history of a field Bloomberg keeps none of, which is what it answers for anything but a number.
     */
    private static final Request HISTORY_OF_A_REFUSED_FIELD = request(REFERENCE_DATA_SERVICE,
            """
            HistoricalDataRequest
            securities[0] = IBM US Equity
            fields[0] = NAME
            startDate = 20260824
            endDate = 20260830
            returnRelativeDate = false
            periodicityAdjustment = ACTUAL
            periodicitySelection = DAILY
            nonTradingDayFillOption = ACTIVE_DAYS_ONLY
            nonTradingDayFillMethod = NIL_VALUE
            adjustmentNormal = false
            adjustmentAbnormal = false
            adjustmentSplit = false
            adjustmentFollowDPDF = true
            """);

    /**
     * The history of a field Bloomberg does not know, {@link #UNKNOWN_FIELD_ID}: it is refused with the subcategory and
     * code of a field Bloomberg keeps no history of, and a message of its own.
     */
    private static final Request HISTORY_OF_AN_UNKNOWN_FIELD = request(REFERENCE_DATA_SERVICE,
            """
            HistoricalDataRequest
            securities[0] = IBM US Equity
            fields[0] = PX_LAST
            fields[1] = DVD_HIST
            fields[2] = XXX
            startDate = 20210615
            endDate = 20210615
            returnRelativeDate = false
            periodicityAdjustment = ACTUAL
            periodicitySelection = DAILY
            nonTradingDayFillOption = ALL_CALENDAR_DAYS
            nonTradingDayFillMethod = PREVIOUS_VALUE
            adjustmentNormal = false
            adjustmentAbnormal = false
            adjustmentSplit = false
            adjustmentFollowDPDF = true
            """);

    /**
     * The field of {@link #HISTORY_OF_AN_UNKNOWN_FIELD} that Bloomberg does not know.
     */
    private static final String UNKNOWN_FIELD_ID = "XXX";

    private static final Request HISTORY_OF_A_BAD_SECURITY = request(REFERENCE_DATA_SERVICE,
            """
            HistoricalDataRequest
            securities[0] = XXX
            fields[0] = PX_LAST
            startDate = 20260824
            endDate = 20260830
            returnRelativeDate = false
            periodicityAdjustment = ACTUAL
            periodicitySelection = DAILY
            nonTradingDayFillOption = ACTIVE_DAYS_ONLY
            nonTradingDayFillMethod = NIL_VALUE
            adjustmentNormal = false
            adjustmentAbnormal = false
            adjustmentSplit = false
            adjustmentFollowDPDF = true
            """);

    private static final Request BARS = request(REFERENCE_DATA_SERVICE,
            """
            IntradayBarRequest
            security = SPX Index
            eventType = TRADE
            startDateTime = 2026-08-27T00:00:00.000000000+00:00
            endDateTime = 2026-09-03T00:00:00.000000000+00:00
            interval = 60
            gapFillInitialBar = false
            adjustmentNormal = false
            adjustmentAbnormal = false
            adjustmentSplit = false
            adjustmentFollowDPDF = true
            """);

    /**
     * Trades with their condition and exchange codes, so that a scripted tick can carry them or leave them out.
     */
    private static final Request TICKS = request(REFERENCE_DATA_SERVICE,
            """
            IntradayTickRequest
            security = IBM US Equity
            startDateTime = 2026-09-03T14:00:00.000000000+00:00
            endDateTime = 2026-09-03T14:00:30.000000000+00:00
            eventTypes[0] = TRADE
            includeConditionCodes = true
            includeExchangeCodes = true
            """);

    /**
     * The intraday responses to a security Bloomberg rejects, which is what a scripted security error answers an
     * intraday request with: the whole response is an error, since one asks about one security.
     */
    private static final Request BARS_REFUSED = request(REFERENCE_DATA_SERVICE,
            """
            IntradayBarRequest
            security = XXX
            eventType = TRADE
            startDateTime = 2026-08-27T00:00:00.000000000+00:00
            endDateTime = 2026-09-03T00:00:00.000000000+00:00
            interval = 60
            gapFillInitialBar = false
            adjustmentNormal = false
            adjustmentAbnormal = false
            adjustmentSplit = false
            adjustmentFollowDPDF = true
            """);

    private static final Request TICKS_REFUSED = request(REFERENCE_DATA_SERVICE,
            """
            IntradayTickRequest
            security = XXX
            startDateTime = 2026-09-03T13:00:00.000000000+00:00
            endDateTime = 2026-09-03T13:00:05.000000000+00:00
            eventTypes[0] = TRADE
            includeConditionCodes = false
            includeExchangeCodes = false
            """);

    /**
     * The field id of {@link #OVERRIDE_REFUSED}'s override, which Bloomberg's message names.
     */
    private static final String UNKNOWN_OVERRIDE = "BEST_FPERIOD_OVERRIDEX";

    /**
     * The reference response to an override whose field id Bloomberg does not know: the whole answer is an error.
     */
    private static final Request OVERRIDE_REFUSED = request(REFERENCE_DATA_SERVICE,
            """
            ReferenceDataRequest
            securities[0] = IBM US Equity
            fields[0] = BEST_EPS
            overrides[0].fieldId = %s
            overrides[0].value = 1FY
            """.formatted(UNKNOWN_OVERRIDE));

    /**
     * The historical response to an override whose field id Bloomberg does not know: the whole answer is an error, with
     * a subcategory and code of its own and a message that does not name the override.
     */
    private static final Request HISTORY_OVERRIDE_REFUSED = request(REFERENCE_DATA_SERVICE,
            """
            HistoricalDataRequest
            securities[0] = IBM US Equity
            fields[0] = PX_LAST
            startDate = 20260824
            endDate = 20260830
            returnRelativeDate = false
            overrides[0].fieldId = %s
            overrides[0].value = 1FY
            periodicityAdjustment = ACTUAL
            periodicitySelection = DAILY
            nonTradingDayFillOption = ACTIVE_DAYS_ONLY
            nonTradingDayFillMethod = NIL_VALUE
            adjustmentNormal = false
            adjustmentAbnormal = false
            adjustmentSplit = false
            adjustmentFollowDPDF = true
            """.formatted(UNKNOWN_OVERRIDE));

    /**
     * A field of the catalogue with its categories and its overrides, which a scripted {@link Field.Info} is put in.
     */
    private static final Request FIELD = request(FIELD_SERVICE,
            "FieldSearchRequest\nsearchSpec = PX_LAST\nreturnFieldDocumentation = false\n");

    /**
     * A field the catalogue does not know, which is what an unscripted field answers with.
     */
    private static final Request UNKNOWN_FIELD = request(FIELD_SERVICE,
            "FieldInfoRequest\nid[0] = XXX\nreturnFieldDocumentation = false\n");

    /**
     * The answer each operation the typed API does not know takes its message shape from, named here so that a
     * recording added later never changes what a consumer of that operation gets.
     */
    private static final Map<String, Request> ANY_RESPONSES = Map.of("instrumentListRequest",
            request("instrumentListRequest", "//blp/instruments", """
                    InstrumentListRequest
                    query = IBM
                    yellowKeyFilter = YK_FILTER_NONE
                    languageOverride = LANG_OVERRIDE_NONE
                    maxResults = 10
                    """));

    /**
     * The subscription every real-time message comes out of, and the one Bloomberg refused, which a scripted failure
     * comes out of.
     */
    private static final String SUBSCRIPTION = "ESA Index?fields=LAST_PRICE,ASK,ASK_SIZE,TRADE_UPDATE_STAMP_RT,"
            + "BID_UPDATE_STAMP_RT,ASK_UPDATE_STAMP_RT,EVENT_TIME,TIME&useGMT";
    private static final String REFUSED_SUBSCRIPTION = "ZZZZZZ Equity?fields=BID,TRADE_UPDATE_STAMP_RT,"
            + "BID_UPDATE_STAMP_RT,ASK_UPDATE_STAMP_RT,EVENT_TIME,TIME&useGMT";

    /**
     * The subscription that was open while a terminal was logged out and back in, which the messages Bloomberg sends
     * every subscription around an outage come out of.
     */
    private static final String SUBSCRIPTION_THROUGH_AN_OUTAGE = "manual-esa-index-through-an-outage-with-auto-restart";

    /**
     * The session sequences the states come out of: a start, and an outage a terminal was logged out of and back in
     * to, which carries the connection going down and coming up and the session ending.
     */
    private static final String SESSION_STARTED = "started";
    private static final String SESSION_OUTAGE = "manual-terminal-logged-out-and-back-without-auto-restart";
    private static final String SERVICE_NOT_OPENED = "service-that-does-not-exist";

    private static final String SECURITY_DATA = "securityData";
    private static final String SEQUENCE_NUMBER = "sequenceNumber";
    private static final String FIELD_DATA = "fieldData";
    private static final String FIELD_EXCEPTIONS = "fieldExceptions";
    private static final String FIELD_INFO = "fieldInfo";
    private static final String SECURITY = "security";
    private static final String SECURITY_ERROR = "securityError";
    private static final String RESPONSE_ERROR = "responseError";
    private static final String FIELD_ID = "fieldId";
    private static final String CATEGORY = "category";
    private static final String MESSAGE = "message";
    private static final String DESCRIPTION = "description";
    private static final String DATE = "date";
    private static final String BAR_DATA = "barData";
    private static final String BAR_TICK_DATA = "barTickData";
    private static final String TICK_DATA = "tickData";
    private static final String CONDITION_CODES = "conditionCodes";
    private static final String EXCHANGE_CODE = "exchangeCode";
    private static final String MARKET_DATA_EVENTS = "MarketDataEvents";

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /**
     * Every recording read in this process, since a recording answers the same however often it is replayed.
     */
    private static final Map<Path, Recording> recordings = new ConcurrentHashMap<>();

    /**
     * A recording named by the request that produced it: its operation, the folder it lives in, and the canonical text
     * its key is the hash of.
     */
    private record Request(String operation, String text) {}

    /**
     * A request of an operation named as its body is, sent as the session to that service, from its canonical text
     * without the service and identity lines: the body's line, then the element lines.
     */
    private static Request request(String service, String text) {
        return request(text.substring(0, text.indexOf('\n')), service, text);
    }

    private static Request request(String operation, String service, String text) {
        int end = text.indexOf('\n');
        return new Request(operation, text.substring(0, end) + "\nservice: " + service + "\nidentity: session"
                + text.substring(end));
    }

    /**
     * What Bloomberg said about a security or a request it would not answer.
     */
    record Failed(String category, String message) {}

    /**
     * Why Bloomberg refuses a field of a security. Each has its own recorded answer, with its own category, subcategory
     * and message.
     */
    enum Refusal {

        /**
         * The field does not apply to the security, which the library reads as a missing value.
         */
        NOT_APPLICABLE,

        /**
         * Bloomberg does not know the field: an error of its own in reference data, a refusal that differs from that of
         * a field with no history only by its message in a history, and the refusal of a whole request that overrides
         * it.
         */
        INVALID_FIELD
    }

    private ScriptedShapes() {
    }

    // ---- reference data -------------------------------------------------------------------------------------------

    /**
     * What a consumer scripted for one security of a reference request.
     *
     * @param error       why Bloomberg rejects the security as a whole, or null
     * @param values      the scripted value of each field, by field name
     * @param refusals    why Bloomberg refuses a field of this security, by field name
     */
    record Security(String security, @Nullable Failed error, Map<String, Object> values,
                    Map<String, Refusal> refusals) {}

    /**
     * A {@code ReferenceDataResponse} holding a block per security, numbered in the order the request named them: the
     * values scripted for it, or why Bloomberg rejects it.
     *
     * @param overrides the fields the request overrides: one Bloomberg does not know fails the whole request, as
     *                  Bloomberg fails a request whose override it refuses
     */
    static Recording.Element reference(List<String> fields, List<String> overrides, List<Security> securities) {
        for (String override : overrides) {
            for (Security security : securities) {
                if (security.refusals().get(override) == Refusal.INVALID_FIELD) return overrideRefused(override);
            }
        }
        List<Recording.Element> blocks = new ArrayList<>();
        for (int i = 0; i < securities.size(); i++) {
            Security security = securities.get(i);
            Failed error = security.error();
            Recording.Element block = error != null
                    ? errorBlock(security.security(), error)
                    : valueBlock(fields, security);
            blocks.add(childOrNull(block, SEQUENCE_NUMBER) == null ? block : set(block, SEQUENCE_NUMBER, i));
        }
        Recording.Element response = referenceResponse();
        return replace(response, SECURITY_DATA, array(child(response, SECURITY_DATA), blocks));
    }

    /**
     * What Bloomberg answers for a security it does not know.
     */
    static Failed unknownSecurity() {
        Recording.Element error = child(referenceErrorBlock(), SECURITY_ERROR);
        return new Failed(text(child(error, CATEGORY)), text(child(error, MESSAGE)));
    }

    private static String text(Recording.Element element) {
        JsonNode value = element.value();
        if (value == null) throw new AssertionError("The recorded " + element.name() + " has no value");
        return value.asText();
    }

    private static Recording.Element valueBlock(List<String> fields, Security security) {
        Recording.Element template = referenceBlock();
        Recording.Element fieldData = child(template, FIELD_DATA);
        List<Recording.Element> values = new ArrayList<>();
        List<Recording.Element> exceptions = new ArrayList<>();
        for (String field : fields) {
            Refusal refused = security.refusals().get(field);
            if (refused != null) {
                exceptions.add(fieldException(field, refused));
                continue;
            }
            Object value = security.values().get(field);
            if (value == null) continue;
            values.add(named(fieldData, field, value, "the reference response"));
        }
        Recording.Element block = replace(template, SECURITY, string(child(template, SECURITY), security.security()));
        block = replace(block, FIELD_DATA, sequence(fieldData, values));
        return replace(block, FIELD_EXCEPTIONS, array(child(template, FIELD_EXCEPTIONS), exceptions));
    }

    /**
     * The block of a security Bloomberg rejected, with its own category and message.
     */
    private static Recording.Element errorBlock(String security, Failed error) {
        Recording.Element template = referenceErrorBlock();
        Recording.Element block = replace(template, SECURITY, string(child(template, SECURITY), security));
        return replace(block, SECURITY_ERROR, failed(child(template, SECURITY_ERROR), error));
    }

    /**
     * One entry of {@code fieldExceptions}: the field Bloomberg refused, with the recorded reason of that refusal.
     */
    private static Recording.Element fieldException(String field, Refusal refused) {
        Recording.Element template = referenceFieldException(refused);
        return replace(template, FIELD_ID, string(child(template, FIELD_ID), field));
    }

    /**
     * The recorded refusal of a field in a reference response. The two refusals share a category and differ in their
     * subcategory and message; only that of a field that does not apply is read as a missing value.
     */
    private static Recording.Element referenceFieldException(Refusal refused) {
        Recording.Element block = switch (refused) {
            case NOT_APPLICABLE -> values(child(response(REFERENCE_OF_A_FIELD_NOT_APPLICABLE), SECURITY_DATA)).get(0);
            case INVALID_FIELD -> referenceBlock();
        };
        return values(child(block, FIELD_EXCEPTIONS)).get(0);
    }

    /**
     * Bloomberg's refusal of a whole request that overrides a field it does not know, naming that field.
     */
    private static Recording.Element overrideRefused(String field) {
        Recording.Element response = response(OVERRIDE_REFUSED);
        Recording.Element error = child(response, RESPONSE_ERROR);
        Recording.Element message = child(error, MESSAGE);
        String named = text(message).replace(UNKNOWN_OVERRIDE, field);
        return replace(response, RESPONSE_ERROR, replace(error, MESSAGE, string(message, named)));
    }

    /**
     * A recorded error element with the category and the text a consumer chose. Bloomberg spells the text
     * {@code message} on a request error and {@code description} on a subscription failure, and each element keeps
     * the spelling it was recorded with.
     */
    private static Recording.Element failed(Recording.Element template, Failed error) {
        Recording.Element info = replace(template, CATEGORY, string(child(template, CATEGORY), error.category()));
        String text = childOrNull(template, MESSAGE) != null ? MESSAGE : DESCRIPTION;
        return replace(info, text, string(child(template, text), error.message()));
    }

    // ---- historical data ------------------------------------------------------------------------------------------

    /**
     * A {@code HistoricalDataResponse} for one security: a row per date, and the exception of every field Bloomberg
     * keeps no history of or that has a scripted refusal. Bloomberg answers a historical request one security per
     * message, so each security has one.
     *
     * @param rows     the value of each field on each date, in date order
     * @param refused  the fields no row can carry, each with the reason the recording gives
     * @param refusals the fields no row carries, each with the refusal scripted for it: a field that does not apply
     *                 gets Bloomberg's refusal of a field it keeps no history of, and a field Bloomberg does not know
     *                 gets Bloomberg's refusal of an unknown field in a history, which shares that subcategory and code
     *                 and says "Invalid field"
     */
    static Recording.Element history(String security, NavigableMap<LocalDate, Map<String, Object>> rows,
                                     List<String> refused, Map<String, Refusal> refusals, @Nullable Failed error) {
        Recording.Element response = historyResponse();
        Recording.Element template = child(response, SECURITY_DATA);
        if (error != null) {
            Recording.Element block = historyErrorBlock();
            block = replace(block, SECURITY, string(child(block, SECURITY), security));
            block = replace(block, SECURITY_ERROR, failed(child(block, SECURITY_ERROR), error));
            return replace(response, SECURITY_DATA, block);
        }
        Recording.Element rowTemplate = values(child(template, FIELD_DATA)).get(0);
        List<Recording.Element> built = new ArrayList<>();
        rows.forEach((date, values) -> {
            List<Recording.Element> children = new ArrayList<>();
            children.add(date(child(rowTemplate, DATE), date));
            values.forEach((field, value) ->
                    children.add(named(rowTemplate, field, value, "a historical row")));
            built.add(sequence(rowTemplate, children));
        });
        List<Recording.Element> exceptions = new ArrayList<>();
        for (String field : refused) exceptions.add(historyFieldException(field));
        refusals.forEach((field, reason) -> exceptions.add(switch (reason) {
            case NOT_APPLICABLE -> historyFieldException(field);
            case INVALID_FIELD -> unknownHistoryFieldException(field);
        }));
        Recording.Element block = replace(template, SECURITY, string(child(template, SECURITY), security));
        block = replace(block, FIELD_DATA, array(child(template, FIELD_DATA), built));
        block = replace(block, FIELD_EXCEPTIONS, array(child(template, FIELD_EXCEPTIONS), exceptions));
        return replace(response, SECURITY_DATA, block);
    }

    /**
     * The exception Bloomberg answers a historical request for a field it keeps no history of, under another field's
     * name: what it says about one such field is what it says about them all.
     */
    private static Recording.Element historyFieldException(String field) {
        Recording.Element block = child(response(HISTORY_OF_A_REFUSED_FIELD), SECURITY_DATA);
        Recording.Element template = values(child(block, FIELD_EXCEPTIONS)).get(0);
        return replace(template, FIELD_ID, string(child(template, FIELD_ID), field));
    }

    /**
     * The exception Bloomberg answers a historical request for a field it does not know, under another field's name.
     */
    private static Recording.Element unknownHistoryFieldException(String field) {
        Recording.Element block = child(response(HISTORY_OF_AN_UNKNOWN_FIELD), SECURITY_DATA);
        for (Recording.Element template : values(child(block, FIELD_EXCEPTIONS))) {
            if (text(child(template, FIELD_ID)).equals(UNKNOWN_FIELD_ID)) {
                return replace(template, FIELD_ID, string(child(template, FIELD_ID), field));
            }
        }
        throw new AssertionError("The recorded history of an unknown field refuses no " + UNKNOWN_FIELD_ID);
    }

    /**
     * Bloomberg's refusal of a whole historical request that overrides a field it does not know. Unlike the refusal
     * of a reference request, its message does not name the field, so it is answered as recorded.
     */
    static Recording.Element historyOverrideRefused() {
        return response(HISTORY_OVERRIDE_REFUSED);
    }

    /**
     * Whether a scripted value can be a historical one: Bloomberg answers a historical request with numbers, and
     * refuses the fields it keeps no history of.
     */
    static boolean isHistorical(Object value) {
        return value instanceof Number;
    }

    // ---- bars and ticks -------------------------------------------------------------------------------------------

    static Recording.Element bars(List<Bar> bars) {
        Recording.Element response = response(BARS);
        Recording.Element barData = child(response, BAR_DATA);
        Recording.Element rows = child(barData, BAR_TICK_DATA);
        Recording.Element template = values(rows).get(0);
        List<Recording.Element> built = new ArrayList<>();
        for (Bar bar : bars) {
            Recording.Element row = set(template, "time", bar.time());
            row = set(row, "open", bar.open());
            row = set(row, "high", bar.high());
            row = set(row, "low", bar.low());
            row = set(row, "close", bar.close());
            row = set(row, "volume", bar.volume());
            row = set(row, "numEvents", bar.numEvents());
            row = set(row, "value", bar.value());
            built.add(row);
        }
        return replace(response, BAR_DATA, replace(barData, BAR_TICK_DATA, array(rows, built)));
    }

    /**
     * The ticks of an intraday tick response, with their condition and exchange codes only when the request asked
     * for them, as Bloomberg sends them.
     */
    static Recording.Element ticks(List<Tick> ticks, boolean conditionCodes, boolean exchangeCodes) {
        Recording.Element response = response(TICKS);
        Recording.Element tickData = child(response, TICK_DATA);
        Recording.Element rows = child(tickData, TICK_DATA);
        Recording.Element template = values(rows).get(0);
        List<Recording.Element> built = new ArrayList<>();
        for (Tick tick : ticks) {
            Recording.Element row = set(template, "time", tick.time());
            row = set(row, "type", tick.type().name());
            row = set(row, "value", tick.value());
            row = set(row, "size", tick.size());
            String codes = conditionCodes ? tick.conditionCodes() : null;
            String exchange = exchangeCodes ? tick.exchangeCode() : null;
            row = codes == null ? without(row, CONDITION_CODES) : set(row, CONDITION_CODES, codes);
            row = exchange == null ? without(row, EXCHANGE_CODE) : set(row, EXCHANGE_CODE, exchange);
            built.add(row);
        }
        return replace(response, TICK_DATA, replace(tickData, TICK_DATA, array(rows, built)));
    }

    /**
     * The whole answer to an intraday request as an error, which is what Bloomberg sends when it will not answer for
     * the security asked about.
     */
    static Recording.Element barsRefused(Failed error) {
        return responseError(BARS_REFUSED, error);
    }

    static Recording.Element ticksRefused(Failed error) {
        return responseError(TICKS_REFUSED, error);
    }

    private static Recording.Element responseError(Request request, Failed error) {
        Recording.Element response = response(request);
        return replace(response, RESPONSE_ERROR, failed(child(response, RESPONSE_ERROR), error));
    }

    // ---- the field catalogue --------------------------------------------------------------------------------------

    /**
     * A {@code fieldResponse} holding an entry per field: what the catalogue says about it, or, for a field nothing
     * was scripted for, the error Bloomberg answers a field it does not know.
     */
    static Recording.Element fields(Map<String, Field.@Nullable Info> found) {
        List<Recording.Element> entries = new ArrayList<>();
        found.forEach((id, info) -> entries.add(info == null ? unknownField(id) : fieldEntry(id, info)));
        Recording.Element response = response(FIELD);
        return replace(response, FIELD_DATA, array(child(response, FIELD_DATA), entries));
    }

    /**
     * The catalogue's entry for a field: a recorded entry whose {@code datatype} and {@code ftype} read back as the
     * scripted type, carrying the scripted name, description, categories and overrides. A bulk field is a
     * {@code String} with the {@code ftype} {@code BulkFormat}, as Bloomberg describes one.
     */
    private static Recording.Element fieldEntry(String id, Field.Info info) {
        Recording.Element template = describing(info);
        Recording.Element entry = replace(template, "id", string(child(template, "id"), id));
        Recording.Element fieldInfo = child(template, FIELD_INFO);
        Recording.Element recorded = child(values(child(response(FIELD), FIELD_DATA)).get(0), FIELD_INFO);
        fieldInfo = set(fieldInfo, "mnemonic", info.mnemonic());
        fieldInfo = set(fieldInfo, "description", info.description());
        if (info.bulk()) fieldInfo = set(fieldInfo, "ftype", "BulkFormat");
        fieldInfo = replace(fieldInfo, "categoryName",
                strings(child(recorded, "categoryName"), info.categories()));
        fieldInfo = replace(fieldInfo, "overrides", strings(child(recorded, "overrides"), info.overrides()));
        return replace(entry, FIELD_INFO, fieldInfo);
    }

    /**
     * Fails when no recorded description of a field reads back as the type the info names.
     */
    static void checkDescribable(Field.Info info) {
        describing(info);
    }

    private static Recording.Element describing(Field.Info info) {
        List<String> described = new ArrayList<>();
        List<Recording.Element> entries = new ArrayList<>();
        for (Recording.Event event : recording(FIELD).events()) {
            for (Recording.Message message : event.messages()) {
                Recording.Element fieldData = childOrNull(message.element(), FIELD_DATA);
                if (fieldData != null) entries.addAll(values(fieldData));
            }
        }
        for (Recording.Element entry : entries) {
            Recording.Element fieldInfo = childOrNull(entry, FIELD_INFO);
            if (fieldInfo == null) continue;
            Class<?> type = Parsers.FieldInfos.type(text(child(fieldInfo, "datatype")), text(child(fieldInfo, "ftype")));
            if (info.bulk() ? type == String.class : type == info.type()) return entry;
            if (!described.contains(type.getSimpleName())) described.add(type.getSimpleName());
        }
        throw new IllegalArgumentException("No recorded description of a field reads back as "
                + info.type().getSimpleName() + ", so " + info.name() + " cannot be scripted as one: the field "
                + "catalogue's recorded descriptions read back as " + String.join(", ", described)
                + ", or a bulk field");
    }

    private static Recording.Element unknownField(String id) {
        Recording.Element template = values(child(response(UNKNOWN_FIELD), FIELD_DATA)).get(0);
        return replace(template, "id", string(child(template, "id"), id));
    }

    // ---- any request ----------------------------------------------------------------------------------------------

    /**
     * The recorded messages of an operation, one per scripted message, each with the values the consumer named
     * substituted into the elements of those names. A list that holds a scripted value keeps only the entry the value
     * went into; a list of maps gives a list its entries, each the recorded first entry with those values.
     */
    static List<Recording.Element> raw(String operation, List<Map<String, Object>> messages) {
        Recording.Element response = anyResponse(operation);
        List<Recording.Element> built = new ArrayList<>();
        for (Map<String, Object> values : messages) {
            Recording.Element message = response;
            for (Map.Entry<String, Object> value : values.entrySet()) {
                message = setAnywhere(message, value.getKey(), value.getValue(), operation);
            }
            built.add(message);
        }
        return built;
    }

    // ---- real time ----------------------------------------------------------------------------------------------

    /**
     * A recorded {@code MarketDataEvents} message carrying the fields a consumer published, each in the recorded
     * element of its datatype under the published field's name.
     */
    static Recording.Element marketData(Map<String, Object> fields) {
        Recording.Element template = marketDataMessage();
        List<Recording.Element> children = new ArrayList<>();
        fields.forEach((field, value) -> children.add(named(template, field, value, "a real-time message")));
        return sequence(template, children);
    }

    /**
     * Whether a real-time message can carry that field: the definition of {@code //blp/mktdata} the fixtures hold names
     * it.
     */
    static boolean isMarketData(String field) {
        return Schemas.service(ServiceUri.MARKET_DATA.uri()).getEventDefinition(Name.getName(MARKET_DATA_EVENTS))
                .typeDefinition().hasElementDefinition(Name.getName(field));
    }

    /**
     * The message Bloomberg sent for a subscription it refused, with the category and message a consumer chose.
     */
    static Recording.Message subscriptionFailure(Failed failure) {
        Recording.Message template = firstOfType(recording(REFUSED_SUBSCRIPTION, Recording.Kind.SUBSCRIPTION),
                "SubscriptionFailure");
        Recording.Element element = replace(template.element(), "reason",
                failed(child(template.element(), "reason"), failure));
        return new Recording.Message(template.messageType(), template.topic(), template.correlationSlot(), element);
    }

    /**
     * The message Bloomberg sends a subscription when its streams stop serving it
     * ({@code SubscriptionStreamsDeactivated}) or serve it again ({@code SubscriptionStreamsActivated}).
     */
    static Recording.Message subscriptionStreams(String messageType) {
        return firstOfType(recording(SUBSCRIPTION_THROUGH_AN_OUTAGE, Recording.Kind.SUBSCRIPTION), messageType);
    }

    /**
     * The messages of the recorded subscription, so that a consumer's publication carries what Bloomberg sends when
     * a subscription starts and while it runs.
     */
    private static Recording.Element marketDataMessage() {
        Recording recording = recording(SUBSCRIPTION, Recording.Kind.SUBSCRIPTION);
        for (Recording.Event event : recording.events()) {
            if (!"SUBSCRIPTION_DATA".equals(event.type())) continue;
            for (Recording.Message message : event.messages()) return message.element();
        }
        throw new AssertionError("The recorded subscription of " + SUBSCRIPTION + " carries no data message");
    }

    // ---- session status ---------------------------------------------------------------------------------------

    /**
     * The session status message that puts a session in that state, as Bloomberg sent it.
     */
    static Recording.Event sessionStatus(SessionState state) {
        String type = switch (state) {
            case STARTED -> "SessionStarted";
            case CONNECTION_DOWN -> "SessionConnectionDown";
            case CONNECTION_UP -> "SessionConnectionUp";
            case TERMINATED -> "SessionTerminated";
            case STARTING -> throw new AssertionError("No session message says a session is starting: it is the state "
                    + "a session is in before Bloomberg has said anything");
        };
        Recording session = recording(state == SessionState.STARTED ? SESSION_STARTED : SESSION_OUTAGE,
                Recording.Kind.SESSION);
        for (Recording.Event event : session.events()) {
            for (Recording.Message message : event.messages()) {
                if (type.equals(message.messageType())) {
                    return new Recording.Event(event.type(), List.of(message));
                }
            }
        }
        throw new AssertionError("No recorded session sequence carries a " + type + " message");
    }

    /**
     * The service status that says a service opened, or that it could not be: the messages Bloomberg sent, whichever
     * service they named, since the library reads the correlation id and not the name.
     */
    static Recording.Event serviceStatus(boolean opened) {
        String type = opened ? "ServiceOpened" : "ServiceOpenFailure";
        Recording session = recording(opened ? SESSION_OUTAGE : SERVICE_NOT_OPENED, Recording.Kind.SESSION);
        for (Recording.Event event : session.events()) {
            for (Recording.Message message : event.messages()) {
                if (type.equals(message.messageType())) return new Recording.Event(event.type(), List.of(message));
            }
        }
        throw new AssertionError("No recorded session sequence carries a " + type + " message");
    }

    // ---- the recordings -------------------------------------------------------------------------------------------

    private static Recording.Element referenceResponse() {
        return response(REFERENCE);
    }

    private static Recording.Element referenceBlock() {
        return values(child(referenceResponse(), SECURITY_DATA)).get(0);
    }

    private static Recording.Element referenceErrorBlock() {
        for (Recording.Element block : values(child(response(REFERENCE_WITH_A_BAD_SECURITY), SECURITY_DATA))) {
            if (childOrNull(block, SECURITY_ERROR) != null) return block;
        }
        throw new AssertionError("The recorded answer to " + REFERENCE_WITH_A_BAD_SECURITY.text()
                + " carries no rejected security");
    }

    private static Recording.Element historyResponse() {
        return response(HISTORY);
    }

    private static Recording.Element historyErrorBlock() {
        return child(response(HISTORY_OF_A_BAD_SECURITY), SECURITY_DATA);
    }

    /**
     * The element of the first message of a request's recording.
     */
    private static Recording.Element response(Request request) {
        Recording recording = recording(request);
        for (Recording.Event event : recording.events()) {
            for (Recording.Message message : event.messages()) return message.element();
        }
        throw new AssertionError("The recorded answer to " + request.text() + " carries no message");
    }

    private static Recording.Message firstOfType(Recording recording, String messageType) {
        for (Recording.Event event : recording.events()) {
            for (Recording.Message message : event.messages()) {
                if (messageType.equals(message.messageType())) return message;
            }
        }
        throw new AssertionError("No recorded " + messageType + " message");
    }

    /**
     * The recorded answer named for an operation the typed API does not know: what a consumer of the any-request path
     * gets its message shape from.
     */
    private static Recording.Element anyResponse(String operation) {
        Request request = ANY_RESPONSES.get(operation);
        if (request == null) {
            throw new UnsupportedOperationException("The fake answers " + operation + " from a recorded answer to "
                    + "that operation, and it holds none: it cannot answer " + operation);
        }
        return response(request);
    }

    private static Recording recording(Request request) {
        Path file = Recordings.find(Recordings.RECORDED.resolve(request.operation()),
                Recordings.keyHex(Recordings.hash(request.text())));
        if (file == null) {
            throw new AssertionError("The fake answers a " + request.operation() + " from the recording of\n"
                    + request.text() + "and it holds none: the fixtures are incomplete");
        }
        return recordings.computeIfAbsent(file, Recordings::read);
    }

    private static Recording recording(String name, Recording.Kind kind) {
        Path file = Recordings.find(Recordings.folder(Recordings.RECORDED, kind),
                Recordings.keyHex(Recordings.hash(name)));
        if (file == null) {
            throw new AssertionError("The consumer fake answers from the recorded "
                    + kind.name().toLowerCase(Locale.ROOT) + " " + name + " and there is none");
        }
        return recordings.computeIfAbsent(file, Recordings::read);
    }

    // ---- naming a scripted value ----------------------------------------------------------------------------------

    /**
     * The recorded element of the value's datatype, under the field's name and carrying the value. This is the one
     * rename the recordings allow: the structure and the datatype stay Bloomberg's, only the name and the value are
     * the consumer's.
     *
     * @param where how the place the element goes into is named when no recorded element of that datatype is there
     */
    private static Recording.Element named(Recording.Element parent, String field, Object value, String where) {
        if (value instanceof List<?> rows) return bulk(parent, field, rows, where);
        return valued(childOfDatatype(parent, datatypesFor(value), where, value), field, value);
    }

    /**
     * A bulk field: the recorded rows of one, each row's columns taken from the recorded row by datatype and named
     * as the consumer named them.
     */
    private static Recording.Element bulk(Recording.Element parent, String field, List<?> rows, String where) {
        Recording.Element template = bulkField(parent, where);
        Recording.Element rowTemplate = values(template).get(0);
        List<Recording.Element> built = new ArrayList<>();
        for (Object row : rows) {
            Map<?, ?> columns;
            if (row instanceof Map<?, ?> map) {
                columns = map;
            } else if (row instanceof Record record) {
                columns = columnsOf(record);
            } else {
                throw new AssertionError("A row of the bulk field " + field + " is a record or a map of column name "
                        + "to value, not " + row.getClass().getSimpleName());
            }
            List<Recording.Element> cells = new ArrayList<>();
            columns.forEach((column, value) -> cells.add(named(rowTemplate, String.valueOf(column),
                    Objects.requireNonNull(value, "a bulk column has no value"), "a bulk row")));
            built.add(rename(sequence(rowTemplate, cells), field));
        }
        return rename(array(template, built), field);
    }

    /**
     * A record row as the columns its components read, each under the field name the component reads; a component
     * with no value has no column.
     */
    private static Map<String, Object> columnsOf(Record row) {
        Class<? extends Record> type = row.getClass();
        List<Field<?>> fields = Records.fieldsOf(type);
        RecordComponent[] components = type.getRecordComponents();
        Map<String, Object> columns = new LinkedHashMap<>();
        for (int i = 0; i < components.length; i++) {
            Object value;
            try {
                Method accessor = components[i].getAccessor();
                accessor.setAccessible(true);
                value = accessor.invoke(row);
            } catch (ReflectiveOperationException | RuntimeException e) {
                throw new IllegalArgumentException(Records.notAccessible(type), e);
            }
            if (value != null) columns.put(fields.get(i).name(), value);
        }
        return columns;
    }

    /**
     * The datatypes Bloomberg sends a value of this kind as, the first one preferred: a number arrives as a FLOAT64
     * or a FLOAT32; an integer as an INT32 or an INT64, or as a FLOAT64 where the recording holds no integer (a
     * historical row, a bulk row) or the integer exceeds 32 bits in a reference response; a boolean as a BOOL in real
     * time and a CHAR in a reference response; and text as a STRING or an ENUMERATION, so either recorded element
     * holds it.
     */
    private static List<String> datatypesFor(Object value) {
        if (value instanceof Double || value instanceof Float || value instanceof BigDecimal) {
            return List.of("FLOAT64", "FLOAT32");
        }
        if (value instanceof Integer || value instanceof Short || value instanceof Byte) {
            return List.of("INT32", "INT64", "FLOAT64");
        }
        if (value instanceof Long l) {
            return l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE
                    ? List.of("INT64", "INT32", "FLOAT64")
                    : List.of("INT64", "FLOAT64");
        }
        if (value instanceof Boolean) return List.of("BOOL", "CHAR");
        if (value instanceof Character) return List.of("CHAR", "STRING");
        if (value instanceof LocalDate) return List.of("DATE");
        if (value instanceof LocalDateTime) return List.of("DATETIME");
        if (value instanceof OffsetTime || value instanceof LocalTime) return List.of("TIME");
        if (value instanceof Instant || value instanceof OffsetDateTime || value instanceof Datetime) {
            return List.of("DATETIME");
        }
        return List.of("STRING", "ENUMERATION");
    }

    /**
     * The recorded element of one of those datatypes, the first that is there.
     */
    private static Recording.Element childOfDatatype(Recording.Element parent, List<String> datatypes, String where,
                                                     Object value) {
        for (String datatype : datatypes) {
            for (Recording.Element child : children(parent)) {
                if (child.datatype().equals(datatype) && !child.array()) return child;
            }
        }
        throw new AssertionError("Nothing in " + where + " is " + article(datatypes.get(0)) + ", so a "
                + value.getClass().getSimpleName() + " cannot be scripted there: a scripted value goes in the recorded "
                + "element of its own datatype, and what Bloomberg sent there is " + datatypes(parent));
    }

    /**
     * The recorded bulk field: the array of rows a table of values goes in.
     */
    private static Recording.Element bulkField(Recording.Element parent, String where) {
        for (Recording.Element child : children(parent)) {
            if (child.array() && "SEQUENCE".equals(child.datatype()) && !values(child).isEmpty()) return child;
        }
        throw new AssertionError("Nothing in " + where + " is a bulk field, so a table of values cannot be scripted "
                + "there; what Bloomberg sent there is " + datatypes(parent));
    }

    private static String article(String datatype) {
        return ("AEIOU".indexOf(datatype.charAt(0)) >= 0 ? "an " : "a ") + datatype;
    }

    private static String datatypes(Recording.Element parent) {
        List<String> found = new ArrayList<>();
        for (Recording.Element child : children(parent)) {
            String datatype = child.array() ? "an array of " + child.datatype() : child.datatype();
            if (!found.contains(datatype)) found.add(datatype);
        }
        return String.join(", ", found);
    }

    // ---- building elements ----------------------------------------------------------------------------------------

    private static Recording.Element valued(Recording.Element template, String name, Object value) {
        Object encoded = value;
        if ("CHAR".equals(template.datatype()) && value instanceof Boolean b) {
            encoded = b ? 'Y' : 'N';
        } else if (template.datatype().startsWith("FLOAT") && value instanceof Number n) {
            encoded = n.doubleValue();
        }
        return new Recording.Element(name, template.datatype(), false, false, node(encoded), null, null);
    }

    private static Recording.Element string(Recording.Element template, String value) {
        return valued(template, template.name(), value);
    }

    private static Recording.Element date(Recording.Element template, LocalDate value) {
        return valued(template, template.name(), value);
    }

    /**
     * The same element with the value of one child replaced.
     */
    private static Recording.Element set(Recording.Element parent, String name, Object value) {
        Recording.Element child = child(parent, name);
        return replace(parent, name, valued(child, name, value));
    }

    /**
     * The same element with the first element of that name, wherever it is, carrying the value, and every list on the
     * way to it holding only the entry it is in. A list of maps names a list: its entries are then the recorded first
     * entry with each map's values.
     */
    private static Recording.Element setAnywhere(Recording.Element element, String name, Object value,
                                                 String operation) {
        if (value instanceof List<?> entries) {
            Predicate<Recording.Element> list = e -> e.name().equals(name) && e.array() && !values(e).isEmpty();
            Recording.Element found = find(element, list);
            if (found == null) {
                throw new AssertionError("The recorded answer to " + operation + " carries no list named " + name);
            }
            List<Recording.Element> built = new ArrayList<>();
            for (Object entry : entries) {
                if (!(entry instanceof Map<?, ?> elements)) {
                    throw new AssertionError("An entry of the list " + name + " is a map of element name to value, "
                            + "not " + (entry == null ? "null" : entry.getClass().getSimpleName()));
                }
                Recording.Element filled = values(found).get(0);
                for (Map.Entry<?, ?> v : elements.entrySet()) {
                    filled = setAnywhere(filled, String.valueOf(v.getKey()),
                            Objects.requireNonNull(v.getValue(), "an element of " + name + " has no value"), operation);
                }
                built.add(filled);
            }
            return replaceFirst(element, list, array(found, built));
        }
        Predicate<Recording.Element> scalar = e -> e.name().equals(name) && e.value() != null;
        Recording.Element found = find(element, scalar);
        if (found == null) {
            throw new AssertionError("The recorded answer to " + operation + " carries no element named " + name);
        }
        return replaceFirst(element, scalar, valued(found, name, value));
    }

    private static Recording.@Nullable Element find(Recording.Element element, Predicate<Recording.Element> wanted) {
        for (Recording.Element child : children(element)) {
            if (wanted.test(child)) return child;
            Recording.Element found = find(child, wanted);
            if (found != null) return found;
        }
        for (Recording.Element value : values(element)) {
            Recording.Element found = find(value, wanted);
            if (found != null) return found;
        }
        return null;
    }

    /**
     * The element with the first one wanted replaced; a list on the way to it keeps only the entry it is in.
     */
    private static Recording.Element replaceFirst(Recording.Element element, Predicate<Recording.Element> wanted,
                                                  Recording.Element replacement) {
        List<Recording.Element> children = children(element);
        for (int i = 0; i < children.size(); i++) {
            if (wanted.test(children.get(i))) {
                List<Recording.Element> replaced = new ArrayList<>(children);
                replaced.set(i, replacement);
                return sequence(element, replaced);
            }
        }
        for (int i = 0; i < children.size(); i++) {
            Recording.Element child = children.get(i);
            if (find(child, wanted) == null) continue;
            List<Recording.Element> replaced = new ArrayList<>(children);
            replaced.set(i, replaceFirst(child, wanted, replacement));
            return sequence(element, replaced);
        }
        for (Recording.Element value : values(element)) {
            if (find(value, wanted) != null) return array(element, List.of(replaceFirst(value, wanted, replacement)));
        }
        return element;
    }

    private static Recording.Element replace(Recording.Element parent, String name, Recording.Element replacement) {
        List<Recording.Element> children = new ArrayList<>(children(parent));
        for (int i = 0; i < children.size(); i++) {
            if (children.get(i).name().equals(name)) {
                children.set(i, replacement);
                return sequence(parent, children);
            }
        }
        throw new AssertionError("No " + name + " in the recorded " + parent.name());
    }

    private static Recording.Element without(Recording.Element parent, String name) {
        List<Recording.Element> children = new ArrayList<>(children(parent));
        children.removeIf(child -> child.name().equals(name));
        return sequence(parent, children);
    }

    private static Recording.Element sequence(Recording.Element template, List<Recording.Element> children) {
        return new Recording.Element(template.name(), template.datatype(), false, false, null, List.copyOf(children),
                null);
    }

    private static Recording.Element array(Recording.Element template, List<Recording.Element> values) {
        return new Recording.Element(template.name(), template.datatype(), true, false, null, null,
                List.copyOf(values));
    }

    private static Recording.Element strings(Recording.Element template, List<String> values) {
        List<Recording.Element> recorded = values(template);
        if (recorded.isEmpty() && !values.isEmpty()) {
            throw new AssertionError("The recorded " + template.name() + " has no entry to take a value");
        }
        List<Recording.Element> built = new ArrayList<>();
        for (String value : values) built.add(string(recorded.get(0), value));
        return array(template, built);
    }

    private static Recording.Element rename(Recording.Element element, String name) {
        return new Recording.Element(name, element.datatype(), element.array(), element.isNull(), element.value(),
                element.children(), element.values());
    }

    private static Recording.Element child(Recording.Element parent, String name) {
        Recording.Element child = childOrNull(parent, name);
        if (child == null) throw new AssertionError("No " + name + " in the recorded " + parent.name());
        return child;
    }

    private static Recording.@Nullable Element childOrNull(Recording.Element parent, String name) {
        for (Recording.Element child : children(parent)) {
            if (child.name().equals(name)) return child;
        }
        return null;
    }

    private static List<Recording.Element> children(Recording.Element element) {
        List<Recording.Element> children = element.children();
        return children == null ? List.of() : children;
    }

    private static List<Recording.Element> values(Recording.Element element) {
        List<Recording.Element> values = element.values();
        return values == null ? List.of() : values;
    }

    // ---- values ---------------------------------------------------------------------------------------------------

    private static JsonNode node(Object value) {
        if (value instanceof Double d) {
            return d.isNaN() || d.isInfinite() ? NODES.textNode(String.valueOf(d)) : NODES.numberNode(d);
        }
        if (value instanceof Float f) return NODES.numberNode(f.doubleValue());
        if (value instanceof Integer i) return NODES.numberNode(i);
        if (value instanceof Short s) return NODES.numberNode(s.intValue());
        if (value instanceof Byte b) return NODES.numberNode(b.intValue());
        if (value instanceof Long l) return NODES.numberNode(l);
        if (value instanceof Boolean b) return NODES.booleanNode(b);
        if (value instanceof Datetime datetime) return Recordings.datetime(datetime);
        if (value instanceof LocalDate date) return Recordings.datetime(blpDate(date));
        if (value instanceof LocalDateTime datetime) return Recordings.datetime(blpDatetime(datetime));
        if (value instanceof LocalTime time) return Recordings.datetime(blpTime(time.atOffset(ZoneOffset.UTC)));
        if (value instanceof OffsetTime time) return Recordings.datetime(blpTime(time));
        if (value instanceof Instant instant) {
            return Recordings.datetime(blpDatetime(instant.atOffset(ZoneOffset.UTC)));
        }
        if (value instanceof OffsetDateTime datetime) return Recordings.datetime(blpDatetime(datetime));
        return NODES.textNode(String.valueOf(value));
    }

    private static Datetime blpDate(LocalDate date) {
        Datetime datetime = new Datetime();
        datetime.setYear(date.getYear());
        datetime.setMonth(date.getMonthValue());
        datetime.setDayOfMonth(date.getDayOfMonth());
        return datetime;
    }

    private static Datetime blpTime(OffsetTime time) {
        Datetime datetime = new Datetime();
        setTime(datetime, time.toLocalTime());
        datetime.setTimezoneOffsetMinutes(time.getOffset().getTotalSeconds() / 60);
        return datetime;
    }

    /**
     * A date and a time without an offset, as Bloomberg sends a reference time in the terminal's time zone.
     */
    private static Datetime blpDatetime(LocalDateTime value) {
        Datetime datetime = blpDate(value.toLocalDate());
        setTime(datetime, value.toLocalTime());
        return datetime;
    }

    /**
     * Sets the time of day, its fraction of a second only when it has one, since most times Bloomberg sends have none.
     */
    private static void setTime(Datetime datetime, LocalTime time) {
        datetime.setHour(time.getHour());
        datetime.setMinute(time.getMinute());
        datetime.setSecond(time.getSecond());
        if (time.getNano() != 0) datetime.setNanosecond(time.getNano());
    }

    /**
     * A moment as Bloomberg stamps one, down to the nanosecond: a tick's time carries more than milliseconds, and a
     * scripted one that lost them would not be the value the consumer gave.
     */
    private static Datetime blpDatetime(OffsetDateTime value) {
        Datetime datetime = blpTime(value.toOffsetTime());
        datetime.setYear(value.getYear());
        datetime.setMonth(value.getMonthValue());
        datetime.setDayOfMonth(value.getDayOfMonth());
        datetime.setNanosecond(value.getNano());
        return datetime;
    }

    /**
     * The rows a historical response carries for a range: the scripted value of each field on each date. Asked to
     * carry the previous value forward, Bloomberg gives every day the request's days option names (every calendar day,
     * or every weekday) the last value at or before it; the active days of a scripted series are its dates.
     *
     * @param days the request's {@code nonTradingDayFillOption}
     */
    static NavigableMap<LocalDate, Map<String, Object>> rows(Map<String, NavigableMap<LocalDate, Object>> series,
                                                             LocalDate from, LocalDate to, boolean carryForward,
                                                             String days) {
        NavigableMap<LocalDate, Map<String, Object>> rows = new TreeMap<>();
        boolean everyDay = carryForward && ("ALL_CALENDAR_DAYS".equals(days) || "NON_TRADING_WEEKDAYS".equals(days));
        series.forEach((field, values) -> {
            if (!everyDay) {
                values.subMap(from, true, to, true).forEach((date, value) ->
                        rows.computeIfAbsent(date, d -> new LinkedHashMap<>()).put(field, value));
                return;
            }
            for (LocalDate date = from; !date.isAfter(to); date = date.plusDays(1)) {
                if ("NON_TRADING_WEEKDAYS".equals(days) && date.getDayOfWeek().getValue() > 5) continue;
                Map.Entry<LocalDate, Object> latest = values.floorEntry(date);
                if (latest != null) rows.computeIfAbsent(date, d -> new LinkedHashMap<>()).put(field, latest.getValue());
            }
        });
        return rows;
    }
}
