package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.DataError;
import com.assylias.jbloomberg.api.ResponseStream;
import org.jspecify.annotations.Nullable;

import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * Elements delivered as Bloomberg sends them: the iterator pulls one message, hands over the elements it contained one
 * by one, and only pulls the next when those are exhausted.
 * <p>
 * Whatever fails, pulling a message or reading an element from it, closes the stream, and every later read throws the
 * same failure, so that a caller who catches it and reads on does not take what is left for the end of the response.
 *
 * @param <T> the element type
 */
final class ResponseStreamImpl<T> implements ResponseStream<T> {

    /**
     * Pulls the next message and returns the elements it held; an empty list means the message held none, null means
     * the response is over.
     */
    interface Pull<T> {
        @Nullable List<T> next();
    }

    /**
     * What the stream reads from, closed with it.
     */
    interface Source extends AutoCloseable {
        @Override
        void close();

        /**
         * Throws what stopped the response before its end, if anything did, such as the end of its session.
         */
        default void checkOpen() {
        }
    }

    private final Supplier<@Nullable Iterator<T>> pull;
    private final Supplier<List<DataError>> errors;
    private final Source onClose;
    private final AtomicBoolean closed = new AtomicBoolean();
    private @Nullable Iterator<T> current;
    private boolean exhausted;
    private boolean iterated;
    private @Nullable RuntimeException failure;

    ResponseStreamImpl(Pull<T> pull, Supplier<List<DataError>> errors, Source onClose) {
        this(() -> {
            List<T> elements = pull.next();
            return elements == null ? null : elements.iterator();
        }, errors, onClose);
    }

    private ResponseStreamImpl(Supplier<@Nullable Iterator<T>> pull, Supplier<List<DataError>> errors, Source onClose) {
        this.pull = pull;
        this.errors = errors;
        this.onClose = onClose;
    }

    static <T> ResponseStreamImpl<T> streaming(Supplier<@Nullable Iterator<T>> pull, Supplier<List<DataError>> errors, Source onClose) {
        return new ResponseStreamImpl<>(pull, errors, onClose);
    }

    @Override
    public Iterator<T> iterator() {
        if (iterated) throw new IllegalStateException("ResponseStream can only be iterated once");
        iterated = true;
        return new Iterator<>() {
            @Override
            public boolean hasNext() {
                if (failure != null) throw failure;
                try {
                    if (closed.get() && !exhausted) throw new IllegalStateException("The stream was closed");
                    if (!exhausted) onClose.checkOpen();
                    while ((current == null || !current.hasNext()) && !exhausted) {
                        Iterator<T> next = pull.get();
                        if (next == null) {
                            exhausted = true;
                            current = null;
                        } else {
                            current = next;
                        }
                    }
                } catch (RuntimeException e) {
                    throw fail(e);
                } catch (Error e) {
                    close();
                    throw e;
                }
                boolean hasMore = current != null && current.hasNext();
                if (!hasMore) close();
                return hasMore;
            }

            @Override
            public T next() {
                if (!hasNext()) throw new NoSuchElementException();
                try {
                    return Objects.requireNonNull(current).next();
                } catch (RuntimeException e) {
                    throw fail(e);
                } catch (Error e) {
                    close();
                    throw e;
                }
            }
        };
    }

    private RuntimeException fail(RuntimeException e) {
        failure = e;
        current = null;
        close();
        return e;
    }

    @Override
    public Stream<T> stream() {
        Spliterator<T> spliterator = Spliterators.spliteratorUnknownSize(iterator(), Spliterator.ORDERED | Spliterator.NONNULL);
        return StreamSupport.stream(spliterator, false).onClose(this::close);
    }

    @Override
    public List<DataError> errors() {
        return List.copyOf(errors.get());
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        onClose.close();
    }
}
