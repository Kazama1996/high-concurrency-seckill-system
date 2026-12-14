package com.kazama.redis_cache_demo.seckill.config;

import com.kazama.redis_cache_demo.infra.schedule.job.SeckillReconciliationJob;
import org.quartz.*;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class SeckillReconciliationQuartzConfig {

    @Bean
    public JobDetail seckillReconciliationJobDetail() {
        return JobBuilder
                .newJob(SeckillReconciliationJob.class)
                .withIdentity("seckillReconciliationJob", "seckill")
                .storeDurably()
                .build();
    }

    @Bean
    public Trigger seckillReconciliationTrigger(JobDetail seckillReconciliationJobDetail) {
        return TriggerBuilder.newTrigger()
                .forJob(seckillReconciliationJobDetail)
                .withIdentity("seckillReconciliationTrigger", "seckill")
                .withSchedule(SimpleScheduleBuilder.repeatMinutelyForever(1))
                .build();
    }
}
