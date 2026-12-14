package com.kazama.redis_cache_demo.seckill.repository;

import com.kazama.redis_cache_demo.AbstractPostgresIntegrationTest;
import com.kazama.redis_cache_demo.seckill.entity.SeckillActivity;
import com.kazama.redis_cache_demo.seckill.enums.Status;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.ZonedDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SeckillActivityRepositoryIntegrationTest extends AbstractPostgresIntegrationTest {

    @Autowired
    private SeckillActivityRepository repository;

    private Long seed(ZonedDateTime start, ZonedDateTime end, Status status) {
        return repository.saveAndFlush(SeckillActivity.builder()
                .productId(1L)
                .originalPrice(BigDecimal.valueOf(100))
                .seckillPrice(BigDecimal.valueOf(50))
                .totalStock(10)
                .remainingStock(10)
                .maxQuantityPerOrder(1)
                .startTime(start)
                .endTime(end)
                .status(status)
                .build()).getId();
    }

    @Test
    void findIdsOnSaleAt_returnsOnlyStartedNotEndedNotCancelled() {
        ZonedDateTime now = ZonedDateTime.now();
        Long onSale = seed(now.minusHours(1), now.plusHours(1), Status.ACTIVE);
        Long notStarted = seed(now.plusMinutes(10), now.plusHours(1), Status.PENDING);
        Long ended = seed(now.minusHours(2), now.minusMinutes(1), Status.ENDED);
        Long cancelled = seed(now.minusHours(1), now.plusHours(1), Status.CANCELLED);

        List<Long> result = repository.findIdsOnSaleAt(now);

        assertThat(result).contains(onSale);
        assertThat(result).doesNotContain(notStarted, ended, cancelled);
    }
}
