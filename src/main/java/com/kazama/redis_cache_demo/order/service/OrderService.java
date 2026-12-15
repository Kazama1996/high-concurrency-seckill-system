package com.kazama.redis_cache_demo.order.service;


import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kazama.common.snowflake.SnowflakeGenerator;
import com.kazama.redis_cache_demo.infra.outbox.enums.OutboxStatus;
import com.kazama.redis_cache_demo.order.entity.Orders;
import com.kazama.redis_cache_demo.order.event.OrderCreatedEvent;
import com.kazama.redis_cache_demo.seckill.exception.SeckillDbStockExhaustedException;
import com.kazama.redis_cache_demo.seckill.kafka.config.KafkaTopicConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@RequiredArgsConstructor
@Slf4j
public class OrderService {

    /**
     * Stock guard + order + outbox in ONE statement. Run with autocommit (no @Transactional),
     * so the statement is its own transaction: Postgres commits as soon as it finishes and the
     * hot seckill_activities row lock is released server-side, without waiting for the app to
     * send COMMIT. The UPDATE comes first in the CTE; if it matches no row (not enough stock)
     * the INSERTs select from an empty set and nothing is written.
     *
     * <p><b>Keep in step with the schema.</b> This bypasses JPA, so nothing on the {@link Orders}
     * and {@link com.kazama.redis_cache_demo.order.entity.OrderCreatedOutbox} entities applies
     * here, and nothing fails at startup when they drift apart. When {@code orders} or
     * {@code order_created_outbox} changes ({@code src/main/resources/db/}), update this
     * statement too:
     * <ul>
     *   <li>A new NOT NULL column without a DB default makes every order fail at runtime. A
     *       nullable or defaulted one is silently left at NULL / its default.</li>
     *   <li>{@code created_at} / {@code updated_at} of both inserted rows come from {@code now()}
     *       (the DB clock, one value per statement), not from {@code @CreationTimestamp} /
     *       {@code @UpdateTimestamp} (the JVM clock). The {@code seckill_activities} UPDATE does
     *       not touch its {@code updated_at}.</li>
     *   <li>{@code order_status} / {@code status} are written as the enum's {@code name()},
     *       matching {@code @Enumerated(EnumType.STRING)}; {@code retry_count} as 0, matching the
     *       entity default.</li>
     * </ul>
     */
    private static final String CREATE_ORDER_SQL = """
            WITH stock AS (
                UPDATE seckill_activities
                SET remaining_stock = remaining_stock - :quantity
                WHERE id = :activityId AND remaining_stock >= :quantity
                RETURNING id
            ), ord AS (
                INSERT INTO orders (id, user_id, product_id, seckill_activity_id, quantity,
                                    original_price, seckill_price, order_status, created_at, updated_at)
                SELECT :orderId, :userId, :productId, stock.id, :quantity,
                       :originalPrice, :seckillPrice, :orderStatus, now(), now()
                FROM stock
                RETURNING id
            )
            INSERT INTO order_created_outbox (id, order_id, topic_name, payload, status, retry_count,
                                              created_at, updated_at)
            SELECT :outboxId, ord.id, :topicName, CAST(:payload AS jsonb), :outboxStatus, 0, now(), now()
            FROM ord
            RETURNING order_id
            """;

    private final NamedParameterJdbcTemplate jdbcTemplate;

    private final ObjectMapper objectMapper;

    private final SnowflakeGenerator snowflakeGenerator;


    public Orders createOrder(Orders entity){
      log.debug("create order :{}" ,entity);

        OrderCreatedEvent event = new OrderCreatedEvent(
                entity.getId(),
                entity.getSeckillActivityId(),
                entity.getProductId(),
                entity.getUserId(),
                entity.getQuantity(),
                entity.getOriginalPrice(),
                entity.getSeckillPrice()
        );
        String payload;
        try {
            payload = objectMapper.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize event, skip. activityId: {}", entity.getSeckillActivityId(), e);
            throw new RuntimeException("fail to parse order created outbox payload");
        }

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("activityId", entity.getSeckillActivityId())
                .addValue("quantity", entity.getQuantity())
                .addValue("orderId", entity.getId())
                .addValue("userId", entity.getUserId())
                .addValue("productId", entity.getProductId())
                .addValue("originalPrice", entity.getOriginalPrice())
                .addValue("seckillPrice", entity.getSeckillPrice())
                .addValue("orderStatus", entity.getOrderStatus().name())
                .addValue("outboxId", snowflakeGenerator.nextId())
                .addValue("topicName", KafkaTopicConfig.ORDER_NOTIFICATION_TOPIC_NAME)
                .addValue("payload", payload)
                .addValue("outboxStatus", OutboxStatus.PENDING.name());

        List<Long> created = jdbcTemplate.queryForList(CREATE_ORDER_SQL, params, Long.class);
        if (created.isEmpty()) {
            throw new SeckillDbStockExhaustedException(
                    "DB stock exhausted for activity: " + entity.getSeckillActivityId());
        }
        return entity;
    }
}
