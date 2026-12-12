package com.assylias.jbloomberg.api;

import java.time.LocalDate;

/**
 * One security's value on one date, as {@link BloombergSession#historyStream} delivers it.
 *
 * @param <T>      the type of the value
 * @param security the security, as it was requested
 * @param date     the date of the value
 * @param value    the value: a record of the fields asked for
 */
public record Dated<T>(String security, LocalDate date, T value) {
}
