package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.test.TestUtil;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Queue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The event queue of one request: what the double queued for it, in the order it was queued, read as blpapi's own
 * queue is read.
 * <p>
 * A reader waits for the next event for as long as it asks, and gets a {@code TIMEOUT} event with no message when
 * nothing arrived in that time; a wait of 0 waits for ever. A reader whose thread is interrupted gets an
 * {@link InterruptedException}, even when events are queued. A queue holds at most its capacity, and whoever queues
 * an event on a full queue waits until the reader takes one or the queue is purged. Purging drops what is queued and
 * what was still waiting to be queued for the requests sent before it.
 */
final class RecordedQueue extends EventQueue {

    private final int capacity;
    private final Queue<Event> events = new ArrayDeque<>();
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition notEmpty = lock.newCondition();
    private final Condition notFull = lock.newCondition();
    private long purges;

    /**
     * A queue with no limit, which never makes whoever queues on it wait.
     */
    RecordedQueue() {
        this(Integer.MAX_VALUE);
    }

    /**
     * @param capacity how many events the queue holds before whoever queues on it waits
     */
    RecordedQueue(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("A queue holds at least one event: " + capacity);
        this.capacity = capacity;
    }

    /**
     * Queues the events in order, waiting while the queue is full. What is still waiting to be queued when the queue
     * is purged, or when the queueing thread is interrupted, is dropped; the interrupt flag is kept.
     */
    void add(Collection<Event> queued) {
        long purged = purges();
        for (Event event : queued) {
            try {
                if (!put(event, purged)) return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * How many times the queue has been purged, for a double that queues an answer one event at a time to say which
     * purge drops the rest of it.
     */
    long purges() {
        lock.lock();
        try {
            return purges;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Queues one event, waiting while the queue is full.
     *
     * @param purged what {@link #purges()} answered when the request was sent
     * @return false, the event not queued, when the queue was purged since
     */
    boolean put(Event event, long purged) throws InterruptedException {
        lock.lockInterruptibly();
        try {
            while (purges == purged && events.size() >= capacity) notFull.await();
            if (purges != purged) return false;
            events.add(event);
            notEmpty.signalAll();
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Event nextEvent(long timeoutMillis) throws InterruptedException {
        // blpapi's queue throws at an interrupted reader even with Bloomberg's answer queued on it: seen with the
        // Desktop API, blpapi 3.26.10.1, November 2026; checked again by
        // RecordedQueueTest.blpapisQueueThrowsAtAnInterruptedReaderWithAnAnswerQueued.
        lock.lockInterruptibly();
        try {
            long nanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            while (events.isEmpty()) {
                if (timeoutMillis == 0) {
                    notEmpty.await();
                } else {
                    if (nanos <= 0) return TestUtil.createEvent(Event.EventType.TIMEOUT);
                    nanos = notEmpty.awaitNanos(nanos);
                }
            }
            Event event = events.remove();
            notFull.signalAll();
            return event;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Event nextEvent() throws InterruptedException {
        return nextEvent(0);
    }

    @Override
    public @Nullable Event tryNextEvent() {
        lock.lock();
        try {
            Event event = events.poll();
            if (event != null) notFull.signalAll();
            return event;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void purge() {
        lock.lock();
        try {
            events.clear();
            purges++;
            notFull.signalAll();
        } finally {
            lock.unlock();
        }
    }
}
