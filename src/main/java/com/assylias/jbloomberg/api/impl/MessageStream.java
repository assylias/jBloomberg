package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergException;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.RequestException;
import com.assylias.jbloomberg.api.RequestTimeoutException;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Name;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Iterator;

/**
 * The messages of one request, read on the calling thread from what its {@link Drain} holds.
 * <p>
 * The library takes each event of a response off Bloomberg's queue as it arrives and keeps it as it came, undecoded;
 * the reader decodes one message at a time, so what is held decoded is the message being read, and what is held
 * undecoded is what Bloomberg has sent and the reader has not reached yet. A reader that keeps up holds little; one
 * that pauses holds what arrives meanwhile, up to the connection's backlog limit, and one that never reads holds it
 * until the stream is closed, collected, or its session ends.
 * <p>
 * Bloomberg sends an intraday tick response in messages of at most 5,000 ticks.
 */
final class MessageStream implements ResponseStreamImpl.Source {

    private static final Logger logger = LoggerFactory.getLogger(MessageStream.class);
    private static final Name REQUEST_FAILURE = Name.getName("RequestFailure");
    private static final Name REASON = Name.getName("reason");

    private final Drain drain;
    private final Duration timeout;
    private final Runnable onClose;
    private final long sentAt = System.nanoTime();

    private @Nullable Iterator<Message> messages;
    private Event.@Nullable EventType lastEventType;
    private boolean lastEventSeen;
    private volatile boolean closed;
    private long events;
    private long messageCount;
    private @Nullable String ending;

    /**
     * @param timeout how long Bloomberg may be silent, or {@link Connection#NO_TIMEOUT}: the drain counts it, and this
     *                says it to the reader
     * @param onClose run once the stream is closed and its request stopped
     */
    MessageStream(Drain drain, Duration timeout, Runnable onClose) {
        this.drain = drain;
        this.timeout = timeout;
        this.onClose = onClose;
    }

    /**
     * Whether an event of that type is the last Bloomberg sends for a request. A response arrives as zero or more
     * PARTIAL_RESPONSE events then exactly one RESPONSE event; an authorisation or a token ends on its own status.
     */
    static boolean isLast(Event.EventType type) {
        return type == Event.EventType.RESPONSE
                || type == Event.EventType.AUTHORIZATION_STATUS
                || type == Event.EventType.TOKEN_STATUS;
    }

    /**
     * @return the next response message, or null once Bloomberg has sent the whole response
     * @throws RequestException        if Bloomberg rejected the request
     * @throws RequestTimeoutException if Bloomberg sent nothing for longer than the timeout
     * @throws BloombergException      if the calling thread was interrupted, the interrupt flag restored, or the
     *                                 response held more than the backlog limit
     * @throws IllegalStateException   if the stream, or its session, was closed before the end of the response
     */
    @Nullable Element next() {
        while (true) {
            if (messages != null && messages.hasNext()) {
                Message message = messages.next();
                messageCount++;
                logger.trace("[{}] {}", drain.correlationId(), message);
                return message.asElement();
            }
            if (lastEventSeen) {
                end(String.valueOf(lastEventType));
                return null;
            }
            Event event = nextEvent();
            events++;
            Event.EventType type = event.eventType();
            lastEventType = type;
            if (type == Event.EventType.REQUEST_STATUS) {
                requestStatus(event);
                continue;
            }
            lastEventSeen = isLast(type);
            if (type == Event.EventType.AUTHORIZATION_STATUS || type == Event.EventType.TOKEN_STATUS) {
                logger.warn("Request {} was ended by a {} event, which no data request expects",
                        drain.correlationId(), type);
            } else if (type != Event.EventType.PARTIAL_RESPONSE && type != Event.EventType.RESPONSE) {
                logger.warn("Request {} received a {} event, which is read as part of its response",
                        drain.correlationId(), type);
            }
            messages = event.iterator();
        }
    }

    private Event nextEvent() {
        Event event;
        try {
            event = drain.take();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stop("interrupted");
            throw new BloombergException("The request was interrupted", e);
        } catch (RuntimeException e) {
            end("stopped: " + e.getMessage());
            throw e;
        }
        if (event == null) {
            stop("Bloomberg was silent for longer than " + timeout);
            throw new RequestTimeoutException("Bloomberg did not answer within " + timeout);
        }
        return event;
    }

    /**
     * A RequestFailure means Bloomberg will send nothing else: it is the request being refused, not a security. Its
     * error is its {@code reason}.
     */
    private void requestStatus(Event event) {
        for (Message message : event) {
            messageCount++;
            if (!REQUEST_FAILURE.equals(message.messageType())) continue;
            Element failure = message.asElement();
            ErrorInfo info = failure.hasElement(REASON, true)
                    ? Errors.of(failure.getElement(REASON))
                    : new ErrorInfo("REQUEST_FAILURE", null, 0, Errors.oneLine(failure));
            stop("refused: " + info);
            throw info.refusal();
        }
    }

    /**
     * Stops the request: nothing more is read, Bloomberg is told to stop sending unless it already sent everything,
     * and what it sent is dropped. Idempotent, and safe from any thread: a reader waiting meanwhile, or reading after,
     * gets an {@link IllegalStateException}.
     */
    @Override
    public void close() {
        close(new IllegalStateException("The stream was closed"));
    }

    /**
     * Stops the request as {@link #close()} does, the reader getting {@code why} instead.
     */
    void close(RuntimeException why) {
        if (closed) return;
        drain.stop(why);
        closed = true;
        end(lastEventSeen ? String.valueOf(lastEventType) : "closed early: " + why.getMessage());
        onClose.run();
    }

    /**
     * Throws what closed the stream, as its next read would, once it is closed: the reader of a stream its session
     * closed gets no more of the message in hand than the reader of a stream closed itself.
     */
    @Override
    public void checkOpen() {
        if (closed) drain.checkNotStopped();
    }

    private void stop(String how) {
        end(how);
        close();
    }

    private synchronized void end(String how) {
        if (ending != null) return;
        ending = "Request " + drain.correlationId() + " ended after " + events + " events and " + messageCount
                + " messages in " + Duration.ofNanos(System.nanoTime() - sentAt).toMillis() + " ms, the last a "
                + lastEventType + " event: " + how;
        logger.debug(ending);
    }

    /**
     * What was logged when the response ended, or null while it runs.
     */
    synchronized @Nullable String ending() {
        return ending;
    }
}
