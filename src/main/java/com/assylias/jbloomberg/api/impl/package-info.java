/**
 * The implementation of {@link com.assylias.jbloomberg.api}. Nothing here is part of the public API: it is the only
 * place where {@code com.bloomberglp.blpapi} types appear, and it may change without notice.
 * <p>
 * The layers, from the wire up: {@code Values} and {@code BbDates} convert Bloomberg elements to Java values;
 * {@code Requests} builds requests and {@code Parsers} reads responses one message at a time; each request has its
 * own event queue, which a {@code Drain} empties as events arrive and a {@code MessageStream} reads on the calling
 * thread; {@code DefaultSession} ties it together and {@code Subscriptions} runs the real-time side.
 */
@NullMarked
package com.assylias.jbloomberg.api.impl;

import org.jspecify.annotations.NullMarked;
