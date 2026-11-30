package com.assylias.jbloomberg.api;

import java.time.Instant;

/**
 * One intraday bar: the prices, volume and number of events of one interval, as
 * {@link BloombergSession#bars(String, Bars)} returns it.
 * <p>
 * A price or value that Bloomberg leaves out is NaN. A count that it leaves out ({@code volume}, {@code numEvents}) is
 * 0.
 *
 * @param time      the start of the bar's interval
 * @param open      the first price of the interval
 * @param high      the highest price of the interval
 * @param low       the lowest price of the interval
 * @param close     the last price of the interval
 * @param volume    the total size of the events of the interval
 * @param numEvents the number of events in the interval
 * @param value     the sum of price times size over the events of the interval (Bloomberg's {@code value}), in the
 *                  security's quote currency or unit, such as pence for a security quoted in pence, and without any
 *                  contract multiplier: divided by {@code volume}, it lies between {@code low} and {@code high}. For
 *                  an index future with a multiplier of 50, it is in index points times contracts, not in dollars.
 *                  Observed on the Desktop API, blpapi 3.26.10.1, November 2026, for one future and one equity
 */
public record Bar(Instant time, double open, double high, double low, double close, long volume, int numEvents, double value) {
}
