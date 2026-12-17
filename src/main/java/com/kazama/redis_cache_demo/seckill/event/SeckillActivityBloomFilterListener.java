package com.kazama.redis_cache_demo.seckill.event;

import com.kazama.redis_cache_demo.infra.bloomfilter.impl.SeckillActivityBloomFilterService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Adds a new activity to this instance's activity Bloom filter once its creation commits.
 * <p>
 * The filter is otherwise loaded only at startup, so without this an activity created after
 * startup would be rejected by {@code SeckillActivityService.rewarming} as "does not exist"
 * whenever it is missing from Redis, until the next restart.
 * <p>
 * AFTER_COMMIT, so a rolled-back creation adds nothing. It runs on the request thread before the
 * response is sent, and the client learns the activity id only from that response, so no request
 * for the id can reach this instance's filter before it is added.
 * <p>
 * Other instances' filters are caught up by the warm-up sweep, see
 * {@code SeckillCacheWarmupService#warmUpDueActivities}.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SeckillActivityBloomFilterListener {

    private final SeckillActivityBloomFilterService seckillActivityBloomFilterService;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onActivityCreated(SeckillActivityCreatedEvent event) {
        seckillActivityBloomFilterService.add(event.activityId());
        log.info("Added activity {} to the activity bloom filter", event.activityId());
    }
}
