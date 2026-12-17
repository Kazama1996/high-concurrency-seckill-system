package com.kazama.redis_cache_demo.seckill.repository;

import com.kazama.redis_cache_demo.AbstractPostgresIntegrationTest;
import com.kazama.redis_cache_demo.order.entity.Orders;
import com.kazama.redis_cache_demo.order.enums.OrderStatus;
import com.kazama.redis_cache_demo.order.repository.OrderRepository;
import com.kazama.redis_cache_demo.seckill.dto.StockSnapshot;
import com.kazama.redis_cache_demo.seckill.entity.SeckillActivity;
import com.kazama.redis_cache_demo.seckill.enums.Status;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;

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

    @Test
    void findIdsToWarmUpAt_returnsStartingWithinHorizonOrOnSale_notLaterNotEndedNotCancelled() {
        ZonedDateTime now = ZonedDateTime.now();
        ZonedDateTime horizon = now.plusMinutes(60);
        Long startsWithinHorizon = seed(now.plusMinutes(30), now.plusHours(2), Status.PENDING);
        Long onSale = seed(now.minusHours(1), now.plusHours(1), Status.ACTIVE);
        // Ends before the horizon: shifting findIdsOnSaleAt to the horizon would wrongly drop it
        Long onSaleEndingBeforeHorizon = seed(now.minusHours(1), now.plusMinutes(10), Status.ACTIVE);
        Long startsAfterHorizon = seed(now.plusMinutes(90), now.plusHours(3), Status.PENDING);
        Long ended = seed(now.minusHours(2), now.minusMinutes(1), Status.ENDED);
        Long cancelled = seed(now.plusMinutes(30), now.plusHours(2), Status.CANCELLED);

        List<Long> result = repository.findIdsToWarmUpAt(now, horizon);

        assertThat(result).contains(startsWithinHorizon, onSale, onSaleEndingBeforeHorizon);
        assertThat(result).doesNotContain(startsAfterHorizon, ended, cancelled);
    }

    // ------------------------------------------------------------ findStockSnapshot

    @Autowired
    private OrderRepository orderRepository;

    private Long seedWithRemaining(int remainingStock) {
        ZonedDateTime now = ZonedDateTime.now();
        return repository.saveAndFlush(SeckillActivity.builder()
                .productId(1L)
                .originalPrice(BigDecimal.valueOf(100))
                .seckillPrice(BigDecimal.valueOf(50))
                .totalStock(10)
                .remainingStock(remainingStock)
                .maxQuantityPerOrder(5)
                .startTime(now.minusHours(1))
                .endTime(now.plusHours(1))
                .status(Status.ACTIVE)
                .build()).getId();
    }

    private void seedOrder(Long activityId, long userId, int quantity) {
        orderRepository.saveAndFlush(Orders.builder()
                .userId(userId)
                .productId(1L)
                .seckillActivityId(activityId)
                .quantity(quantity)
                .originalPrice(BigDecimal.valueOf(100))
                .seckillPrice(BigDecimal.valueOf(50))
                .orderStatus(OrderStatus.UNPAID)
                .build());
    }

    @Test
    void findStockSnapshot_returnsRemainingStockAndOnlyThatActivitysBuyers() {
        Long activityId = seedWithRemaining(6);
        Long otherActivityId = seedWithRemaining(10);
        seedOrder(activityId, 1L, 1);
        seedOrder(activityId, 2L, 3);   // quantity does not matter: one buyer, one member
        seedOrder(otherActivityId, 3L, 1);

        Optional<StockSnapshot> snapshot = repository.findStockSnapshot(activityId);

        assertThat(snapshot).isPresent();
        assertThat(snapshot.get().remainingStock()).isEqualTo(6);
        assertThat(snapshot.get().buyerIds()).containsExactlyInAnyOrder(1L, 2L);
    }

    @Test
    void findStockSnapshot_noOrders_returnsStockWithNoBuyers() {
        Long activityId = seedWithRemaining(10);

        Optional<StockSnapshot> snapshot = repository.findStockSnapshot(activityId);

        assertThat(snapshot).contains(new StockSnapshot(10, List.of()));
    }

    @Test
    void findStockSnapshot_unknownActivity_returnsEmpty() {
        assertThat(repository.findStockSnapshot(-1L)).isEmpty();
    }
}
