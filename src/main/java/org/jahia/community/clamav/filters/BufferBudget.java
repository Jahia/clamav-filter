package org.jahia.community.clamav.filters;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * A byte budget shared by every request body buffered for scanning. Each buffer reserves its bytes
 * here before allocating them and returns them once the request completes, so the heap held by
 * in-flight uploads stays below one configurable total, whatever the number of concurrent requests.
 */
public final class BufferBudget {

    private final AtomicLong inUse = new AtomicLong();
    private final LongSupplier limit;

    /**
     * @param limit supplies the total number of bytes that may be reserved at once; read on every
     *              reservation so a configuration change applies to the next request. A
     *              non-positive value disables the limit.
     */
    public BufferBudget(LongSupplier limit) {
        this.limit = limit;
    }

    /**
     * Reserves {@code bytes} if they fit in the remaining budget.
     *
     * @return {@code true} when the bytes are reserved and must later be given back with
     *         {@link #release(long)}, {@code false} when the budget cannot hold them
     */
    public boolean tryReserve(long bytes) {
        if (bytes <= 0) {
            return true;
        }
        final long max = limit.getAsLong();
        while (true) {
            final long current = inUse.get();
            if (max > 0 && bytes > max - current) {
                return false;
            }
            if (inUse.compareAndSet(current, current + bytes)) {
                return true;
            }
        }
    }

    /** Gives back bytes obtained from {@link #tryReserve(long)}. */
    public void release(long bytes) {
        if (bytes > 0) {
            inUse.addAndGet(-bytes);
        }
    }

    /** The number of bytes currently reserved. */
    public long inUse() {
        return inUse.get();
    }

    /** The current total, as supplied at construction. */
    public long limit() {
        return limit.getAsLong();
    }
}
