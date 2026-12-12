package com.assylias.jbloomberg.api;

import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * One intraday tick: a trade or quote event, as {@link BloombergSession#ticks(String, Ticks)} returns it.
 *
 * @param time           Bloomberg's time for the event
 * @param type           the type of event: trade, bid, ask..., or {@link TickType#OTHER} for an event type the enum
 *                       does not name
 * @param value          the price; NaN when Bloomberg gives none
 * @param size           the size; 0 when Bloomberg gives none
 * @param conditionCodes the exchange condition codes, comma separated, when {@link Ticks#conditionCodes(boolean)}
 *                       asks for them; otherwise null
 * @param exchangeCode   the code of the exchange, when {@link Ticks#exchangeCodes(boolean)} asks for it; otherwise
 *                       null
 */
public record Tick(Instant time, TickType type, double value, long size, @Nullable String conditionCodes, @Nullable String exchangeCode) {
}
