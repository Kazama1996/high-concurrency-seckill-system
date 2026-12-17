package com.kazama.redis_cache_demo.infra.bloomfilter.impl;

import com.google.common.hash.Funnel;
import com.google.common.hash.Funnels;
import com.kazama.redis_cache_demo.infra.bloomfilter.AbstractBloomFilterService;
import com.kazama.redis_cache_demo.seckill.repository.SeckillActivityRepository;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;

import java.util.Collection;

@Service
@Slf4j
public class SeckillActivityBloomFilterService extends AbstractBloomFilterService<Long> {


    private final SeckillActivityRepository seckillActivityRepository;

    public SeckillActivityBloomFilterService( SeckillActivityRepository seckillActivityRepository){
        this.seckillActivityRepository = seckillActivityRepository;
    }

    @Override
    protected String getFilterName() {
        return "bloom:seckill:activity";
    }

    @Override
    protected long getExpectedInsertions() {
        return 500_00L;
    }

    @Override
    protected double getFalsePositiveRate() {
        return 0.001;
    }

    @Override
    protected Funnel<Long> getFunnel() {
        return Funnels.longFunnel();
    }

    @Override
    protected Collection<Long> loadAllIds() {
        return seckillActivityRepository.findAllIds();
    }
}
