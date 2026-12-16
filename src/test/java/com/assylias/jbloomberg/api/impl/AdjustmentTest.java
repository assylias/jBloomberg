package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Adjustment;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Fields;
import com.assylias.jbloomberg.api.History;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Request;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Asking Bloomberg for prices adjusted for nothing, which is the form neither the absence of a flag nor a flag set to
 * false could express: both of those are the terminal's own settings.
 * <p>
 * The wire forms themselves are pinned in {@link RequestsTest} on a request that goes nowhere. Here the request is one
 * Bloomberg answered: the recording is found by the key of the unadjusted request, so the file is proof that the four
 * elements went out as they are read back here.
 */
@Tag("unit")
@SuppressWarnings("deprecation")
public class AdjustmentTest {

    /**
     * The share the dividend recordings are of, which pays a dividend inside {@link RecordedWindows#DIVIDENDS}.
     */
    private static final String EQUITY = "IBM US Equity";

    /**
     * The day the share stopped carrying one of the dividends of that range, as the recorded {@code DVD_HIST} answer
     * says. A close before it is restated by a request that asks for the dividend adjustments and left as it was
     * quoted by one that asks for none.
     */
    private static final LocalDate EX_DIVIDEND = LocalDate.of(2026, 5, 8);

    private static History overTheDividends() {
        return History.between(RecordedWindows.DIVIDENDS.from(), RecordedWindows.DIVIDENDS.to());
    }

    @Test
    public void unadjustedPricesAreAskedForWithEveryAdjustmentOff() {
        FakeTerminal terminal = new FakeTerminal();
        NavigableMap<LocalDate, Double> series;
        try (BloombergSession session = terminal.connect()) {
            series = session.history(EQUITY, Fields.PX_LAST, overTheDividends().adjustment(Adjustment.none()));
        }

        Element request = terminal.sent().get(0).asElement();
        assertFalse(request.getElement("adjustmentNormal").getValueAsBool());
        assertFalse(request.getElement("adjustmentAbnormal").getValueAsBool());
        assertFalse(request.getElement("adjustmentSplit").getValueAsBool());
        assertFalse(request.getElement("adjustmentFollowDPDF").getValueAsBool(),
                "the terminal's settings are not followed either");

        assertTrue(series.size() > 100, "half a year of closes");
        assertFalse(series.firstKey().isBefore(RecordedWindows.DIVIDENDS.from()));
        assertFalse(series.lastKey().isAfter(RecordedWindows.DIVIDENDS.to()));
        assertTrue(series.containsKey(EX_DIVIDEND), "the day the dividend was taken out of the price");
    }

    /**
     * What the wire form means, which nothing but a terminal can say: the same field over the same range, once with
     * the three adjustments and once with none, and the closes before an ex-dividend date differ.
     * <p>
     * The prices are read from the raw recordings rather than from what the session answered, because a committed
     * recording carries none of Bloomberg's numbers: every value inside {@code fieldData} is replaced when a
     * recording is sanitised, so in replay the two answers are the same synthetic series and the difference cannot be
     * seen. This test therefore runs against a terminal and nowhere else.
     */
    @Test
    @Tag("requires-bloomberg")
    public void adjustedAndUnadjustedPricesDifferAcrossADividend() {
        FakeTerminal terminal = new FakeTerminal(RecordingMode.ALL);
        try (BloombergSession session = terminal.connect()) {
            session.history(EQUITY, Fields.PX_LAST, overTheDividends().adjusted());
            session.history(EQUITY, Fields.PX_LAST, overTheDividends().adjustment(Adjustment.none()));
        }

        Map<LocalDate, Double> adjusted = recordedPrices(terminal, terminal.sent().get(0));
        Map<LocalDate, Double> unadjusted = recordedPrices(terminal, terminal.sent().get(1));
        assertEquals(adjusted.keySet(), unadjusted.keySet(), "the same days either way");

        LocalDate close = adjusted.keySet().stream()
                .filter(date -> date.isBefore(EX_DIVIDEND))
                .max(Comparator.naturalOrder())
                .orElseThrow(() -> new AssertionError("No close before " + EX_DIVIDEND + " in "
                        + RecordedWindows.DIVIDENDS));
        System.out.println(EQUITY + " " + Fields.PX_LAST + " on " + close + ", the last close before the "
                + EX_DIVIDEND + " ex-dividend date: " + adjusted.get(close) + " adjusted, " + unadjusted.get(close)
                + " unadjusted");

        assertNotEquals(unadjusted.get(close), adjusted.get(close),
                "a price before a dividend is restated when the adjustments are asked for and not when they are not");
    }

    /**
     * The closes of the raw recording that request was answered with, by date, read from the folder the double
     * recorded into.
     */
    private static Map<LocalDate, Double> recordedPrices(FakeTerminal terminal, Request request) {
        Path file = terminal.rawRoot().resolve(RequestName.HISTORICAL_DATA.toString())
                .resolve(Recordings.fileName(RequestKey.shortDescription(request),
                        Recordings.keyHex(RequestKey.key(request))));
        Map<LocalDate, Double> prices = new LinkedHashMap<>();
        for (Recording.Event event : Recordings.read(file).events()) {
            for (Recording.Message message : event.messages()) {
                for (Recording.Element row : rowsOf(message.element())) add(row, prices);
            }
        }
        if (prices.isEmpty()) throw new AssertionError("No prices in " + file);
        return prices;
    }

    private static void add(Recording.Element row, Map<LocalDate, Double> prices) {
        LocalDate date = null;
        Double price = null;
        for (Recording.Element column : row.children() == null ? List.<Recording.Element>of() : row.children()) {
            Recording.Value value = column.value();
            if (value == null) continue;
            if (column.name().equals("date")) date = dateOf((Recording.Datetime) value);
            if (column.name().equals(Fields.PX_LAST.name())) price = ((Recording.Numeral) value).doubleValue();
        }
        if (date != null && price != null) prices.put(date, price);
    }

    private static LocalDate dateOf(Recording.Datetime value) {
        return LocalDate.of(requireNonNull(value.year()), requireNonNull(value.month()), requireNonNull(value.day()));
    }

    /**
     * The rows of a historical response, which are the values of its {@code fieldData} array.
     */
    private static List<Recording.Element> rowsOf(Recording.Element message) {
        Recording.Element rows = array(message, "fieldData");
        List<Recording.Element> values = rows == null ? null : rows.values();
        return values == null ? List.of() : values;
    }

    private static Recording.@Nullable Element array(Recording.Element node, String name) {
        if (node.array() && node.name().equals(name)) return node;
        List<Recording.Element> children = node.children() == null ? node.values() : node.children();
        if (children == null) return null;
        for (Recording.Element child : children) {
            Recording.Element found = array(child, name);
            if (found != null) return found;
        }
        return null;
    }
}
