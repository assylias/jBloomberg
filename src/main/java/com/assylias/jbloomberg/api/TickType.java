package com.assylias.jbloomberg.api;

/**
 * The type of event of an intraday tick, as a request asks for it ({@link Ticks}) and a tick reports it
 * ({@link Tick#type()}). Each constant but {@link #OTHER} is sent to Bloomberg under its own name, as one of the
 * request's {@code eventTypes}.
 * <p>
 * Not every security has every type. A type a security does not have is not an error: Bloomberg
 * answers with no tick of that type. For example, the ticks of {@code EUR Curncy} recorded on a terminal for
 * {@code BID_BEST}, {@code ASK_BEST}, {@code BEST_BID}, {@code BEST_ASK}, {@code MID_PRICE} and {@code AT_TRADE} came
 * back with ticks of their own type, except {@code MID_PRICE}, answered with none, and {@code AT_TRADE}, answered
 * with ticks typed {@code TRADE}.
 * <p>
 * Bloomberg's request schema lists the event types without describing them. The constants below say what the
 * library has seen of each; the difference between {@code BID}, {@code BID_BEST} and {@code BEST_BID} (and their ask
 * counterparts) is Bloomberg's and is not documented here.
 */
public enum TickType {
    /** Trades: {@link Tick#value()} is the price and {@link Tick#size()} the quantity traded. The default type. */
    TRADE,
    /** Bid quotes: the price and size a buyer offers. */
    BID,
    /** Ask quotes: the price and size a seller asks. */
    ASK,
    /** Bloomberg's {@code BID_BEST} events; the ticks report this type. */
    BID_BEST,
    /** Bloomberg's {@code ASK_BEST} events; the ticks report this type. */
    ASK_BEST,
    /** Mid prices, halfway between bid and ask; Bloomberg sends none for a currency such as {@code EUR Curncy}. */
    MID_PRICE,
    /** Bloomberg's {@code AT_TRADE} events; the ticks Bloomberg answers with report the type {@link #TRADE}. */
    AT_TRADE,
    /** Bloomberg's {@code BEST_BID} events; the ticks report this type. */
    BEST_BID,
    /** Bloomberg's {@code BEST_ASK} events; the ticks report this type. */
    BEST_ASK,
    /** Settlement prices, as an exchange publishes them for a future: one tick a day for {@code ESA Index}. */
    SETTLE,
    /**
     * An event type that this enum does not name. Some request options add such events, e.g.
     * {@code Ticks.with("includeNonPlottableEvents", true)}. A tick can report this type, but a request cannot ask for
     * it: {@link Ticks} refuses it. To read Bloomberg's name for the event type, use a {@code String} component that
     * reads the element {@code type} (see {@link Element}).
     */
    OTHER
}
