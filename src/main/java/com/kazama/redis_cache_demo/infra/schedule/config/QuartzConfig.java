package com.kazama.redis_cache_demo.infra.schedule.config;

import org.quartz.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.quartz.SchedulerFactoryBean;
import org.springframework.scheduling.quartz.SpringBeanJobFactory;

@Configuration
public class QuartzConfig {


    @Bean
    public SpringBeanJobFactory springBeanJobFactory(ApplicationContext applicationContext){
        AutowiringSpringBeanJobFactory jobFactory = new AutowiringSpringBeanJobFactory();
        jobFactory.setApplicationContext(applicationContext);
        return jobFactory;
    }

    @Bean
    public SchedulerFactoryBean schedulerFactoryBean(SpringBeanJobFactory jobFactory,
                                                     JobDetail[] jobDetails,
                                                     Trigger[] triggers,
                                                     @Value("${spring.quartz.auto-startup:true}") boolean autoStartup) {
        SchedulerFactoryBean factory = new SchedulerFactoryBean();
        // Defining our own SchedulerFactoryBean makes Spring Boot's Quartz auto-configuration
        // back off, so spring.quartz.* is not applied for us: read auto-startup explicitly.
        // Integration tests set it to false so background jobs don't race the jobs a test runs.
        factory.setAutoStartup(autoStartup);
        factory.setJobFactory(jobFactory);
        factory.setJobDetails(jobDetails);
        factory.setTriggers(triggers);
        return factory;
    }
    @Bean
    public Scheduler scheduler(SchedulerFactoryBean factory){
        return factory.getScheduler();
    }

}
