package org.jahia.community.clamav.filters;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BufferBudgetTest {

    @Test
    @DisplayName("reservations are granted while they fit in the total")
    void grantsWithinTotal() {
        final BufferBudget budget = new BufferBudget(() -> 100L);

        assertThat(budget.tryReserve(60)).isTrue();
        assertThat(budget.tryReserve(40)).isTrue();
        assertThat(budget.inUse()).isEqualTo(100L);
    }

    @Test
    @DisplayName("a reservation that does not fit is declined and leaves the total unchanged")
    void declinesBeyondTotal() {
        final BufferBudget budget = new BufferBudget(() -> 100L);
        budget.tryReserve(60);

        assertThat(budget.tryReserve(41)).isFalse();
        assertThat(budget.inUse()).isEqualTo(60L);
    }

    @Test
    @DisplayName("released bytes are available to the next reservation")
    void releaseMakesRoom() {
        final BufferBudget budget = new BufferBudget(() -> 100L);
        budget.tryReserve(100);

        budget.release(100);

        assertThat(budget.inUse()).isZero();
        assertThat(budget.tryReserve(100)).isTrue();
    }

    @Test
    @DisplayName("a change of the total applies to the next reservation")
    void totalIsReadOnEachReservation() {
        final AtomicLong total = new AtomicLong(10);
        final BufferBudget budget = new BufferBudget(total::get);

        assertThat(budget.tryReserve(20)).isFalse();
        total.set(20);
        assertThat(budget.tryReserve(20)).isTrue();
    }

    @Test
    @DisplayName("a non-positive total grants every reservation")
    void nonPositiveTotalIsUnlimited() {
        final BufferBudget budget = new BufferBudget(() -> 0L);

        assertThat(budget.tryReserve(Long.MAX_VALUE / 2)).isTrue();
    }

    @Test
    @DisplayName("concurrent reservations never exceed the total")
    void concurrentReservationsStayWithinTotal() throws Exception {
        final long total = 1000;
        final BufferBudget budget = new BufferBudget(() -> total);
        final int threads = 16;
        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        final CountDownLatch start = new CountDownLatch(1);
        try {
            final List<Future<Long>> granted = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                granted.add(pool.submit(() -> {
                    start.await();
                    long mine = 0;
                    for (int n = 0; n < 1000; n++) {
                        if (budget.tryReserve(7)) {
                            mine += 7;
                        }
                    }
                    return mine;
                }));
            }
            start.countDown();
            long sum = 0;
            for (Future<Long> f : granted) {
                sum += f.get(30, TimeUnit.SECONDS);
            }
            assertThat(sum).isEqualTo(budget.inUse()).isLessThanOrEqualTo(total);
        } finally {
            pool.shutdownNow();
        }
    }
}
