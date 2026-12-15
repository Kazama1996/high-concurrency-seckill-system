package com.kazama.redis_cache_demo.seckill.service;

import com.kazama.common.snowflake.SnowflakeGenerator;
import com.kazama.redis_cache_demo.infra.cache.CacheResult;
import com.kazama.redis_cache_demo.infra.cache.Status;
import com.kazama.redis_cache_demo.order.entity.Orders;
import com.kazama.redis_cache_demo.order.enums.OrderStatus;
import com.kazama.redis_cache_demo.order.exception.DuplicateOrderException;
import com.kazama.redis_cache_demo.order.exception.OrderDBUnavailableException;
import com.kazama.redis_cache_demo.order.service.OrderService;
import com.kazama.redis_cache_demo.seckill.dto.SeckillActivityDTO;
import com.kazama.redis_cache_demo.seckill.dto.SeckillRequest;
import com.kazama.redis_cache_demo.seckill.exception.SeckillActivityNotFoundException;
import com.kazama.redis_cache_demo.seckill.exception.SeckillDbStockExhaustedException;
import com.kazama.redis_cache_demo.seckill.exception.SeckillStockExhaustedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.retry.Retry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@Service
@Slf4j
@RequiredArgsConstructor
public class SeckillService {

    private final SeckillActivityCacheService seckillActivityCacheService;

    private final SeckillActivityService seckillActivityService;

    @Qualifier("orderDBCircuitBreaker")
    private final CircuitBreaker orderDBCircuitBreaker;

    @Qualifier("orderCreationRetry")
    private final Retry orderCreationRetry;

    private final OrderService orderService;

    private final SnowflakeGenerator snowflakeGenerator;



    public Long deductStock(SeckillRequest request) {
        log.debug("Start to  deduct seckill ");

        final Long activityId = request.activityId();
        final Long userId = request.userId();
        final Integer quantity = request.quantity();

        CacheResult<SeckillActivityDTO> activity = seckillActivityCacheService.getActivity(activityId);


        if (Status.NULL_HIT.equals(activity.status())) {
            throw new SeckillActivityNotFoundException("Seckill activity not found: " + activityId);
        }

        SeckillActivityDTO dto;

        if (Status.MISS.equals(activity.status())) {
            dto = seckillActivityService.rewarming(activityId);
        } else {
            dto = activity.value();
        }

        if (quantity < 1 || quantity > dto.maxQuantityPerOrder()) {
            throw new IllegalArgumentException(
                    "Invalid quantity: " + quantity + ", max allowed: " + dto.maxQuantityPerOrder()
            );
        }

        ZonedDateTime now = ZonedDateTime.now();

        if(now.isAfter(dto.endTime()) || now.isBefore(dto.startTime())){
            throw new SeckillActivityNotFoundException("Seckill Activity is expire"+activityId);
        }

        // Build the order (incl. generating its id, which can fail, e.g. on clock rollback)
        // BEFORE the Lua deduction: once Redis is deducted, the only step left before the DB
        // call must be one that cannot fail, or the unit would be lost with nothing to give it
        // back. Sold-out/duplicate requests waste an id; ids need not be contiguous.
        Orders orders = Orders
                .builder()
                .id(snowflakeGenerator.nextId())
                .userId(userId)
                .productId(dto.productId())
                .seckillActivityId(dto.id())
                .quantity(quantity)
                .originalPrice(dto.originalPrice())
                .seckillPrice(dto.seckillPrice())
                .orderStatus(OrderStatus.UNPAID)
                .build();

        // Acquire the order-DB permit BEFORE the Lua deduction: if the breaker is open we must
        // reject while Redis is still untouched, otherwise the unit is lost and the user's retry
        // is rejected by Lua as a duplicate (-2).
        if(!orderDBCircuitBreaker.tryAcquirePermission()){
            throw new OrderDBUnavailableException("Order db circuit breaker is open");
        }

        // Every exit must settle the permit exactly once. Paths that never reach the DB
        // (sold out, duplicate, Redis error, ...) release it instead of recording a result:
        // counting them as successes would let half-open probes that never tested the DB
        // close the breaker, while not settling them would leak the half-open permits.
        boolean dbCalled = false;
        long start = 0L;
        // Every failed order-creation attempt (Retry may run several). Compensation looks at
        // all of them, not just the last one: an earlier attempt may have committed.
        List<Throwable> attemptFailures = new ArrayList<>();
        try {
            long result = seckillActivityCacheService.deductStock(request);

            if (result == -1L) {
                throw new SeckillActivityNotFoundException("Activity expired: " + activityId);
            }

            if(result == -2L){
                throw new DuplicateOrderException("Order is duplicate for activity " + activityId + ", userId: " + userId);
            }

            if (result == -3L) {
                throw new SeckillStockExhaustedException("Stock exhausted for activity: " + activityId);
            }

            Supplier<Orders> supplier = Retry.decorateSupplier(orderCreationRetry , () -> {
                try {
                    return orderService.createOrder(orders);
                } catch (RuntimeException | Error e) {
                    attemptFailures.add(e);
                    throw e;
                }
            });

            start = System.currentTimeMillis();
            dbCalled = true;
            Orders res = supplier.get();
            long duration = System.currentTimeMillis() - start;
            orderDBCircuitBreaker.onSuccess(duration, TimeUnit.MILLISECONDS);

            confirmPending(request);

            log.info("Seckill success, activityId: {}, userId: {}, remaining: {}", activityId, userId, result);
            return res.getId();
        } catch (Throwable t) {
            if (dbCalled) {
                long duration = System.currentTimeMillis() - start;
                if (t instanceof SeckillDbStockExhaustedException) {
                    // The DB ran the statement and answered correctly: a business rejection, not
                    // a DB fault. Recorded as a success, not ignored: an ignored call only releases
                    // its permit, so a half-open breaker seeing mostly rejections would never
                    // collect its probe results and would stay at 3 concurrent DB calls.
                    orderDBCircuitBreaker.onSuccess(duration, TimeUnit.MILLISECONDS);
                } else {
                    orderDBCircuitBreaker.onError(duration , TimeUnit.MILLISECONDS , t);
                }
                if (noAttemptWroteTheOrder(attemptFailures, t)) {
                    // Every attempt must qualify, not just the last: "timeout, then DB stock
                    // exhausted" may mean the timed-out attempt committed and took the last unit,
                    // which is exactly why the retry saw none. That user may own an order, so
                    // they are left for reconciliation rather than released.
                    if (attemptFailures.stream().anyMatch(e -> e instanceof SeckillDbStockExhaustedException)) {
                        releaseBuyer(request, t);
                    } else {
                        compensateCacheStock(request, t);
                    }
                }
                // Otherwise the outcome is unknown (the order may have committed): leave Redis
                // as is. Giving the unit back could oversell; a reconciliation job is the fix.
            } else {
                orderDBCircuitBreaker.releasePermission();
            }
            throw t;
        }
    }

    /**
     * Whether every order-creation attempt definitely wrote nothing, so the Redis deduction can
     * be settled now instead of waiting for reconciliation. See {@link #definitelyNotWritten}.
     *
     * {@code thrown} must itself be one of the attempt failures (Retry rethrows the last one).
     * Otherwise it came from somewhere else, e.g. a step after a retry that succeeded, and the
     * order may well be committed. This also rules out an empty list.
     */
    private static boolean noAttemptWroteTheOrder(List<Throwable> attemptFailures, Throwable thrown) {
        return attemptFailures.contains(thrown)
                && attemptFailures.stream().allMatch(SeckillService::definitelyNotWritten);
    }

    /**
     * Deliberately narrow, and matched by exact type. Only two failures prove nothing was written:
     * <ul>
     *   <li>{@link CannotGetJdbcConnectionException}: thrown by {@code DataSourceUtils.getConnection},
     *       before any SQL was sent. {@code OrderService.createOrder} runs one statement under
     *       autocommit (no Spring transaction), so this replaces {@code CannotCreateTransactionException}.
     *       Its parent {@code DataAccessResourceFailureException} does NOT qualify: it also covers
     *       I/O errors after the statement was sent, when the autocommit may already have happened.</li>
     *   <li>{@link SeckillDbStockExhaustedException}: the stock-guard CTE matched no row, so its
     *       INSERTs selected from an empty set.</li>
     * </ul>
     * Timeouts and broken connections are excluded: the statement may have committed.
     * {@code DataIntegrityViolationException} is excluded too: hitting
     * {@code uq_orders_user_activity} means the user may already have an order.
     */
    private static boolean definitelyNotWritten(Throwable e) {
        return e instanceof CannotGetJdbcConnectionException
                || e instanceof SeckillDbStockExhaustedException;
    }

    /**
     * The DB order is committed: drop the pending entry so reconciliation skips it. Best effort:
     * the order already succeeded, so a Redis failure here must not fail the request. A leftover
     * entry is harmless, since reconciliation finds the order in the DB and only removes it.
     */
    private void confirmPending(SeckillRequest request) {
        try {
            seckillActivityCacheService.removePending(request.activityId(), request.userId(), request.quantity());
        } catch (RuntimeException e) {
            log.warn("Failed to remove pending entry, reconciliation will clear it. activityId: {}, userId: {}",
                    request.activityId(), request.userId(), e);
        }
    }

    /**
     * The DB stock guard rejected the order: removes the user from the buyer and pending sets so
     * they can try again, but does NOT give the unit back (Redis held more stock than the DB;
     * see release_buyer.lua). Like {@link #compensateCacheStock}, a failure here is attached to
     * the original exception, never thrown in its place. If it fails, the pending entry stays and
     * reconciliation gives the unit back once; the next request that takes it is rejected by the
     * DB again and dropped, so Redis still converges.
     */
    private void releaseBuyer(SeckillRequest request, Throwable cause) {
        try {
            long result = seckillActivityCacheService.releaseBuyer(request);
            log.warn("DB stock exhausted while Redis had stock, released buyer without restoring stock. "
                            + "activityId: {}, userId: {}, result: {}",
                    request.activityId(), request.userId(), result);
        } catch (RuntimeException e) {
            log.error("Failed to release buyer after DB stock exhausted. activityId: {}, userId: {}",
                    request.activityId(), request.userId(), e);
            cause.addSuppressed(e);
        }
    }

    /**
     * Redis-only compensation: gives the unit back to the cached stock and removes the user
     * from the buyer set, so they can buy again. A failure here is logged and attached to the
     * original exception, never thrown in its place: the caller must still see why the order
     * failed.
     */
    private void compensateCacheStock(SeckillRequest request, Throwable cause) {
        try {
            long result = seckillActivityCacheService.compensateStock(request);
            log.warn("DB order was not committed, compensated Redis stock. activityId: {}, userId: {}, result: {}",
                    request.activityId(), request.userId(), result);
        } catch (RuntimeException e) {
            log.error("Failed to compensate Redis stock, the unit stays deducted. activityId: {}, userId: {}",
                    request.activityId(), request.userId(), e);
            cause.addSuppressed(e);
        }
    }
}
