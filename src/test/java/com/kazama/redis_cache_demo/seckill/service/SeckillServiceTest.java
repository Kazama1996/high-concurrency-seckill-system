package com.kazama.redis_cache_demo.seckill.service;

import com.kazama.common.snowflake.SnowflakeGenerator;
import com.kazama.redis_cache_demo.infra.cache.CacheResult;
import com.kazama.redis_cache_demo.order.entity.Orders;
import com.kazama.redis_cache_demo.order.exception.DuplicateOrderException;
import com.kazama.redis_cache_demo.order.exception.OrderDBUnavailableException;
import com.kazama.redis_cache_demo.order.service.OrderService;
import com.kazama.redis_cache_demo.seckill.dto.SeckillActivityDTO;
import com.kazama.redis_cache_demo.seckill.dto.SeckillRequest;
import com.kazama.redis_cache_demo.seckill.enums.Status;
import com.kazama.redis_cache_demo.seckill.exception.SeckillActivityNotFoundException;
import com.kazama.redis_cache_demo.seckill.exception.SeckillDbStockExhaustedException;
import com.kazama.redis_cache_demo.seckill.exception.SeckillStockExhaustedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.ZonedDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@Tag("unit")
class SeckillServiceTest {

    @Mock private SeckillActivityCacheService seckillActivityCacheService;
    @Mock private SeckillActivityService seckillActivityService;
    @Mock private CircuitBreaker orderDBCircuitBreaker;
    @Mock private OrderService orderService;
    @Mock private SnowflakeGenerator snowflakeGenerator;

    private SeckillService seckillService;

    private static final Long ACTIVITY_ID = 1L;
    private static final Long USER_ID = 42L;
    private static final Long ORDER_ID = 99999L;

    @BeforeEach
    void setUp() {
        Retry retry = Retry.of("test", RetryConfig.custom().maxAttempts(1).build());
        seckillService = new SeckillService(
                seckillActivityCacheService,
                seckillActivityService,
                orderDBCircuitBreaker,
                retry,
                orderService,
                snowflakeGenerator
        );
    }

    // ------------------------------------------------------------------ helpers

    private SeckillActivityDTO activeActivity() {
        return new SeckillActivityDTO(
                ACTIVITY_ID, 100L,
                BigDecimal.valueOf(100), BigDecimal.valueOf(50),
                100, 50, 5,
                ZonedDateTime.now().minusHours(1),
                ZonedDateTime.now().plusHours(1),
                Status.ACTIVE
        );
    }

    private SeckillRequest request(int quantity) {
        return new SeckillRequest(ACTIVITY_ID, USER_ID, quantity);
    }

    private Orders savedOrder() {
        return Orders.builder().id(ORDER_ID).build();
    }

    // ------------------------------------------------------------------ tests

    @Test
    void deductStock_cacheHit_happyPath_returnsOrderId() {
        when(seckillActivityCacheService.getActivity(ACTIVITY_ID))
                .thenReturn(CacheResult.hit(activeActivity()));
        when(seckillActivityCacheService.deductStock(any())).thenReturn(49L);
        when(orderDBCircuitBreaker.tryAcquirePermission()).thenReturn(true);
        when(snowflakeGenerator.nextId()).thenReturn(ORDER_ID);
        when(orderService.createOrder(any())).thenReturn(savedOrder());

        Long result = seckillService.deductStock(request(1));

        assertEquals(ORDER_ID, result);
        verify(orderService).createOrder(any());
    }

    @Test
    void deductStock_success_removesPendingEntry() {
        stubUntilOrderCreation();
        when(orderService.createOrder(any())).thenReturn(savedOrder());

        seckillService.deductStock(request(2));

        verify(seckillActivityCacheService).removePending(ACTIVITY_ID, USER_ID, 2);
    }

    @Test
    void deductStock_removingPendingEntryFails_orderStillSucceeds() {
        stubUntilOrderCreation();
        when(orderService.createOrder(any())).thenReturn(savedOrder());
        doThrow(new RedisSystemException("redis down", new RuntimeException()))
                .when(seckillActivityCacheService).removePending(anyLong(), anyLong(), anyInt());

        assertEquals(ORDER_ID, seckillService.deductStock(request(1)));
        verify(orderDBCircuitBreaker, never()).onError(anyLong(), any(), any());
        verify(seckillActivityCacheService, never()).compensateStock(any());
    }

    @Test
    void deductStock_orderOutcomeUnknown_keepsPendingEntryForReconciliation() {
        stubUntilOrderCreation();
        when(orderService.createOrder(any())).thenThrow(new QueryTimeoutException("timeout"));

        assertThrows(QueryTimeoutException.class, () -> seckillService.deductStock(request(1)));

        verify(seckillActivityCacheService, never()).removePending(anyLong(), anyLong(), anyInt());
    }

    @Test
    void deductStock_cacheNullHit_throwsActivityNotFoundException() {
        when(seckillActivityCacheService.getActivity(ACTIVITY_ID))
                .thenReturn(CacheResult.nullHit());

        assertThrows(SeckillActivityNotFoundException.class,
                () -> seckillService.deductStock(request(1)));

        verifyNoInteractions(orderService);
    }

    @Test
    void deductStock_cacheMiss_rewarmsAndReturnsOrderId() {
        SeckillActivityDTO dto = activeActivity();
        when(seckillActivityCacheService.getActivity(ACTIVITY_ID))
                .thenReturn(CacheResult.miss());
        when(seckillActivityService.rewarming(ACTIVITY_ID)).thenReturn(dto);
        when(seckillActivityCacheService.deductStock(any())).thenReturn(49L);
        when(orderDBCircuitBreaker.tryAcquirePermission()).thenReturn(true);
        when(snowflakeGenerator.nextId()).thenReturn(ORDER_ID);
        when(orderService.createOrder(any())).thenReturn(savedOrder());

        Long result = seckillService.deductStock(request(1));

        assertEquals(ORDER_ID, result);
        verify(seckillActivityService).rewarming(ACTIVITY_ID);
    }

    @Test
    void deductStock_stockExhausted_throwsSeckillStockExhaustedException() {
        when(seckillActivityCacheService.getActivity(ACTIVITY_ID))
                .thenReturn(CacheResult.hit(activeActivity()));
        when(orderDBCircuitBreaker.tryAcquirePermission()).thenReturn(true);
        when(seckillActivityCacheService.deductStock(any())).thenReturn(-3L);

        assertThrows(SeckillStockExhaustedException.class,
                () -> seckillService.deductStock(request(1)));

        verifyNoInteractions(orderService);
        verify(orderDBCircuitBreaker).releasePermission();
        verify(orderDBCircuitBreaker, never()).onSuccess(anyLong(), any());
        verify(orderDBCircuitBreaker, never()).onError(anyLong(), any(), any());
    }

    @Test
    void deductStock_duplicateOrder_throwsDuplicateOrderException() {
        when(seckillActivityCacheService.getActivity(ACTIVITY_ID))
                .thenReturn(CacheResult.hit(activeActivity()));
        when(orderDBCircuitBreaker.tryAcquirePermission()).thenReturn(true);
        when(seckillActivityCacheService.deductStock(any())).thenReturn(-2L);

        assertThrows(DuplicateOrderException.class,
                () -> seckillService.deductStock(request(1)));

        verifyNoInteractions(orderService);
        verify(orderDBCircuitBreaker).releasePermission();
        verify(orderDBCircuitBreaker, never()).onSuccess(anyLong(), any());
        verify(orderDBCircuitBreaker, never()).onError(anyLong(), any(), any());
    }

    @Test
    void deductStock_activityKeyMissingInRedis_throwsActivityNotFoundException() {
        // Lua returns -1 when the stock key no longer exists (activity expired in Redis)
        when(seckillActivityCacheService.getActivity(ACTIVITY_ID))
                .thenReturn(CacheResult.hit(activeActivity()));
        when(orderDBCircuitBreaker.tryAcquirePermission()).thenReturn(true);
        when(seckillActivityCacheService.deductStock(any())).thenReturn(-1L);

        assertThrows(SeckillActivityNotFoundException.class,
                () -> seckillService.deductStock(request(1)));

        verifyNoInteractions(orderService);
        verify(orderDBCircuitBreaker).releasePermission();
        verify(orderDBCircuitBreaker, never()).onSuccess(anyLong(), any());
        verify(orderDBCircuitBreaker, never()).onError(anyLong(), any(), any());
    }

    @Test
    void deductStock_activityNotYetStarted_throwsActivityNotFoundException() {
        SeckillActivityDTO notStarted = new SeckillActivityDTO(
                ACTIVITY_ID, 100L,
                BigDecimal.valueOf(100), BigDecimal.valueOf(50),
                100, 100, 5,
                ZonedDateTime.now().plusMinutes(30),   // starts in the future
                ZonedDateTime.now().plusHours(2),
                Status.PENDING
        );
        when(seckillActivityCacheService.getActivity(ACTIVITY_ID))
                .thenReturn(CacheResult.hit(notStarted));

        assertThrows(SeckillActivityNotFoundException.class,
                () -> seckillService.deductStock(request(1)));

        verify(seckillActivityCacheService, never()).deductStock(any());
    }

    @Test
    void deductStock_activityAlreadyEnded_throwsActivityNotFoundException() {
        SeckillActivityDTO ended = new SeckillActivityDTO(
                ACTIVITY_ID, 100L,
                BigDecimal.valueOf(100), BigDecimal.valueOf(50),
                100, 0, 5,
                ZonedDateTime.now().minusHours(2),
                ZonedDateTime.now().minusHours(1),    // ended in the past
                Status.ENDED
        );
        when(seckillActivityCacheService.getActivity(ACTIVITY_ID))
                .thenReturn(CacheResult.hit(ended));

        assertThrows(SeckillActivityNotFoundException.class,
                () -> seckillService.deductStock(request(1)));

        verify(seckillActivityCacheService, never()).deductStock(any());
    }

    @Test
    void deductStock_quantityExceedsMax_throwsIllegalArgumentException() {
        // maxQuantityPerOrder = 5, requesting 10
        when(seckillActivityCacheService.getActivity(ACTIVITY_ID))
                .thenReturn(CacheResult.hit(activeActivity()));

        assertThrows(IllegalArgumentException.class,
                () -> seckillService.deductStock(request(10)));

        verify(seckillActivityCacheService, never()).deductStock(any());
    }

    @Test
    void deductStock_circuitBreakerOpen_throwsWithoutTouchingRedisStock() {
        when(seckillActivityCacheService.getActivity(ACTIVITY_ID))
                .thenReturn(CacheResult.hit(activeActivity()));
        when(orderDBCircuitBreaker.tryAcquirePermission()).thenReturn(false);

        assertThrows(OrderDBUnavailableException.class,
                () -> seckillService.deductStock(request(1)));

        // Stock and buyer set must stay untouched: otherwise the unit is lost and the
        // user's retry after recovery is rejected by Lua as a duplicate order (-2).
        verify(seckillActivityCacheService, never()).deductStock(any());
        verifyNoInteractions(orderService);
    }

    @Test
    void deductStock_luaThrows_releasesPermitWithoutRecordingOutcome() {
        when(seckillActivityCacheService.getActivity(ACTIVITY_ID))
                .thenReturn(CacheResult.hit(activeActivity()));
        when(orderDBCircuitBreaker.tryAcquirePermission()).thenReturn(true);
        when(seckillActivityCacheService.deductStock(any()))
                .thenThrow(new RedisSystemException("redis down", new RuntimeException()));

        assertThrows(RedisSystemException.class,
                () -> seckillService.deductStock(request(1)));

        verify(orderDBCircuitBreaker).releasePermission();
        verify(orderDBCircuitBreaker, never()).onError(anyLong(), any(), any());
        verifyNoInteractions(orderService);
    }

    @Test
    void deductStock_halfOpen_earlyReturnsDoNotConsumeOrCloseProbes() {
        // Real breaker: 3 half-open probes. Sold-out responses never reach the DB, so they
        // must neither leak a probe permit nor count as a successful probe.
        CircuitBreaker realBreaker = CircuitBreaker.of("orderDB-test", CircuitBreakerConfig.custom()
                .permittedNumberOfCallsInHalfOpenState(3)
                .build());
        realBreaker.transitionToOpenState();
        realBreaker.transitionToHalfOpenState();
        SeckillService service = new SeckillService(
                seckillActivityCacheService,
                seckillActivityService,
                realBreaker,
                Retry.of("test", RetryConfig.custom().maxAttempts(1).build()),
                orderService,
                snowflakeGenerator
        );

        when(seckillActivityCacheService.getActivity(ACTIVITY_ID))
                .thenReturn(CacheResult.hit(activeActivity()));
        when(seckillActivityCacheService.deductStock(any()))
                .thenReturn(-3L, -3L, -3L, 49L);
        when(snowflakeGenerator.nextId()).thenReturn(ORDER_ID);
        when(orderService.createOrder(any())).thenReturn(savedOrder());

        for (int i = 0; i < 3; i++) {
            assertThrows(SeckillStockExhaustedException.class,
                    () -> service.deductStock(request(1)));
        }
        assertEquals(CircuitBreaker.State.HALF_OPEN, realBreaker.getState());

        assertEquals(ORDER_ID, service.deductStock(request(1)));
        verify(orderService).createOrder(any());
    }

    @Test
    void deductStock_orderCreationFailsWithRetry_propagatesException() {
        when(seckillActivityCacheService.getActivity(ACTIVITY_ID))
                .thenReturn(CacheResult.hit(activeActivity()));
        when(seckillActivityCacheService.deductStock(any())).thenReturn(49L);
        when(orderDBCircuitBreaker.tryAcquirePermission()).thenReturn(true);
        when(snowflakeGenerator.nextId()).thenReturn(ORDER_ID);
        when(orderService.createOrder(any())).thenThrow(new RuntimeException("DB down"));

        assertThrows(RuntimeException.class,
                () -> seckillService.deductStock(request(1)));

        verify(orderDBCircuitBreaker).onError(anyLong(), any(), any());
        // Outcome unknown (generic failure): never compensate
        verify(seckillActivityCacheService, never()).compensateStock(any());
    }

    @Test
    void deductStock_orderIdGenerationFails_redisStockNeverDeducted() {
        // Order id is generated before the Lua deduction: a failure here must leave Redis
        // untouched, since nothing after this point would compensate it.
        when(seckillActivityCacheService.getActivity(ACTIVITY_ID))
                .thenReturn(CacheResult.hit(activeActivity()));
        when(snowflakeGenerator.nextId()).thenThrow(new IllegalStateException("clock moved backwards"));

        assertThrows(IllegalStateException.class,
                () -> seckillService.deductStock(request(1)));

        verify(seckillActivityCacheService, never()).deductStock(any());
        verify(orderDBCircuitBreaker, never()).tryAcquirePermission();
        verifyNoInteractions(orderService);
    }

    // ------------------------------------------------------------ compensation

    private void stubUntilOrderCreation() {
        when(seckillActivityCacheService.getActivity(ACTIVITY_ID))
                .thenReturn(CacheResult.hit(activeActivity()));
        when(orderDBCircuitBreaker.tryAcquirePermission()).thenReturn(true);
        when(seckillActivityCacheService.deductStock(any())).thenReturn(49L);
        when(snowflakeGenerator.nextId()).thenReturn(ORDER_ID);
    }

    @Test
    void deductStock_connectionNeverAcquired_compensatesRedisAndRethrows() {
        stubUntilOrderCreation();
        CannotGetJdbcConnectionException failure =
                new CannotGetJdbcConnectionException("Failed to obtain JDBC Connection");
        when(orderService.createOrder(any())).thenThrow(failure);

        CannotGetJdbcConnectionException thrown = assertThrows(CannotGetJdbcConnectionException.class,
                () -> seckillService.deductStock(request(1)));

        assertSame(failure, thrown);
        verify(seckillActivityCacheService).compensateStock(request(1));
        verify(orderDBCircuitBreaker).onError(anyLong(), any(), eq(failure));
    }

    @Test
    void deductStock_uniqueConstraintViolation_doesNotCompensate() {
        // uq_orders_user_activity: the user may already have a committed order, so giving the
        // unit back would oversell.
        stubUntilOrderCreation();
        when(orderService.createOrder(any()))
                .thenThrow(new DataIntegrityViolationException("uq_orders_user_activity"));

        assertThrows(DataIntegrityViolationException.class,
                () -> seckillService.deductStock(request(1)));

        verify(seckillActivityCacheService, never()).compensateStock(any());
    }

    @Test
    void deductStock_connectionLostAfterStatementSent_doesNotCompensate() {
        // The statement may have autocommitted before the connection broke. The parent type of
        // CannotGetJdbcConnectionException must not be mistaken for "never reached the DB".
        stubUntilOrderCreation();
        when(orderService.createOrder(any()))
                .thenThrow(new DataAccessResourceFailureException("I/O error: connection reset"));

        assertThrows(DataAccessResourceFailureException.class,
                () -> seckillService.deductStock(request(1)));

        verify(seckillActivityCacheService, never()).compensateStock(any());
    }

    @Test
    void deductStock_earlierRetryAttemptOutcomeUnknown_doesNotCompensateEvenIfLastFailureIsDefinite() {
        // Attempt 1 may have committed; attempt 2 failing to get a connection says nothing
        // about attempt 1, so the unit must not be given back.
        SeckillService service = new SeckillService(
                seckillActivityCacheService,
                seckillActivityService,
                orderDBCircuitBreaker,
                Retry.of("test-2-attempts", RetryConfig.custom()
                        .maxAttempts(2)
                        .waitDuration(Duration.ofMillis(1))
                        .build()),
                orderService,
                snowflakeGenerator
        );
        stubUntilOrderCreation();
        when(orderService.createOrder(any()))
                .thenThrow(new QueryTimeoutException("timeout"))
                .thenThrow(new CannotGetJdbcConnectionException("pool exhausted"));

        assertThrows(CannotGetJdbcConnectionException.class,
                () -> service.deductStock(request(1)));

        verify(orderService, times(2)).createOrder(any());
        verify(seckillActivityCacheService, never()).compensateStock(any());
    }

    @Test
    void deductStock_allRetryAttemptsNeverAcquiredConnection_compensatesOnce() {
        SeckillService service = new SeckillService(
                seckillActivityCacheService,
                seckillActivityService,
                orderDBCircuitBreaker,
                Retry.of("test-3-attempts", RetryConfig.custom()
                        .maxAttempts(3)
                        .waitDuration(Duration.ofMillis(1))
                        .build()),
                orderService,
                snowflakeGenerator
        );
        stubUntilOrderCreation();
        when(orderService.createOrder(any()))
                .thenThrow(new CannotGetJdbcConnectionException("pool exhausted"));

        assertThrows(CannotGetJdbcConnectionException.class,
                () -> service.deductStock(request(1)));

        verify(orderService, times(3)).createOrder(any());
        verify(seckillActivityCacheService, times(1)).compensateStock(request(1));
    }

    @Test
    void deductStock_retrySucceedsThenLaterStepThrows_doesNotCompensate() {
        // Attempt 1 never got a connection, attempt 2 committed the order. An exception
        // thrown after that (here: by onSuccess) is not an attempt failure, so the committed
        // order's unit must not be given back.
        SeckillService service = new SeckillService(
                seckillActivityCacheService,
                seckillActivityService,
                orderDBCircuitBreaker,
                Retry.of("test-2-attempts", RetryConfig.custom()
                        .maxAttempts(2)
                        .waitDuration(Duration.ofMillis(1))
                        .build()),
                orderService,
                snowflakeGenerator
        );
        stubUntilOrderCreation();
        when(orderService.createOrder(any()))
                .thenThrow(new CannotGetJdbcConnectionException("pool exhausted"))
                .thenReturn(savedOrder());
        doThrow(new IllegalStateException("boom"))
                .when(orderDBCircuitBreaker).onSuccess(anyLong(), any());

        assertThrows(IllegalStateException.class,
                () -> service.deductStock(request(1)));

        verify(orderService, times(2)).createOrder(any());
        verify(seckillActivityCacheService, never()).compensateStock(any());
    }

    @Test
    void deductStock_compensationItselfFails_originalExceptionStillPropagates() {
        stubUntilOrderCreation();
        CannotGetJdbcConnectionException failure = new CannotGetJdbcConnectionException("db down");
        when(orderService.createOrder(any())).thenThrow(failure);
        RedisSystemException redisDown = new RedisSystemException("redis down", new RuntimeException());
        when(seckillActivityCacheService.compensateStock(any())).thenThrow(redisDown);

        CannotGetJdbcConnectionException thrown = assertThrows(CannotGetJdbcConnectionException.class,
                () -> seckillService.deductStock(request(1)));

        assertSame(failure, thrown);
        assertArrayEquals(new Throwable[]{redisDown}, thrown.getSuppressed());
        verify(orderDBCircuitBreaker).onError(anyLong(), any(), eq(failure));
    }

    // ------------------------------------------------------------ DB stock guard rejected

    private SeckillService serviceWithAttempts(int maxAttempts) {
        return new SeckillService(
                seckillActivityCacheService,
                seckillActivityService,
                orderDBCircuitBreaker,
                Retry.of("test-" + maxAttempts + "-attempts", RetryConfig.custom()
                        .maxAttempts(maxAttempts)
                        .waitDuration(Duration.ofMillis(1))
                        .build()),
                orderService,
                snowflakeGenerator
        );
    }

    @Test
    void deductStock_dbStockExhausted_releasesBuyerWithoutRestoringStock() {
        // Redis held a unit the DB did not have: giving it back would keep Redis above zero
        // after a sell-out, so only the user is released.
        stubUntilOrderCreation();
        SeckillDbStockExhaustedException failure = new SeckillDbStockExhaustedException("db sold out");
        when(orderService.createOrder(any())).thenThrow(failure);

        SeckillDbStockExhaustedException thrown = assertThrows(SeckillDbStockExhaustedException.class,
                () -> seckillService.deductStock(request(1)));

        assertSame(failure, thrown);
        verify(seckillActivityCacheService).releaseBuyer(request(1));
        verify(seckillActivityCacheService, never()).compensateStock(any());
    }

    @Test
    void deductStock_noConnectionThenDbStockExhausted_releasesBuyerWithoutRestoringStock() {
        // Neither attempt wrote anything, and the DB says the stock is gone: release only.
        SeckillService service = serviceWithAttempts(2);
        stubUntilOrderCreation();
        when(orderService.createOrder(any()))
                .thenThrow(new CannotGetJdbcConnectionException("pool exhausted"))
                .thenThrow(new SeckillDbStockExhaustedException("db sold out"));

        assertThrows(SeckillDbStockExhaustedException.class,
                () -> service.deductStock(request(1)));

        verify(seckillActivityCacheService).releaseBuyer(request(1));
        verify(seckillActivityCacheService, never()).compensateStock(any());
    }

    @Test
    void deductStock_outcomeUnknownThenDbStockExhausted_leavesRedisForReconciliation() {
        // Attempt 1 may have committed and taken the last unit, which is exactly why attempt 2
        // saw no stock: the user may own an order, so they must not be released.
        SeckillService service = serviceWithAttempts(2);
        stubUntilOrderCreation();
        when(orderService.createOrder(any()))
                .thenThrow(new QueryTimeoutException("timeout"))
                .thenThrow(new SeckillDbStockExhaustedException("db sold out"));

        assertThrows(SeckillDbStockExhaustedException.class,
                () -> service.deductStock(request(1)));

        verify(seckillActivityCacheService, never()).releaseBuyer(any());
        verify(seckillActivityCacheService, never()).compensateStock(any());
    }

    @Test
    void deductStock_releaseBuyerFails_originalExceptionStillPropagates() {
        stubUntilOrderCreation();
        SeckillDbStockExhaustedException failure = new SeckillDbStockExhaustedException("db sold out");
        when(orderService.createOrder(any())).thenThrow(failure);
        RedisSystemException redisDown = new RedisSystemException("redis down", new RuntimeException());
        when(seckillActivityCacheService.releaseBuyer(any())).thenThrow(redisDown);

        SeckillDbStockExhaustedException thrown = assertThrows(SeckillDbStockExhaustedException.class,
                () -> seckillService.deductStock(request(1)));

        assertSame(failure, thrown);
        assertArrayEquals(new Throwable[]{redisDown}, thrown.getSuppressed());
    }

    // ------------------------------------------------------------ DB stock guard vs. breaker

    private SeckillService serviceWithBreaker(CircuitBreaker breaker) {
        return new SeckillService(
                seckillActivityCacheService,
                seckillActivityService,
                breaker,
                Retry.of("test", RetryConfig.custom().maxAttempts(1).build()),
                orderService,
                snowflakeGenerator
        );
    }

    private void stubDbStockGuardRejects() {
        when(seckillActivityCacheService.getActivity(ACTIVITY_ID))
                .thenReturn(CacheResult.hit(activeActivity()));
        when(seckillActivityCacheService.deductStock(any())).thenReturn(49L);
        when(snowflakeGenerator.nextId()).thenReturn(ORDER_ID);
        when(orderService.createOrder(any()))
                .thenThrow(new SeckillDbStockExhaustedException("db sold out"));
    }

    @Test
    void deductStock_dbStockExhausted_recordsBreakerSuccessNotError() {
        stubUntilOrderCreation();
        when(orderService.createOrder(any()))
                .thenThrow(new SeckillDbStockExhaustedException("db sold out"));

        assertThrows(SeckillDbStockExhaustedException.class,
                () -> seckillService.deductStock(request(1)));

        verify(orderDBCircuitBreaker).onSuccess(anyLong(), any());
        verify(orderDBCircuitBreaker, never()).onError(anyLong(), any(), any());
    }

    @Test
    void deductStock_dbStockExhaustedForAFullWindow_breakerStaysClosed() {
        // A whole sliding window of DB rejections must not open the breaker and block orders
        // that still have stock.
        CircuitBreaker realBreaker = CircuitBreaker.of("orderDB-test", CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(10)
                .minimumNumberOfCalls(10)
                .failureRateThreshold(50)
                .build());
        SeckillService service = serviceWithBreaker(realBreaker);
        stubDbStockGuardRejects();

        for (int i = 0; i < 10; i++) {
            assertThrows(SeckillDbStockExhaustedException.class,
                    () -> service.deductStock(request(1)));
        }

        assertEquals(CircuitBreaker.State.CLOSED, realBreaker.getState());
        assertEquals(0, realBreaker.getMetrics().getNumberOfFailedCalls());
    }

    @Test
    void deductStock_halfOpen_dbStockExhaustedProbesCloseTheBreaker() {
        // The DB answered every probe: it is healthy, so the breaker closes instead of staying
        // half-open (which would cap order creation at 3 concurrent DB calls).
        CircuitBreaker realBreaker = CircuitBreaker.of("orderDB-test", CircuitBreakerConfig.custom()
                .permittedNumberOfCallsInHalfOpenState(3)
                .build());
        realBreaker.transitionToOpenState();
        realBreaker.transitionToHalfOpenState();
        SeckillService service = serviceWithBreaker(realBreaker);
        stubDbStockGuardRejects();

        for (int i = 0; i < 3; i++) {
            assertThrows(SeckillDbStockExhaustedException.class,
                    () -> service.deductStock(request(1)));
        }

        assertEquals(CircuitBreaker.State.CLOSED, realBreaker.getState());
    }
}
