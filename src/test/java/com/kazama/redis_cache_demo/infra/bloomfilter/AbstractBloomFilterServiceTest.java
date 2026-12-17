package com.kazama.redis_cache_demo.infra.bloomfilter;

import com.google.common.hash.Funnel;
import com.google.common.hash.Funnels;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AbstractBloomFilterServiceTest {

    /** loadAllIds() returns whatever the test sets, optionally blocking until released. */
    static class TestFilter extends AbstractBloomFilterService<Long> {
        volatile Supplier<Collection<Long>> source = List::of;

        @Override protected String getFilterName() { return "test"; }
        @Override protected long getExpectedInsertions() { return 1_000; }
        @Override protected double getFalsePositiveRate() { return 0.001; }
        @Override protected Funnel<Long> getFunnel() { return Funnels.longFunnel(); }
        @Override protected Collection<Long> loadAllIds() { return source.get(); }
    }

    private TestFilter filter;

    @BeforeEach
    void setUp() {
        filter = new TestFilter();
    }

    @Test
    void init_loadsAllIds() {
        filter.source = () -> List.of(1L, 2L);

        filter.init();

        assertThat(filter.mightContain(1L)).isTrue();
        assertThat(filter.mightContain(2L)).isTrue();
        assertThat(filter.mightContain(3L)).isFalse();
    }

    @Test
    void add_afterInit_isFound() {
        filter.init();

        filter.add(7L);

        assertThat(filter.mightContain(7L)).isTrue();
    }

    @Test
    void addAll_afterInit_isFound() {
        filter.init();

        filter.addAll(List.of(7L, 8L));

        assertThat(filter.mightContain(7L)).isTrue();
        assertThat(filter.mightContain(8L)).isTrue();
    }

    @Test
    void rebuild_whileLoading_oldFilterStillAnswers_thenAddDuringLoadIsKept() throws Exception {
        filter.source = () -> List.of(1L);
        filter.init();

        CountDownLatch loading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        filter.source = () -> {
            loading.countDown();
            await(release);
            // Read before id 9 was committed: the load itself does not contain it.
            return List.of(1L, 2L);
        };
        CompletableFuture<Void> rebuild = CompletableFuture.runAsync(filter::rebuild);
        assertThat(loading.await(5, TimeUnit.SECONDS)).isTrue();

        // Mid-load: a real id must not be rejected (the old filter is still live)
        assertThat(filter.mightContain(1L)).isTrue();
        // An activity created mid-load is added to this instance
        filter.add(9L);
        assertThat(filter.mightContain(9L)).isTrue();

        release.countDown();
        rebuild.get(5, TimeUnit.SECONDS);

        assertThat(filter.mightContain(1L)).isTrue();
        assertThat(filter.mightContain(2L)).isTrue();
        // Not lost by the swap to the new filter
        assertThat(filter.mightContain(9L)).isTrue();
    }

    @Test
    void rebuild_twoAtOnce_runOneAfterTheOther_soAnAddDuringEitherIsKept() throws Exception {
        filter.init();

        // The DB: ids committed so far. A load reads it when it runs.
        Set<Long> committed = ConcurrentHashMap.newKeySet();
        committed.add(1L);
        CountDownLatch firstLoading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger loadsStarted = new AtomicInteger();
        filter.source = () -> {
            List<Long> snapshot = List.copyOf(committed);
            if (loadsStarted.incrementAndGet() == 1) {
                // The first load has read the DB, then is slow to finish
                firstLoading.countDown();
                await(release);
            }
            return snapshot;
        };
        CompletableFuture<Void> first = CompletableFuture.runAsync(filter::rebuild);
        assertThat(firstLoading.await(5, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<Void> second = CompletableFuture.runAsync(filter::rebuild);

        // The second rebuild waits for the first instead of loading alongside it. Without that,
        // it would load now (before id 9 exists), finish first, and then the first rebuild would
        // swap in its own filter, which has no 9 either: 9 would be lost.
        Thread.sleep(200);
        assertThat(loadsStarted.get()).isEqualTo(1);

        // Activity 9 is created: commit, then add (AFTER_COMMIT)
        committed.add(9L);
        filter.add(9L);

        release.countDown();
        first.get(5, TimeUnit.SECONDS);
        second.get(5, TimeUnit.SECONDS);

        assertThat(loadsStarted.get()).isEqualTo(2);
        assertThat(filter.mightContain(1L)).isTrue();
        assertThat(filter.mightContain(9L)).isTrue();
    }

    @Test
    void rebuild_loadFails_keepsOldFilter_andLaterAddsStillWork() {
        filter.source = () -> List.of(1L);
        filter.init();
        filter.source = () -> { throw new IllegalStateException("DB down"); };

        try {
            filter.rebuild();
        } catch (IllegalStateException expected) {
            // propagated to the caller
        }
        filter.add(5L);

        assertThat(filter.mightContain(1L)).isTrue();
        assertThat(filter.mightContain(5L)).isTrue();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
