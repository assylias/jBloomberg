package com.assylias.jbloomberg.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Names the element of an intraday tick or bar that a record component reads. Use it when the element's name is not
 * the component's name.
 * <p>
 * Without it, a component reads the element of exactly its name: Bloomberg's tick and bar elements are already
 * camelCase ({@code time}, {@code value}, {@code conditionCodes}). For example, {@code @Element("value") double price}
 * reads a tick's {@code value}. {@code @Element("type") String bloombergType} reads Bloomberg's own name for the event
 * type; a {@link TickType} component reads a type the enum does not name as {@link TickType#OTHER}.
 *
 * @see BloombergSession#ticks(String, Class, Ticks)
 * @see BloombergSession#bars(String, Class, Bars)
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.RECORD_COMPONENT)
public @interface Element {
    /**
     * Returns the name of the element, as Bloomberg spells it.
     *
     * @return the element's name, e.g. {@code "value"}
     */
    String value();
}
