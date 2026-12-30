package dev.epi.runner;

import java.io.InputStream;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** An input stream that any thread can add to. A full one makes the sender wait. */
public final class QueueInputStream extends InputStream {

    private static final int LIMIT = 4 << 20;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final Deque<byte[]> parts = new ArrayDeque<>();
    private int offset;
    private int size;
    private boolean closed;
    private long patience = Long.MAX_VALUE;

    /** From now on, a read that gets nothing for this long fails. */
    public void setPatience(Duration limit) {
        lock.lock();
        try {
            patience = limit.toNanos();
        } finally {
            lock.unlock();
        }
    }

    public void add(byte[] data) {
        lock.lock();
        try {
            while (size >= LIMIT && !closed) {
                changed.awaitUninterruptibly();
            }
            if (!closed && data.length > 0) {
                parts.add(data.clone());
                size += data.length;
                changed.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int read() throws InterruptedIOException {
        byte[] one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
    }

    /** Waits for at least one byte, and returns -1 once this is closed and empty. */
    @Override
    public int read(byte[] into, int from, int length) throws InterruptedIOException {
        lock.lock();
        try {
            long left = patience;
            while (parts.isEmpty()) {
                if (closed) {
                    return -1;
                }
                if (left <= 0) {
                    throw new InterruptedIOException("Nothing came for too long");
                }
                left = changed.awaitNanos(left);
            }
            byte[] part = parts.peek();
            int count = Math.min(length, part.length - offset);
            System.arraycopy(part, offset, into, from, count);
            offset += count;
            size -= count;
            if (offset == part.length) {
                parts.remove();
                offset = 0;
            }
            changed.signalAll();
            return count;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while waiting");
        } finally {
            lock.unlock();
        }
    }

    /** More than zero only if a read would not wait. */
    @Override
    public int available() {
        lock.lock();
        try {
            return size;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        lock.lock();
        try {
            closed = true;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }
}
