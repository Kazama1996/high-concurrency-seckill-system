package com.kazama.redis_cache_demo.infra.schedule.job;

import com.kazama.redis_cache_demo.seckill.service.SeckillReconciliationService;
import lombok.RequiredArgsConstructor;
import org.quartz.DisallowConcurrentExecution;
import org.quartz.Job;
import org.quartz.JobExecutionContext;

import java.time.Instant;

/**
 * Periodic, not event-driven: an app crash right after the Lua deduction emits no event, and an
 * unknown outcome usually means the infra (DB, Kafka) is unhealthy anyway. Scanning the pending
 * set catches every case. Safe to run on several instances at once: compensate_stock.lua is
 * gated on SREM, so a unit is given back at most once.
 */
@RequiredArgsConstructor
@DisallowConcurrentExecution
public class SeckillReconciliationJob implements Job {

    private final SeckillReconciliationService seckillReconciliationService;

    @Override
    public void execute(JobExecutionContext context) {
        seckillReconciliationService.reconcile(Instant.now());
    }
}
