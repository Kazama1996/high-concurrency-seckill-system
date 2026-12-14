package com.kazama.redis_cache_demo.seckill.service;

import com.kazama.redis_cache_demo.order.repository.OrderRepository;
import com.kazama.redis_cache_demo.seckill.dto.PendingBuyer;
import com.kazama.redis_cache_demo.seckill.dto.SeckillRequest;
import com.kazama.redis_cache_demo.seckill.repository.SeckillActivityRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@Tag("unit")
class SeckillReconciliationServiceTest {

    @Mock private SeckillActivityRepository seckillActivityRepository;
    @Mock private OrderRepository orderRepository;
    @Mock private SeckillActivityCacheService cacheService;

    private SeckillReconciliationService service;

    private static final Long ACTIVITY_ID = 1L;
    private static final Instant NOW = Instant.parse("2026-12-14T10:00:00Z");

    @BeforeEach
    void setUp() {
        service = new SeckillReconciliationService(seckillActivityRepository, orderRepository, cacheService);
    }

    @Test
    void reconcile_onlyLooksAtEntriesOlderThanStaleAfter() {
        when(seckillActivityRepository.findIdsOnSaleAt(any())).thenReturn(List.of(ACTIVITY_ID));
        when(cacheService.findPendingBuyersBefore(anyLong(), anyLong(), anyInt())).thenReturn(List.of());

        service.reconcile(NOW);

        long expectedCutoff = NOW.minus(SeckillReconciliationService.STALE_AFTER).toEpochMilli();
        verify(cacheService).findPendingBuyersBefore(ACTIVITY_ID, expectedCutoff, SeckillReconciliationService.BATCH_LIMIT);
        verifyNoInteractions(orderRepository);
    }

    @Test
    void reconcile_buyerWithOrder_onlyDropsPendingEntry() {
        when(seckillActivityRepository.findIdsOnSaleAt(any())).thenReturn(List.of(ACTIVITY_ID));
        when(cacheService.findPendingBuyersBefore(anyLong(), anyLong(), anyInt()))
                .thenReturn(List.of(new PendingBuyer(42L, 2)));
        when(orderRepository.findUserIdsWithOrder(ACTIVITY_ID, List.of(42L))).thenReturn(List.of(42L));

        service.reconcile(NOW);

        verify(cacheService).removePending(ACTIVITY_ID, 42L, 2);
        verify(cacheService, never()).compensateStock(any());
    }

    @Test
    void reconcile_buyerWithoutOrder_compensatesWithItsQuantity() {
        when(seckillActivityRepository.findIdsOnSaleAt(any())).thenReturn(List.of(ACTIVITY_ID));
        when(cacheService.findPendingBuyersBefore(anyLong(), anyLong(), anyInt()))
                .thenReturn(List.of(new PendingBuyer(42L, 2), new PendingBuyer(43L, 1)));
        when(orderRepository.findUserIdsWithOrder(ACTIVITY_ID, List.of(42L, 43L))).thenReturn(List.of(43L));

        service.reconcile(NOW);

        verify(cacheService).compensateStock(new SeckillRequest(ACTIVITY_ID, 42L, 2));
        verify(cacheService).removePending(ACTIVITY_ID, 43L, 1);
        verify(cacheService, never()).compensateStock(new SeckillRequest(ACTIVITY_ID, 43L, 1));
    }

    @Test
    void reconcile_orderLookupFails_compensatesNothing() {
        when(seckillActivityRepository.findIdsOnSaleAt(any())).thenReturn(List.of(ACTIVITY_ID));
        when(cacheService.findPendingBuyersBefore(anyLong(), anyLong(), anyInt()))
                .thenReturn(List.of(new PendingBuyer(42L, 2)));
        when(orderRepository.findUserIdsWithOrder(anyLong(), anyList()))
                .thenThrow(new DataAccessResourceFailureException("db down"));

        assertDoesNotThrow(() -> service.reconcile(NOW));

        verify(cacheService, never()).compensateStock(any());
        verify(cacheService, never()).removePending(anyLong(), anyLong(), anyInt());
    }

    @Test
    void reconcile_oneActivityFails_othersStillReconciled() {
        when(seckillActivityRepository.findIdsOnSaleAt(any())).thenReturn(List.of(1L, 2L));
        when(cacheService.findPendingBuyersBefore(eq(1L), anyLong(), anyInt()))
                .thenThrow(new RuntimeException("redis down"));
        when(cacheService.findPendingBuyersBefore(eq(2L), anyLong(), anyInt()))
                .thenReturn(List.of(new PendingBuyer(42L, 1)));
        when(orderRepository.findUserIdsWithOrder(2L, List.of(42L))).thenReturn(List.of());

        service.reconcile(NOW);

        verify(cacheService).compensateStock(new SeckillRequest(2L, 42L, 1));
    }
}
