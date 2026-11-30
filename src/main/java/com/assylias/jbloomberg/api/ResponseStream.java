package com.assylias.jbloomberg.api;

import java.util.List;
import java.util.stream.Stream;

/**
 * The elements of one response, delivered as Bloomberg sends them. The method that returns the stream sends the request
 * first. Each message is decoded on the thread that reads the stream, one element at a time.
 * <p>
 * Read a stream to its end or close it. A stream that is neither keeps its request running until it is garbage
 * collected or its session ends.
 *
 * <h2>Memory</h2>
 * The library takes Bloomberg's answer as it arrives, whether or not it is read, and holds the part the reader has not
 * reached yet, undecoded. A reader that keeps up holds little. A reader that falls behind holds what arrives
 * meanwhile. When a response holds more than {@link Connection#backlogLimit()}, it is cancelled and the reader gets a
 * {@link BloombergException} naming the limit. A slow or forgotten stream never holds back the rest of its session.
 *
 * <h2>Threads, timeouts and failures</h2>
 * Read a stream once, on one thread: a second call to {@code iterator()} throws {@code IllegalStateException}.
 * <p>
 * {@link Connection#requestTimeout()} counts how long Bloomberg is silent, not how long the reader pauses. Once
 * Bloomberg has been silent for that long, the reader gets what arrived before, then a
 * {@link RequestTimeoutException}.
 * <p>
 * Interrupting the reading thread while it waits for Bloomberg cancels the request and throws a
 * {@link BloombergException}; the interrupt flag is kept. The elements of a message already decoded are delivered
 * first. Interrupting the thread that made the call, once the call has returned, does nothing to the stream.
 * <p>
 * Any failure while the stream is read cancels the request: a refusal by Bloomberg, a value that cannot be read, a
 * timeout. Every later {@code hasNext()} or {@code next()} then throws the same exception again. A caller who catches
 * it and reads on is thus never shown the rest as the end of the response.
 * <p>
 * Methods may be added to this interface in any 4.x release.
 *
 * @param <T> the type of the elements
 */
public interface ResponseStream<T> extends Iterable<T>, AutoCloseable {

    /**
     * Returns the elements as a sequential {@link Stream}. Closing the returned stream closes this one.
     * <p>
     * It counts as the one iteration this stream allows.
     *
     * @return the elements, in the order Bloomberg sends them
     * @throws IllegalStateException if this stream was already iterated
     */
    Stream<T> stream();

    /**
     * Reads every element into a list, then closes this stream.
     *
     * @return the elements, in the order Bloomberg sent them
     */
    default List<T> toList() {
        try (this) {
            return stream().toList();
        }
    }

    /**
     * Returns the security and field errors reported so far.
     *
     * @return a copy of the errors reported so far; complete once the stream has been read to its end
     */
    List<DataError> errors();

    /**
     * Cancels the request if it is still running.
     * <p>
     * It can be called more than once, and from any thread. A reader waiting for Bloomberg is released at once. A read
     * after the close throws {@link IllegalStateException}, unless the response had already ended. Closing the session,
     * or the view the stream was made from, closes the stream in the same way; the reader then gets the exception that
     * a call on the ended session gets.
     */
    @Override
    void close();
}
