package com.kazama.redis_cache_demo.seckill.config;

import com.kazama.redis_cache_demo.infra.schedule.job.SeckillWarmupSweepJob;
import org.quartz.*;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class SeckillWarmupQuartzConfig {

    @Bean
    public JobDetail seckillWarmupSweepJobDetail() {
        return JobBuilder
                .newJob(SeckillWarmupSweepJob.class)
                .withIdentity("seckillWarmupSweepJob", "seckill")
                .storeDurably()
                .build();
    }

    /** Fires at startup, then every minute: a warm-up is at most one minute late. */
    @Bean
    public Trigger seckillWarmupSweepTrigger(JobDetail seckillWarmupSweepJobDetail) {
        return TriggerBuilder.newTrigger()
                .forJob(seckillWarmupSweepJobDetail)
                .withIdentity("seckillWarmupSweepTrigger", "seckill")
                .withSchedule(SimpleScheduleBuilder.repeatMinutelyForever(1))
                .build();
    }
}
