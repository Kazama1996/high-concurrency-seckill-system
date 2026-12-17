package com.kazama.redis_cache_demo.seckill.service;

import com.kazama.redis_cache_demo.infra.bloomfilter.impl.SeckillActivityBloomFilterService;
import com.kazama.redis_cache_demo.seckill.dto.SeckillActivityDTO;
import com.kazama.redis_cache_demo.seckill.dto.StockSnapshot;
import com.kazama.redis_cache_demo.seckill.enums.Status;
import com.kazama.redis_cache_demo.seckill.repository.SeckillActivityRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@Tag("unit")
class SeckillCacheWarmupServiceTest {

    @Mock private SeckillActivityRepository seckillActivityRepository;
    @Mock private SeckillActivityCacheService cacheService;
    @Mock private SeckillActivityBloomFilterService bloomFilterService;

    private SeckillCacheWarmupService service;

    private static final Long ACTIVITY_ID = 1L;
    private static final long MINUTES_BEFORE = 60;
    private static final Instant NOW = Instant.parse("2026-12-16T10:00:00Z");
    private static final ZonedDateTime ZONED_NOW = ZonedDateTime.ofInstant(NOW, ZoneId.systemDefault());

    @BeforeEach
    void setUp() {
        service = new SeckillCacheWarmupService(seckillActivityRepository, cacheService, bloomFilterService, MINUTES_BEFORE);
    }

    private static SeckillActivityDTO activity(Long id, Status status, ZonedDateTime start, ZonedDateTime end) {
        return new SeckillActivityDTO(id, 1L, BigDecimal.valueOf(100), BigDecimal.valueOf(50),
                100, 60, 1, start, end, status);
    }

    private void due(Long... ids) {
        when(seckillActivityRepository.findIdsToWarmUpAt(ZONED_NOW, ZONED_NOW.plusMinutes(MINUTES_BEFORE)))
                .thenReturn(List.of(ids));
    }

    @Test
    void notWarm_writesStockFromSnapshotThenActivity_ttlUntilEnd() {
        SeckillActivityDTO activity = activity(ACTIVITY_ID, Status.PENDING,
                ZONED_NOW.plusMinutes(30), ZONED_NOW.plusHours(1));
        StockSnapshot snapshot = new StockSnapshot(100, List.of());
        due(ACTIVITY_ID);
        when(cacheService.isWarm(ACTIVITY_ID)).thenReturn(false);
        when(seckillActivityRepository.findSeckillActivityById(ACTIVITY_ID)).thenReturn(Optional.of(activity));
        when(seckillActivityRepository.findStockSnapshot(ACTIVITY_ID)).thenReturn(Optional.of(snapshot));

        service.warmUpDueActivities(NOW);

        InOrder inOrder = inOrder(cacheService);
        inOrder.verify(cacheService).restoreStockIfAbsent(ACTIVITY_ID, snapshot, 3600L);
        inOrder.verify(cacheService).setActivity(ACTIVITY_ID, activity, 3600L);
    }

    @Test
    void afterSalesStarted_restoresRemainingStockAndBuyers_notTotalStock() {
        SeckillActivityDTO activity = activity(ACTIVITY_ID, Status.ACTIVE,
                ZONED_NOW.minusMinutes(5), ZONED_NOW.plusHours(1));
        StockSnapshot snapshot = new StockSnapshot(60, List.of(1L, 2L));
        due(ACTIVITY_ID);
        when(cacheService.isWarm(ACTIVITY_ID)).thenReturn(false);
        when(seckillActivityRepository.findSeckillActivityById(ACTIVITY_ID)).thenReturn(Optional.of(activity));
        when(seckillActivityRepository.findStockSnapshot(ACTIVITY_ID)).thenReturn(Optional.of(snapshot));

        service.warmUpDueActivities(NOW);

        verify(cacheService).restoreStockIfAbsent(eq(ACTIVITY_ID), eq(snapshot), anyLong());
    }

    @Test
    void alreadyWarm_skipsWithoutReadingDb() {
        due(ACTIVITY_ID);
        when(cacheService.isWarm(ACTIVITY_ID)).thenReturn(true);

        service.warmUpDueActivities(NOW);

        verify(seckillActivityRepository, never()).findSeckillActivityById(any());
        verify(seckillActivityRepository, never()).findStockSnapshot(any());
        verify(cacheService, never()).restoreStockIfAbsent(any(), any(), anyLong());
        verify(cacheService, never()).setActivity(any(), any(), anyLong());
    }

    @Test
    void addsListedIdsToBloomFilter_beforeWarming_evenIfAlreadyWarm() {
        // An activity created on another instance is not in this instance's filter; the sweep is
        // how this instance learns about it.
        due(1L, 2L);
        when(cacheService.isWarm(anyLong())).thenReturn(true);

        service.warmUpDueActivities(NOW);

        InOrder inOrder = inOrder(bloomFilterService, cacheService);
        inOrder.verify(bloomFilterService).addAll(List.of(1L, 2L));
        inOrder.verify(cacheService).isWarm(1L);
    }

    @Test
    void cancelledSinceListed_skips() {
        due(ACTIVITY_ID);
        when(cacheService.isWarm(ACTIVITY_ID)).thenReturn(false);
        when(seckillActivityRepository.findSeckillActivityById(ACTIVITY_ID)).thenReturn(Optional.of(
                activity(ACTIVITY_ID, Status.CANCELLED, ZONED_NOW.plusMinutes(30), ZONED_NOW.plusHours(1))));

        service.warmUpDueActivities(NOW);

        verify(cacheService, never()).restoreStockIfAbsent(any(), any(), anyLong());
        verify(cacheService, never()).setActivity(any(), any(), anyLong());
    }

    @Test
    void oneActivityFails_othersStillWarmed() {
        Long failing = 1L;
        Long healthy = 2L;
        SeckillActivityDTO activity = activity(healthy, Status.PENDING,
                ZONED_NOW.plusMinutes(30), ZONED_NOW.plusHours(1));
        StockSnapshot snapshot = new StockSnapshot(100, List.of());
        due(failing, healthy);
        when(cacheService.isWarm(failing)).thenThrow(new RuntimeException("Redis down"));
        when(cacheService.isWarm(healthy)).thenReturn(false);
        when(seckillActivityRepository.findSeckillActivityById(healthy)).thenReturn(Optional.of(activity));
        when(seckillActivityRepository.findStockSnapshot(healthy)).thenReturn(Optional.of(snapshot));

        service.warmUpDueActivities(NOW);

        verify(cacheService).restoreStockIfAbsent(eq(healthy), eq(snapshot), anyLong());
        verify(cacheService).setActivity(eq(healthy), eq(activity), anyLong());
    }

    @Test
    void listingActivitiesFails_propagates_soTheRunIsSkippedAndRetriedNextTime() {
        when(seckillActivityRepository.findIdsToWarmUpAt(any(), any()))
                .thenThrow(new DataAccessResourceFailureException("DB down"));

        assertThatThrownBy(() -> service.warmUpDueActivities(NOW))
                .isInstanceOf(DataAccessResourceFailureException.class);
        verifyNoInteractions(cacheService);
    }
}
