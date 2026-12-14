package com.kazama.redis_cache_demo.seckill.service;

import com.kazama.redis_cache_demo.order.repository.OrderRepository;
import com.kazama.redis_cache_demo.seckill.dto.PendingBuyer;
import com.kazama.redis_cache_demo.seckill.dto.SeckillRequest;
import com.kazama.redis_cache_demo.seckill.repository.SeckillActivityRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Settles Redis deductions whose DB order outcome was never confirmed: the order write failed
 * with an unknown outcome (timeout, broken connection), the app crashed between the Lua
 * deduction and the order write, or the Redis reply was lost. Such buyers stay in
 * {@code seckill:pending:{id}}; once an entry is older than {@link #STALE_AFTER}, the DB decides:
 * <ul>
 *   <li>order exists: the deduction was right, just drop the pending entry</li>
 *   <li>no order: give the unit back and remove the buyer from the buyer set, so they can buy again</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SeckillReconciliationService {

    /**
     * Must be well above the longest an order write can take (Retry: 5 attempts with backoff,
     * each possibly waiting for a DB connection). An entry still in flight past this would be
     * compensated while its order commits afterwards, which oversells.
     */
    static final Duration STALE_AFTER = Duration.ofMinutes(5);

    /** Per activity per run; the rest are picked up by the next run. */
    static final int BATCH_LIMIT = 500;

    private final SeckillActivityRepository seckillActivityRepository;
    private final OrderRepository orderRepository;
    private final SeckillActivityCacheService seckillActivityCacheService;

    public void reconcile(Instant now) {
        long cutoffMillis = now.minus(STALE_AFTER).toEpochMilli();
        List<Long> activityIds = seckillActivityRepository
                .findIdsOnSaleAt(ZonedDateTime.ofInstant(now, ZoneId.systemDefault()));

        for (Long activityId : activityIds) {
            try {
                reconcileActivity(activityId, cutoffMillis);
            } catch (RuntimeException e) {
                // One activity failing (e.g. DB or Redis down) must not stop the others.
                log.error("Seckill reconciliation failed, will retry next run. activityId: {}", activityId, e);
            }
        }
    }

    void reconcileActivity(Long activityId, long cutoffMillis) {
        List<PendingBuyer> stale = seckillActivityCacheService
                .findPendingBuyersBefore(activityId, cutoffMillis, BATCH_LIMIT);
        if (stale.isEmpty()) {
            return;
        }

        // The DB is the source of truth. If this query fails it throws, and nothing is
        // compensated: "could not check" must never be treated as "no order".
        Set<Long> usersWithOrder = new HashSet<>(orderRepository.findUserIdsWithOrder(
                activityId, stale.stream().map(PendingBuyer::userId).toList()));

        int confirmed = 0;
        int compensated = 0;
        for (PendingBuyer buyer : stale) {
            if (usersWithOrder.contains(buyer.userId())) {
                seckillActivityCacheService.removePending(activityId, buyer.userId(), buyer.quantity());
                confirmed++;
            } else {
                long result = seckillActivityCacheService.compensateStock(
                        new SeckillRequest(activityId, buyer.userId(), buyer.quantity()));
                log.warn("No DB order for stale pending buyer, compensated Redis stock. activityId: {}, userId: {}, result: {}",
                        activityId, buyer.userId(), result);
                compensated++;
            }
        }
        log.info("Seckill reconciliation done. activityId: {}, confirmed: {}, compensated: {}",
                activityId, confirmed, compensated);
    }
}
