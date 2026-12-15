package com.kazama.redis_cache_demo.order.service;

import com.kazama.common.snowflake.SnowflakeGenerator;
import com.kazama.redis_cache_demo.AbstractPostgresIntegrationTest;
import com.kazama.redis_cache_demo.order.entity.Orders;
import com.kazama.redis_cache_demo.order.enums.OrderStatus;
import com.kazama.redis_cache_demo.seckill.exception.SeckillDbStockExhaustedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Runs the stock-guard CTE in {@link OrderService#createOrder} against a real Postgres.
 *
 * NOT_SUPPORTED overrides @DataJpaTest's rollback-per-test transaction, so each createOrder runs
 * under autocommit exactly as in production (its own transaction, committed by Postgres), and the
 * concurrency test's connections really race for the activity row. Rows are therefore committed:
 * the Postgres container is shared JVM-wide, so tearDown deletes everything this test wrote
 * (leftover PENDING outbox rows would otherwise be claimed by the outbox repository tests).
 */
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import(OrderService.class)
@ImportAutoConfiguration(JacksonAutoConfiguration.class)
class OrderServiceCreateOrderIntegrationTest extends AbstractPostgresIntegrationTest {

    @Autowired
    private OrderService orderService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private SnowflakeGenerator snowflakeGenerator;

    private final List<Long> activityIds = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (Long activityId : activityIds) {
            jdbcTemplate.update("""
                    DELETE FROM order_created_outbox
                    WHERE order_id IN (SELECT id FROM orders WHERE seckill_activity_id = ?)
                    """, activityId);
            jdbcTemplate.update("DELETE FROM orders WHERE seckill_activity_id = ?", activityId);
            jdbcTemplate.update("DELETE FROM seckill_activities WHERE id = ?", activityId);
        }
    }

    private long seedActivity(int remainingStock) {
        long id = snowflakeGenerator.nextId();
        jdbcTemplate.update("""
                INSERT INTO seckill_activities (id, product_id, original_price, seckill_price, total_stock,
                                                remaining_stock, max_quantity_per_order, start_time, end_time,
                                                status, created_at, updated_at)
                VALUES (?, 1, 100, 50, ?, ?, 5, now() - interval '1 hour', now() + interval '1 hour',
                        'ACTIVE', now(), now())
                """, id, remainingStock, remainingStock);
        activityIds.add(id);
        return id;
    }

    private Orders order(long activityId, long userId, int quantity) {
        return Orders.builder()
                .id(snowflakeGenerator.nextId())
                .userId(userId)
                .productId(1L)
                .seckillActivityId(activityId)
                .quantity(quantity)
                .originalPrice(new BigDecimal("100.00"))
                .seckillPrice(new BigDecimal("50.00"))
                .orderStatus(OrderStatus.UNPAID)
                .build();
    }

    private int remainingStock(long activityId) {
        return jdbcTemplate.queryForObject(
                "SELECT remaining_stock FROM seckill_activities WHERE id = ?", Integer.class, activityId);
    }

    private int orderCount(long activityId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM orders WHERE seckill_activity_id = ?", Integer.class, activityId);
    }

    private int outboxCount(long activityId) {
        return jdbcTemplate.queryForObject("""
                SELECT count(*) FROM order_created_outbox
                WHERE order_id IN (SELECT id FROM orders WHERE seckill_activity_id = ?)
                """, Integer.class, activityId);
    }

    private int outboxCountForOrder(long orderId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM order_created_outbox WHERE order_id = ?", Integer.class, orderId);
    }

    @Test
    void enoughStock_decrementsStock_andWritesOrderAndPendingOutbox() {
        long activityId = seedActivity(10);
        Orders order = order(activityId, 1L, 2);

        Orders returned = orderService.createOrder(order);

        assertThat(returned.getId()).isEqualTo(order.getId());
        assertThat(remainingStock(activityId)).isEqualTo(8);

        Map<String, Object> orderRow = jdbcTemplate.queryForMap(
                "SELECT * FROM orders WHERE id = ?", order.getId());
        assertThat(orderRow)
                .containsEntry("user_id", 1L)
                .containsEntry("product_id", 1L)
                .containsEntry("seckill_activity_id", activityId)
                .containsEntry("quantity", 2)
                .containsEntry("original_price", new BigDecimal("100.00"))
                .containsEntry("seckill_price", new BigDecimal("50.00"))
                .containsEntry("order_status", "UNPAID");

        Map<String, Object> outboxRow = jdbcTemplate.queryForMap(
                "SELECT *, payload ->> 'id' AS payload_order_id FROM order_created_outbox WHERE order_id = ?",
                order.getId());
        assertThat(outboxRow)
                .containsEntry("status", "PENDING")
                .containsEntry("retry_count", 0)
                .containsEntry("payload_order_id", String.valueOf(order.getId()));

        // now() is the statement's transaction start: one value for both rows.
        Timestamp orderCreatedAt = (Timestamp) orderRow.get("created_at");
        assertThat(orderCreatedAt).isEqualTo(orderRow.get("updated_at"));
        assertThat(outboxRow.get("created_at")).isEqualTo(orderCreatedAt);
    }

    @Test
    void notEnoughStock_throws_andWritesNothing() {
        long activityId = seedActivity(1);
        Orders order = order(activityId, 1L, 2);

        assertThatThrownBy(() -> orderService.createOrder(order))
                .isInstanceOf(SeckillDbStockExhaustedException.class);

        assertThat(remainingStock(activityId)).isEqualTo(1);
        assertThat(orderCount(activityId)).isZero();
        assertThat(outboxCountForOrder(order.getId())).isZero();
    }

    @Test
    void userAlreadyOrdered_uniqueViolation_rollsBackTheStockDecrementToo() {
        // uq_orders_user_activity fails the INSERT after the UPDATE already ran in the same
        // statement: the whole statement must roll back, or the DB would lose a unit.
        long activityId = seedActivity(10);
        Orders first = order(activityId, 1L, 1);
        orderService.createOrder(first);
        Orders second = order(activityId, 1L, 1);

        assertThatThrownBy(() -> orderService.createOrder(second))
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThat(remainingStock(activityId)).isEqualTo(9);
        assertThat(orderCount(activityId)).isEqualTo(1);
        assertThat(outboxCount(activityId)).isEqualTo(1);
        assertThat(outboxCountForOrder(second.getId())).isZero();
    }

    @Test
    void concurrentOrders_neverOversell() throws Exception {
        int stock = 5;
        int buyers = 20;
        long activityId = seedActivity(stock);

        ExecutorService pool = Executors.newFixedThreadPool(buyers);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        try {
            for (int i = 0; i < buyers; i++) {
                Orders order = order(activityId, 100L + i, 1);
                Callable<Boolean> buy = () -> {
                    startGate.await();
                    try {
                        orderService.createOrder(order);
                        return true;
                    } catch (SeckillDbStockExhaustedException e) {
                        return false;
                    }
                };
                results.add(pool.submit(buy));
            }
            startGate.countDown();

            int succeeded = 0;
            for (Future<Boolean> result : results) {
                try {
                    if (result.get(30, TimeUnit.SECONDS)) {
                        succeeded++;
                    }
                } catch (ExecutionException e) {
                    throw new AssertionError("createOrder failed with an unexpected exception", e.getCause());
                }
            }

            assertThat(succeeded).isEqualTo(stock);
        } finally {
            pool.shutdownNow();
        }

        assertThat(remainingStock(activityId)).isZero();
        assertThat(orderCount(activityId)).isEqualTo(stock);
        assertThat(outboxCount(activityId)).isEqualTo(stock);
    }
}
