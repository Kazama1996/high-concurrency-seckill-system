package com.kazama.redis_cache_demo.seckill.service;

import com.kazama.redis_cache_demo.infra.bloomfilter.impl.SeckillActivityBloomFilterService;
import com.kazama.redis_cache_demo.seckill.dto.SeckillActivityDTO;
import com.kazama.redis_cache_demo.seckill.dto.StockSnapshot;
import com.kazama.redis_cache_demo.seckill.enums.Status;
import com.kazama.redis_cache_demo.seckill.repository.SeckillActivityRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

/**
 * Warms the cache of every activity whose warm-up window is open, on a periodic sweep
 * ({@code SeckillWarmupSweepJob}) instead of a one-shot schedule per activity.
 * <p>
 * A one-shot Quartz job lived only in the in-memory job store, so a restart between creating an
 * activity and its warm-up dropped it silently. A sweep derives the work from the DB on every
 * run, so nothing is lost on restart: the next run (also the first one after startup) catches up.
 * <p>
 * Safe to run on several instances at once and to repeat: the stock is written by
 * restore_stock.lua only if the stock key is absent, so no "already warmed" flag or lock is needed.
 * <p>
 * Each run also adds the listed ids to this instance's activity Bloom filter. The filter is local
 * to each instance and only the instance that created an activity adds it at creation
 * ({@code SeckillActivityBloomFilterListener}); every instance runs this sweep, so the others catch
 * up within one run for every activity near or in its sale, the only ones rewarming serves.
 */
@Service
@Slf4j
public class SeckillCacheWarmupService {

    private final SeckillActivityRepository seckillActivityRepository;
    private final SeckillActivityCacheService seckillActivityCacheService;
    private final SeckillActivityBloomFilterService seckillActivityBloomFilterService;
    private final long minutesBefore;

    public SeckillCacheWarmupService(SeckillActivityRepository seckillActivityRepository,
                                     SeckillActivityCacheService seckillActivityCacheService,
                                     SeckillActivityBloomFilterService seckillActivityBloomFilterService,
                                     @Value("${seckill.warmup.minutes-before:60}") long minutesBefore) {
        this.seckillActivityRepository = seckillActivityRepository;
        this.seckillActivityCacheService = seckillActivityCacheService;
        this.seckillActivityBloomFilterService = seckillActivityBloomFilterService;
        this.minutesBefore = minutesBefore;
    }

    /**
     * Warms every activity that starts within {@code minutesBefore} of {@code now} or is on sale.
     * If listing the activities fails, the whole run is skipped and the next run retries it.
     */
    public void warmUpDueActivities(Instant now) {
        ZonedDateTime zonedNow = ZonedDateTime.ofInstant(now, ZoneId.systemDefault());
        List<Long> activityIds = seckillActivityRepository
                .findIdsToWarmUpAt(zonedNow, zonedNow.plusMinutes(minutesBefore));

        // Before warming: an activity created on another instance is not in this instance's filter,
        // so rewarming here would answer 404 for it whenever it is missing from Redis.
        seckillActivityBloomFilterService.addAll(activityIds);

        for (Long activityId : activityIds) {
            try {
                warmUp(activityId, zonedNow);
            } catch (RuntimeException e) {
                // One activity failing (e.g. DB or Redis down) must not stop the others.
                log.error("Cache warming failed, will retry next run. activityId: {}", activityId, e);
            }
        }
    }

    private void warmUp(Long activityId, ZonedDateTime now) {
        // Checked first so that, once warm, a run costs two Redis reads instead of a DB snapshot
        // (a join over every order of the activity) per activity per minute. If a key disappears
        // right after this check, the write below is still correct: restore_stock.lua is NX.
        if (seckillActivityCacheService.isWarm(activityId)) {
            return;
        }

        // Read fresh, not from a payload stored at creation: the activity may have been changed
        // or cancelled since.
        Optional<SeckillActivityDTO> found = seckillActivityRepository.findSeckillActivityById(activityId);
        if (found.isEmpty()) {
            log.warn("Activity {} not found, skip cache warming", activityId);
            return;
        }
        SeckillActivityDTO activity = found.get();
        if (activity.status() == Status.CANCELLED) {
            log.warn("Activity {} is cancelled, skip cache warming", activityId);
            return;
        }

        long ttl = ChronoUnit.SECONDS.between(now, activity.endTime());
        if (ttl <= 0) {
            log.warn("Activity {} already ended, skip cache warming", activityId);
            return;
        }

        // remaining_stock, not totalStock: warming after the sale started (Redis lost its data)
        // must not hand out the sold units again. Before the sale they are equal.
        Optional<StockSnapshot> snapshot = seckillActivityRepository.findStockSnapshot(activityId);
        if (snapshot.isEmpty()) {
            log.warn("Activity {} not found, skip cache warming", activityId);
            return;
        }

        // Stock before the activity JSON: with the JSON present but no stock key, deduct_stock.lua
        // answers "activity expired". Stock first, a request in between misses the JSON and rewarms.
        seckillActivityCacheService.restoreStockIfAbsent(activityId, snapshot.get(), ttl);
        seckillActivityCacheService.setActivity(activityId, activity, ttl);
        log.info("Cache warming success for activityId: {}, ttl: {}s", activityId, ttl);
    }
}
