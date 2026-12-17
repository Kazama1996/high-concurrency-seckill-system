package com.kazama.redis_cache_demo.infra.schedule.job;

import com.kazama.redis_cache_demo.seckill.service.SeckillCacheWarmupService;
import lombok.RequiredArgsConstructor;
import org.quartz.DisallowConcurrentExecution;
import org.quartz.Job;
import org.quartz.JobExecutionContext;

import java.time.Instant;

/**
 * Periodic, not one-shot per activity: the job store is in memory, so a one-shot schedule was
 * lost on restart. See {@link SeckillCacheWarmupService} for why running it repeatedly, and on
 * several instances, is safe.
 */
@RequiredArgsConstructor
@DisallowConcurrentExecution
public class SeckillWarmupSweepJob implements Job {

    private final SeckillCacheWarmupService seckillCacheWarmupService;

    @Override
    public void execute(JobExecutionContext context) {
        seckillCacheWarmupService.warmUpDueActivities(Instant.now());
    }
}
