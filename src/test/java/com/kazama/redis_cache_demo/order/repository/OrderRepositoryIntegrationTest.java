package com.kazama.redis_cache_demo.order.repository;

import com.kazama.redis_cache_demo.AbstractPostgresIntegrationTest;
import com.kazama.redis_cache_demo.order.entity.Orders;
import com.kazama.redis_cache_demo.order.enums.OrderStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class OrderRepositoryIntegrationTest extends AbstractPostgresIntegrationTest {

    private static final long ACTIVITY_ID = 7_000_001L;
    private static final long OTHER_ACTIVITY_ID = 7_000_002L;

    @Autowired
    private OrderRepository repository;

    private void seedOrder(long activityId, long userId) {
        repository.saveAndFlush(Orders.builder()
                .userId(userId)
                .productId(1L)
                .seckillActivityId(activityId)
                .quantity(1)
                .originalPrice(BigDecimal.valueOf(100))
                .seckillPrice(BigDecimal.valueOf(50))
                .orderStatus(OrderStatus.UNPAID)
                .build());
    }

    @Test
    void findUserIdsWithOrder_returnsOnlyAskedUsersWithAnOrderForThatActivity() {
        seedOrder(ACTIVITY_ID, 1L);
        seedOrder(ACTIVITY_ID, 2L);
        seedOrder(OTHER_ACTIVITY_ID, 3L);   // order for another activity
        seedOrder(ACTIVITY_ID, 4L);         // not asked about

        List<Long> result = repository.findUserIdsWithOrder(ACTIVITY_ID, List.of(1L, 2L, 3L, 5L));

        assertThat(result).containsExactlyInAnyOrder(1L, 2L);
    }
}
