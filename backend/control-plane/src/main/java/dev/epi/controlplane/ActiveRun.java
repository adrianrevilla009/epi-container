package dev.epi.controlplane;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** A run that a thread of this process takes care of, and the ways to tell that thread something. */
final class ActiveRun {

    /** Ends a run early, on request. */
    static final class CancelledException extends RuntimeException {}

    /** What ended a pause. */
    enum Wake { RESUMED, NOBODY_CAME, SHUTDOWN }

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    /** Null until the run has been checked and starts. */
    private volatile Thread thread;
    private boolean closing;
    private boolean pauseRequested;
    private boolean paused;
    private boolean stopRequested;
    private Wake wake;

    private volatile boolean cancelled;
    private volatile boolean shuttingDown;
    private volatile Instant expiresAt = Instant.MAX;

    void start(Thread worker) {
        lock.lock();
        try {
            thread = worker;
            thread.start();
        } finally {
            lock.unlock();
        }
    }

    /** @return false if it still works after that time */
    boolean await(Duration time) throws InterruptedException {
        return thread == null || thread.join(time);
    }

    void cancel() {
        lock.lock();
        try {
            cancelled = true;
            if (!closing && thread != null) {
                thread.interrupt();
            }
        } finally {
            lock.unlock();
        }
    }

    boolean cancelled() {
        return cancelled;
    }

    void failIfCancelled() {
        if (cancelled) {
            throw new CancelledException();
        }
    }

    /** From here on, the run only cleans up after itself, which a late cancel must not interrupt. */
    void close() {
        lock.lock();
        try {
            closing = true;
            Thread.interrupted();
        } finally {
            lock.unlock();
        }
    }

    /** The backend stops. A paused run is saved, any other run ends. */
    void shutDown() {
        shuttingDown = true;
        if (!wake(Wake.SHUTDOWN)) {
            cancel();
        }
    }

    boolean shuttingDown() {
        return shuttingDown;
    }

    /** Asks a workspace to save its project folder and end. */
    void requestStop() {
        lock.lock();
        try {
            stopRequested = true;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** Waits for {@link #requestStop}. @return whether it was asked for, which this also takes back */
    boolean awaitStop(Duration atMost) throws InterruptedException {
        lock.lock();
        try {
            long nanos = atMost.toNanos();
            while (!stopRequested && nanos > 0) {
                nanos = changed.awaitNanos(nanos);
            }
            boolean requested = stopRequested;
            stopRequested = false;
            return requested;
        } finally {
            lock.unlock();
        }
    }

    /** Asks for a pause after the step that is running now. */
    void requestPause() {
        lock.lock();
        try {
            pauseRequested = true;
        } finally {
            lock.unlock();
        }
    }

    boolean takePauseRequest() {
        lock.lock();
        try {
            boolean requested = pauseRequested;
            pauseRequested = false;
            return requested;
        } finally {
            lock.unlock();
        }
    }

    /** @return false if the run is not paused */
    boolean resume() {
        return wake(Wake.RESUMED);
    }

    private boolean wake(Wake reason) {
        lock.lock();
        try {
            if (!paused || wake != null) {
                return false;
            }
            wake = reason;
            changed.signalAll();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** From here on, {@link #resume} is possible. */
    void beginPause() {
        lock.lock();
        try {
            paused = true;
            wake = null;
        } finally {
            lock.unlock();
        }
    }

    /** Lets the run's thread wait for a person, after {@link #beginPause}. */
    Wake waitForPerson(Duration atMost) throws InterruptedException {
        lock.lock();
        try {
            long nanos = atMost.toNanos();
            while (wake == null && nanos > 0) {
                nanos = changed.awaitNanos(nanos);
            }
            return wake == null ? Wake.NOBODY_CAME : wake;
        } finally {
            paused = false;
            lock.unlock();
        }
    }

    void setExpiry(Instant time) {
        expiresAt = time;
    }

    boolean isExpired() {
        return Instant.now().isAfter(expiresAt);
    }

    Duration remaining() {
        return Duration.between(Instant.now(), expiresAt);
    }
}
