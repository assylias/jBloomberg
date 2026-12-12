package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergException;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.ConnectionException;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Name;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.Schema;
import com.bloomberglp.blpapi.Session;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Takes the events of one request off its blpapi queue as they arrive, on a virtual thread of its own, and holds them
 * whole and undecoded until the reader takes them. So a reader that is slow, paused or gone never leaves blpapi's queue
 * full, and the rest of the session never waits for it.
 * <p>
 * What it holds is counted against a limit in bytes, each event at an estimate made from its request, since nothing
 * tells the size of an event without decoding it; past the limit the request is cancelled and the reader gets
 * the failure instead of the backlog. It holds no reference to the stream that reads it, so a stream its caller lets go
 * of can be collected while it runs.
 */
final class Drain {

    private static final Logger logger = LoggerFactory.getLogger(Drain.class);

    /**
     * The share of the limit at which a warning is logged, once per request.
     */
    private static final double WARNING = 0.8;

    private static final long VALUE_BYTES = 36;
    private static final long SECURITY_BYTES = 1 << 10;
    private static final long EVENT_BYTES = 2 << 10;
    private static final long OTHER_BYTES = 64 << 10;
    /**
     * The securities of a reference data event, and the ticks or bars of an intraday one, at most.
     */
    private static final int REFERENCE_SECURITIES = 10;
    private static final long INTRADAY_ROWS = 5000;
    /**
     * Time, type, value and size; time, open, high, low, close, volume, number of events and value.
     */
    private static final int TICK_VALUES = 4;
    private static final int BAR_VALUES = 8;

    private static final Name SECURITIES = Name.getName("securities");
    private static final Name FIELDS = Name.getName("fields");
    private static final Name START_DATE = Name.getName("startDate");
    private static final Name END_DATE = Name.getName("endDate");
    private static final Name PERIODICITY_SELECTION = Name.getName("periodicitySelection");
    private static final Name NON_TRADING_DAY_FILL_OPTION = Name.getName("nonTradingDayFillOption");
    private static final Name MAX_DATA_POINTS = Name.getName("maxDataPoints");
    private static final Name START_DATE_TIME = Name.getName("startDateTime");
    private static final Name END_DATE_TIME = Name.getName("endDateTime");
    private static final Name INTERVAL = Name.getName("interval");

    private final Session session;
    private final EventQueue queue;
    private final CorrelationID correlationId;
    private final Duration silence;
    private final long limit;
    private final long eventSize;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final Queue<Event> held = new ArrayDeque<>();
    private long heldBytes;
    private boolean warned;

    /**
     * What the reader gets instead of what is held: the stream was closed, its session ended, or the backlog passed
     * the limit.
     */
    private @Nullable RuntimeException failure;

    /**
     * Whether Bloomberg went silent for longer than the request timeout; the reader gets it after the backlog.
     */
    private boolean silent;

    /**
     * Whether Bloomberg's last event has been taken off blpapi's queue: there is nothing left to cancel.
     */
    private boolean ended;
    private boolean stopped;
    private @Nullable Thread thread;

    private Drain(Session session, EventQueue queue, CorrelationID correlationId, Duration silence, long limit,
                  long eventSize) {
        this.session = session;
        this.queue = queue;
        this.correlationId = correlationId;
        this.silence = silence;
        this.limit = limit;
        this.eventSize = eventSize;
    }

    /**
     * Starts draining the queue of a request that has been sent.
     *
     * @param silence   how long Bloomberg may send nothing before the reader is told it timed out, or
     *                  {@link Connection#NO_TIMEOUT}
     * @param limit     the bytes the events held may reach before the request is failed
     * @param eventSize what one held event is counted as
     */
    static Drain start(Session session, EventQueue queue, CorrelationID correlationId, Duration silence, long limit,
                       long eventSize) {
        Drain drain = new Drain(session, queue, correlationId, silence, limit, eventSize);
        Thread thread = Thread.ofVirtual().name("jbloomberg-response-" + correlationId.value()).unstarted(drain::run);
        drain.thread = thread;
        thread.start();
        return drain;
    }

    /**
     * What one held event of the response to that request is counted as against the backlog limit: about how many
     * values the event can hold, from the request and the way Bloomberg splits each kind of response into events, at a
     * size per value, plus a size per event and per security.
     */
    static long eventSize(Request request) {
        // The heap an event held unread keeps after a full collection, measured with the Desktop API, blpapi
        // 3.26.10.1, November 2026 (ResponseSizeTest checks it again against this estimate):
        // - reference data, ten securities of twenty fields per event: about 12 KB;
        // - historical data, one security per event: a year of five daily fields about 25 KB, twenty years about 1 MB;
        // - intraday ticks, trades of a currency: about 4,900 ticks and 376 KB per event;
        // - intraday bars, a month of one-minute bars of a currency: about 4,800 bars and 870 KB per event.
        // So a value weighs 17 to 35 bytes; counted at 36, a small history is counted at about twice its size and the
        // rest closer. A request this cannot read, and the operations of other services, are counted at 64 KB.
        Element e = request.asElement();
        try {
            return switch (request.operation().name().toString()) {
                case "ReferenceDataRequest" -> EVENT_BYTES + Math.min(count(e, SECURITIES), REFERENCE_SECURITIES)
                        * (SECURITY_BYTES + (long) count(e, FIELDS) * VALUE_BYTES);
                case "HistoricalDataRequest" -> {
                    long rows = historyRows(e);
                    yield rows < 0 ? OTHER_BYTES
                            : EVENT_BYTES + SECURITY_BYTES + rows * (count(e, FIELDS) + 1) * VALUE_BYTES;
                }
                case "IntradayTickRequest" -> EVENT_BYTES + INTRADAY_ROWS * (TICK_VALUES + included(e)) * VALUE_BYTES;
                case "IntradayBarRequest" -> EVENT_BYTES + barRows(e) * BAR_VALUES * VALUE_BYTES;
                default -> OTHER_BYTES;
            };
        } catch (RuntimeException unreadable) {
            logger.debug("The size of the events of a {} is counted at {} bytes", request.operation().name(),
                    OTHER_BYTES, unreadable);
            return OTHER_BYTES;
        }
    }

    private static int count(Element request, Name name) {
        return request.hasElement(name) ? request.getElement(name).numValues() : 0;
    }

    /**
     * The rows of one security's history: the days, or weekdays, or periods from its start to its end date, at most
     * its maximum number of points; -1 without a readable start date.
     */
    private static long historyRows(Element request) {
        LocalDate from = date(request, START_DATE);
        if (from == null) return -1;
        LocalDate end = date(request, END_DATE);
        // The machine's own zone is meant: an open-ended history runs to the machine's today
        LocalDate to = end == null ? LocalDate.now(ZoneId.systemDefault()) : end;
        long days = Math.max(1, ChronoUnit.DAYS.between(from, to) + 1);
        String periodicity = text(request, PERIODICITY_SELECTION);
        long rows = switch (periodicity == null ? "DAILY" : periodicity) {
            case "WEEKLY" -> days / 7 + 1;
            case "MONTHLY" -> days / 28 + 1;
            case "QUARTERLY" -> days / 89 + 1;
            case "SEMI_ANNUALLY" -> days / 181 + 1;
            case "YEARLY" -> days / 365 + 1;
            default -> "ALL_CALENDAR_DAYS".equals(text(request, NON_TRADING_DAY_FILL_OPTION)) ? days
                    : days * 5 / 7 + 2;
        };
        if (request.hasElement(MAX_DATA_POINTS, true)) {
            rows = Math.min(rows, Math.max(1, request.getElementAsInt32(MAX_DATA_POINTS)));
        }
        return rows;
    }

    /**
     * The bars of one event: those of the whole range when they are fewer than an event holds.
     */
    private static long barRows(Element request) {
        if (!request.hasElement(START_DATE_TIME, true) || !request.hasElement(END_DATE_TIME, true)) {
            return INTRADAY_ROWS;
        }
        long minutes = Duration.between(BbDates.toOffsetDateTime(request.getElementAsDatetime(START_DATE_TIME)),
                BbDates.toOffsetDateTime(request.getElementAsDatetime(END_DATE_TIME))).toMinutes();
        long interval = request.hasElement(INTERVAL, true) ? Math.max(1, request.getElementAsInt32(INTERVAL)) : 1;
        return Math.clamp(minutes / interval + 1, 1, INTRADAY_ROWS);
    }

    /**
     * The values each tick carries on top of its time, type, value and size: one per {@code include...} flag set.
     */
    private static int included(Element request) {
        int included = 0;
        for (int i = 0; i < request.numElements(); i++) {
            Element element = request.getElement(i);
            if (element.name().toString().startsWith("include") && element.datatype() == Schema.Datatype.BOOL
                    && !element.isNull() && element.getValueAsBool()) {
                included++;
            }
        }
        return included;
    }

    private static @Nullable String text(Element request, Name name) {
        return request.hasElement(name, true) ? request.getElementAsString(name) : null;
    }

    private static @Nullable LocalDate date(Element request, Name name) {
        String text = text(request, name);
        if (text == null) return null;
        try {
            return LocalDate.parse(text, DateTimeFormatter.BASIC_ISO_DATE);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private void run() {
        try {
            while (true) {
                Event event = Connection.NO_TIMEOUT.equals(silence)
                        ? queue.nextEvent()
                        : queue.nextEvent(silence.toMillis());
                if (event == null || event.eventType() == Event.EventType.TIMEOUT) {
                    hold(null);
                    return;
                }
                if (!hold(event)) return;
            }
        } catch (InterruptedException e) {
            // stopped: whoever stopped it has told the reader why
        } catch (RuntimeException e) {
            stop(new BloombergException("Could not read the response to request " + correlationId, e));
        } catch (Error e) {
            stop(new BloombergException("Could not read the response to request " + correlationId, e));
            throw e;
        }
    }

    /**
     * Holds an event for the reader, or, for null, tells it Bloomberg went silent. An event that would take what is
     * held past the limit is not held: the response fails instead.
     *
     * @return whether more events are to come
     */
    private boolean hold(@Nullable Event event) {
        boolean cancel;
        lock.lock();
        try {
            if (stopped) return false;
            if (event == null) {
                silent = true;
                changed.signalAll();
                return false;
            }
            ended = MessageStream.isLast(event.eventType());
            if (heldBytes + eventSize <= limit) {
                held.add(event);
                heldBytes += eventSize;
                changed.signalAll();
                if (!warned && heldBytes >= WARNING * limit) {
                    warned = true;
                    logger.warn("The response to request {} holds about {} bytes unread, {}% of the limit of {} "
                            + "bytes set by Connection.backlogLimit: past it the request is cancelled", correlationId,
                            heldBytes, Math.round(100.0 * heldBytes / limit), limit);
                }
                return !ended;
            }
            cancel = fail(new BloombergException("The response to request " + correlationId + " was not read fast "
                    + "enough: what it holds unread passed the limit of " + limit + " bytes, set by "
                    + "Connection.backlogLimit, so it was cancelled"));
        } finally {
            lock.unlock();
        }
        release(cancel);
        return false;
    }

    /**
     * The next event Bloomberg sent, waiting for it as long as it takes; null when Bloomberg went silent for longer than
     * the request timeout.
     *
     * @throws RuntimeException     what stopped the response early
     * @throws InterruptedException if the reader is interrupted while it waits
     */
    @Nullable Event take() throws InterruptedException {
        lock.lockInterruptibly();
        try {
            while (held.isEmpty() && failure == null && !silent) changed.await();
            if (failure != null) throw onReadersThread(failure);
            Event event = held.poll();
            if (event != null) heldBytes -= eventSize;
            return event;
        } finally {
            lock.unlock();
        }
    }

    /**
     * The failure as the reader gets it: of the same kind and message, made on the reader's thread so that its trace
     * shows where the reader was, with the failure, made on the thread that stopped the response, as its cause. A kind
     * the library does not stop a response with is thrown as it is.
     */
    private static RuntimeException onReadersThread(RuntimeException failure) {
        String message = failure.getMessage();
        Class<?> kind = failure.getClass();
        if (kind == IllegalStateException.class) return new IllegalStateException(message, failure);
        if (kind == ConnectionException.class) return new ConnectionException(String.valueOf(message), failure);
        if (kind == BloombergException.class) return new BloombergException(String.valueOf(message), failure);
        return failure;
    }

    /**
     * Stops the response, if it is still running: the reader gets {@code why} at its next read, or at once if it is
     * waiting, what is held is dropped, and Bloomberg is told to stop unless it has already sent everything. Safe from
     * any thread; only the first call counts.
     */
    void stop(RuntimeException why) {
        boolean cancel;
        lock.lock();
        try {
            if (stopped) return;
            cancel = fail(why);
        } finally {
            lock.unlock();
        }
        release(cancel);
    }

    /**
     * Throws what stopped the response, as the reader gets it, once the response is stopped.
     */
    void checkNotStopped() {
        lock.lock();
        try {
            if (failure != null) throw onReadersThread(failure);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Records why the response stopped and drops what is held. Called under {@link #lock}, once.
     *
     * @return whether Bloomberg is still to be told to stop
     */
    private boolean fail(RuntimeException why) {
        stopped = true;
        failure = why;
        held.clear();
        heldBytes = 0;
        changed.signalAll();
        return !ended;
    }

    /**
     * Lets go of the thread that drains the queue and of what blpapi holds for the request, once it is stopped.
     */
    private void release(boolean cancel) {
        Thread drainer = thread;
        if (drainer != null && drainer != Thread.currentThread()) drainer.interrupt();
        if (cancel) {
            try {
                session.cancel(correlationId);
            } catch (RuntimeException e) {
                logger.debug("Could not cancel request {}", correlationId, e);
            }
        }
        try {
            queue.purge();
        } catch (RuntimeException e) {
            logger.debug("Could not purge the queue of request {}", correlationId, e);
        }
    }

    /**
     * Whether the thread that drains the queue has finished, for the tests.
     */
    boolean drained() {
        Thread drainer = thread;
        return drainer == null || !drainer.isAlive();
    }

    CorrelationID correlationId() {
        return correlationId;
    }
}
