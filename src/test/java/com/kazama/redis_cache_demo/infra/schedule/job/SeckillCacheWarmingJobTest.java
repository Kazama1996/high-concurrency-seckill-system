package com.kazama.redis_cache_demo.infra.schedule.job;

import com.kazama.redis_cache_demo.seckill.dto.SeckillActivityDTO;
import com.kazama.redis_cache_demo.seckill.dto.StockSnapshot;
import com.kazama.redis_cache_demo.seckill.enums.Status;
import com.kazama.redis_cache_demo.seckill.repository.SeckillActivityRepository;
import com.kazama.redis_cache_demo.seckill.service.SeckillActivityCacheService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.quartz.JobDataMap;
import org.quartz.JobDetail;
import org.quartz.JobExecutionContext;

import java.math.BigDecimal;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Tag("unit")
@ExtendWith(MockitoExtension.class)
class SeckillCacheWarmingJobTest {

    private static final long ACTIVITY_ID = 1L;

    @Mock private SeckillActivityRepository seckillActivityRepository;
    @Mock private SeckillActivityCacheService seckillActivityCacheService;

    @InjectMocks private SeckillCacheWarmingJob job;

    private JobExecutionContext contextFor(long activityId) {
        JobDataMap data = new JobDataMap();
        data.put("activityId", activityId);
        JobDetail detail = mock(JobDetail.class);
        when(detail.getJobDataMap()).thenReturn(data);
        JobExecutionContext context = mock(JobExecutionContext.class);
        when(context.getJobDetail()).thenReturn(detail);
        return context;
    }

    @Test
    void execute_lateRunAfterSalesStarted_restoresRemainingStockAndBuyers_notTotalStock() throws Exception {
        ZonedDateTime now = ZonedDateTime.now();
        SeckillActivityDTO activity = new SeckillActivityDTO(ACTIVITY_ID, 1L, BigDecimal.valueOf(100),
                BigDecimal.valueOf(50), 100, 60, 1, now.minusMinutes(5), now.plusHours(1), Status.ACTIVE);
        StockSnapshot snapshot = new StockSnapshot(60, List.of(1L, 2L));
        when(seckillActivityRepository.findSeckillActivityById(ACTIVITY_ID)).thenReturn(Optional.of(activity));
        when(seckillActivityRepository.findStockSnapshot(ACTIVITY_ID)).thenReturn(Optional.of(snapshot));

        job.execute(contextFor(ACTIVITY_ID));

        verify(seckillActivityCacheService).restoreStockIfAbsent(eq(ACTIVITY_ID), eq(snapshot), anyLong());
    }
}
