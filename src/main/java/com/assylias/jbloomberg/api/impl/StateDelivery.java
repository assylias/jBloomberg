package com.assylias.jbloomberg.api.impl;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The thread of a session's own that tells the connection's listener about state changes and ends the session when
 * Bloomberg has ended it: one task at a time, in the order they were given.
 * <p>
 * blpapi's event thread hands a change over and returns. A listener that ran on that thread would wait for itself as
 * soon as it closed the session (blpapi's {@code stop()} waits for that thread) or authorised an identity (the answer
 * comes through that thread), and would hold up every subscription while it ran. On this thread it may do anything.
 * <p>
 * The thread is virtual, made on the first task and parked while idle; it ends after the last task, the one that tells
 * the listener the session has terminated.
 */
final class StateDelivery {

    private static final Logger logger = LoggerFactory.getLogger(StateDelivery.class);

    /**
     * How long a caller waits for the listener: as long as a close gives the consumers of the subscriptions, which are
     * told the same end.
     */
    static final Duration TIMEOUT = SubscriptionImpl.CLOSE_TIMEOUT;

    private final int session;
    private final ExecutorService thread;
    private volatile Future<?> last = java.util.concurrent.CompletableFuture.completedFuture(null);
    private volatile @Nullable Thread current;

    StateDelivery(int session) {
        this.session = session;
        this.thread = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("jbloomberg-session-" + session).factory());
    }

    /**
     * Runs a task after every task given before it. Nothing it throws reaches the caller or stops the tasks after it,
     * which may be the session's own end; an error also goes to this thread's uncaught-exception handler.
     *
     * @param end whether it is the last task: the thread ends once it has run, and any task given later is dropped
     */
    synchronized void submit(Runnable task, boolean end) {
        try {
            last = thread.submit(() -> {
                Thread self = Thread.currentThread();
                current = self;
                try {
                    task.run();
                } catch (RuntimeException e) {
                    logger.error("A session's state change could not be handled", e);
                } catch (Error e) {
                    logger.error("A session's state change could not be handled", e);
                    self.getUncaughtExceptionHandler().uncaughtException(self, e);
                }
            });
        } catch (RejectedExecutionException e) {
            logger.debug("A state change after the session terminated is dropped", e);
            return;
        }
        if (end) thread.shutdown();
    }

    /**
     * Whether the caller is this thread, which must not wait for a task given after the one it is running.
     */
    boolean isCurrentThread() {
        return Thread.currentThread() == current;
    }

    /**
     * Blocks until every task given so far has run, or for {@link #TIMEOUT}, whichever comes first, whether or not the
     * caller is interrupted meanwhile; its interrupt flag is kept. A listener still running at the timeout is logged.
     * It returns at once on this thread.
     */
    void await() {
        if (isCurrentThread()) return;
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    last.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                    return;
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (ExecutionException e) {
                    logger.debug("A state change task failed", e);
                    return;
                } catch (TimeoutException e) {
                    logger.warn("The state listener of Bloomberg session #{} is still busy after {} ms", session,
                            TIMEOUT.toMillis());
                    return;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
