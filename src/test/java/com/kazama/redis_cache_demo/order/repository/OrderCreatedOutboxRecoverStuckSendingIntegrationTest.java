package com.kazama.redis_cache_demo.order.repository;

import com.kazama.common.snowflake.SnowflakeGenerator;
import com.kazama.redis_cache_demo.AbstractPostgresIntegrationTest;
import com.kazama.redis_cache_demo.infra.outbox.enums.OutboxStatus;
import com.kazama.redis_cache_demo.order.entity.OrderCreatedOutbox;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

// NOT_SUPPORTED overrides @DataJpaTest's rollback-per-test transaction: the concurrency test needs
// the seeded rows committed so independent connections can race to recover them. Every call
// (seed, recover, read back) commits on its own; recoverStuckSending is @Transactional itself.
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OrderCreatedOutboxRecoverStuckSendingIntegrationTest extends AbstractPostgresIntegrationTest {

    private static final int MAX_RETRY = 5;

    @Autowired
    private OrderCreatedOutboxRepository repository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private SnowflakeGenerator snowflakeGenerator;

    @AfterEach
    void tearDown() {
        repository.deleteAll();
    }

    private OrderCreatedOutbox seed(OutboxStatus status, int retryCount, Instant updatedAt) {
        OrderCreatedOutbox saved = repository.saveAndFlush(OrderCreatedOutbox.builder()
                .orderId(snowflakeGenerator.nextId())
                .topicName("order.created")
                .payload("{}")
                .status(status)
                .retryCount(retryCount)
                .build());
        jdbcTemplate.update(
                "UPDATE order_created_outbox SET updated_at = ? WHERE id = ?",
                Timestamp.from(updatedAt), saved.getId());
        return saved;
    }

    private OrderCreatedOutbox seed(OutboxStatus status, Instant updatedAt) {
        return seed(status, 0, updatedAt);
    }

    // Truncated to microseconds (Postgres timestamptz precision) so the value written via JDBC and
    // the value bound into the query compare exactly at the strict `<` boundary.
    private static Instant cutoff() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private String statusOf(Long id) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM order_created_outbox WHERE id = ?", String.class, id);
    }

    private int retryCountOf(Long id) {
        return jdbcTemplate.queryForObject(
                "SELECT retry_count FROM order_created_outbox WHERE id = ?", Integer.class, id);
    }

    private Instant updatedAtOf(Long id) {
        return jdbcTemplate.queryForObject(
                "SELECT updated_at FROM order_created_outbox WHERE id = ?", Timestamp.class, id).toInstant();
    }

    @Test
    void stuckSending_markedFailed_retryCountIncremented_updatedAtRefreshed() {
        Instant cutoff = cutoff();
        OrderCreatedOutbox stuck = seed(OutboxStatus.SENDING, cutoff.minusSeconds(1));

        int recovered = repository.recoverStuckSending(cutoff, MAX_RETRY);

        assertThat(recovered).isEqualTo(1);
        assertThat(statusOf(stuck.getId())).isEqualTo("FAILED");
        assertThat(retryCountOf(stuck.getId())).isEqualTo(1);
        assertThat(updatedAtOf(stuck.getId())).isAfter(cutoff);
    }

    @Test
    void stuckSending_lastRetry_becomesDeadLetter() {
        Instant cutoff = cutoff();
        OrderCreatedOutbox stuck = seed(OutboxStatus.SENDING, MAX_RETRY - 1, cutoff.minusSeconds(1));

        repository.recoverStuckSending(cutoff, MAX_RETRY);

        assertThat(statusOf(stuck.getId())).isEqualTo("DEAD_LETTER");
        assertThat(retryCountOf(stuck.getId())).isEqualTo(MAX_RETRY);
    }

    @Test
    void sendingAtOrAfterCutoff_untouched() {
        Instant cutoff = cutoff();
        OrderCreatedOutbox atCutoff = seed(OutboxStatus.SENDING, cutoff);
        // e.g. recovered by another poller and re-claimed: a fresh SENDING, mid-send
        OrderCreatedOutbox fresh = seed(OutboxStatus.SENDING, cutoff.plusSeconds(1));

        int recovered = repository.recoverStuckSending(cutoff, MAX_RETRY);

        assertThat(recovered).isZero();
        assertThat(statusOf(atCutoff.getId())).isEqualTo("SENDING");
        assertThat(statusOf(fresh.getId())).isEqualTo("SENDING");
        assertThat(retryCountOf(fresh.getId())).isZero();
    }

    @Test
    void oldRowsInOtherStatuses_untouched() {
        Instant old = cutoff().minusSeconds(60);
        List<OrderCreatedOutbox> others = List.of(
                seed(OutboxStatus.PENDING, old),
                seed(OutboxStatus.FAILED, old),
                seed(OutboxStatus.SENT, old),
                seed(OutboxStatus.DEAD_LETTER, old));

        int recovered = repository.recoverStuckSending(cutoff(), MAX_RETRY);

        assertThat(recovered).isZero();
        assertThat(others).allSatisfy(o -> assertThat(retryCountOf(o.getId())).isZero());
        assertThat(statusOf(others.get(0).getId())).isEqualTo("PENDING");
        assertThat(statusOf(others.get(1).getId())).isEqualTo("FAILED");
        assertThat(statusOf(others.get(2).getId())).isEqualTo("SENT");
        assertThat(statusOf(others.get(3).getId())).isEqualTo("DEAD_LETTER");
    }

    @Test
    void recoveredTwice_secondCallIsNoOp() {
        Instant cutoff = cutoff();
        OrderCreatedOutbox stuck = seed(OutboxStatus.SENDING, cutoff.minusSeconds(1));

        int first = repository.recoverStuckSending(cutoff, MAX_RETRY);
        int second = repository.recoverStuckSending(cutoff, MAX_RETRY);

        assertThat(first).isEqualTo(1);
        assertThat(second).isZero();
        assertThat(retryCountOf(stuck.getId())).isEqualTo(1);
    }

    // The bug this replaces: SELECT stuck ids, then UPDATE by id. Two pollers could both select a
    // row before either updated it, and both increment retry_count. In one statement, a row is
    // recovered by exactly one caller however the calls interleave.
    @Test
    void concurrentRecoveries_eachStuckRowRecoveredExactlyOnce() throws Exception {
        int rows = 200;
        int callers = 4;
        Instant cutoff = cutoff();
        List<Long> ids = IntStream.range(0, rows)
                .mapToObj(i -> seed(OutboxStatus.SENDING, cutoff.minusSeconds(60)).getId())
                .toList();

        ExecutorService pool = Executors.newFixedThreadPool(callers);
        CountDownLatch ready = new CountDownLatch(callers);
        CountDownLatch start = new CountDownLatch(1);
        Callable<Integer> recoverTask = () -> {
            ready.countDown();
            start.await();
            return repository.recoverStuckSending(cutoff, MAX_RETRY);
        };

        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(recoverTask));
            }
            ready.await();
            start.countDown();

            int totalRecovered = 0;
            for (Future<Integer> f : futures) {
                totalRecovered += f.get(10, TimeUnit.SECONDS);
            }

            assertThat(totalRecovered).isEqualTo(rows);
            assertThat(ids).allSatisfy(id -> {
                assertThat(statusOf(id)).isEqualTo("FAILED");
                assertThat(retryCountOf(id)).isEqualTo(1);
            });
        } finally {
            pool.shutdownNow();
        }
    }
}
