package com.kazama.redis_cache_demo.infra.circuitbreaker.aspect;

import com.kazama.redis_cache_demo.infra.circuitbreaker.annotation.RedisCircuitBreaker;
import com.kazama.redis_cache_demo.infra.exception.RedisUnavailableException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.client.RedisException;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.data.redis.RedisConnectionFailureException;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@Tag("unit")
class RedisCircuitBreakerAspectTest {

    @Mock
    private CircuitBreaker circuitBreaker;

    private RedisCircuitBreakerAspect aspect;
    private TestTarget target;
    private TestTarget proxy;

    @BeforeEach
    void setUp() {
        aspect = new RedisCircuitBreakerAspect(circuitBreaker);

        target = new TestTarget();
        AspectJProxyFactory factory = new AspectJProxyFactory(target);
        factory.addAspect(aspect);
        proxy = factory.getProxy();
    }

    @Test
    void permitted_methodSucceeds_recordsSuccess() {
        when(circuitBreaker.tryAcquirePermission()).thenReturn(true);

        String result = proxy.execute();

        assertEquals("executed", result);
        verify(circuitBreaker).onSuccess(anyLong(), eq(TimeUnit.MILLISECONDS));
        verify(circuitBreaker, never()).onError(anyLong(), any(), any());
    }

    @Test
    void breakerOpen_throwsRedisUnavailableException_methodNeverInvoked() {
        when(circuitBreaker.tryAcquirePermission()).thenReturn(false);

        assertThrows(RedisUnavailableException.class, proxy::execute);
        assertFalse(target.invoked);
        verify(circuitBreaker, never()).onSuccess(anyLong(), any());
        verify(circuitBreaker, never()).onError(anyLong(), any(), any());
    }

    @Test
    void redissonFailure_isRecordedAsError() {
        when(circuitBreaker.tryAcquirePermission()).thenReturn(true);
        target.exceptionToThrow = new RedisException("redisson down");

        assertThrows(RedisException.class, proxy::execute);
        verify(circuitBreaker).onError(anyLong(), eq(TimeUnit.MILLISECONDS), eq(target.exceptionToThrow));
    }

    // Regression test: this call path goes through Spring Data Redis (Lettuce),
    // not Redisson, so the aspect must classify DataAccessException as a failure too.
    @Test
    void springDataRedisFailure_isRecordedAsError() {
        when(circuitBreaker.tryAcquirePermission()).thenReturn(true);
        target.exceptionToThrow = new RedisConnectionFailureException("lettuce connection refused");

        assertThrows(RedisConnectionFailureException.class, proxy::execute);
        verify(circuitBreaker).onError(anyLong(), eq(TimeUnit.MILLISECONDS), eq(target.exceptionToThrow));
    }

    // A business exception (sold out, duplicate order, ...) means Redis answered,
    // so the permit is settled as a success rather than left unsettled.
    @Test
    void businessException_isRecordedAsSuccess() {
        when(circuitBreaker.tryAcquirePermission()).thenReturn(true);
        target.exceptionToThrow = new IllegalStateException("business logic failure");

        assertThrows(IllegalStateException.class, proxy::execute);
        verify(circuitBreaker).onSuccess(anyLong(), eq(TimeUnit.MILLISECONDS));
        verify(circuitBreaker, never()).onError(anyLong(), any(), any());
        verify(circuitBreaker, never()).releasePermission();
    }

    @Test
    void error_releasesPermissionWithoutRecording() {
        when(circuitBreaker.tryAcquirePermission()).thenReturn(true);
        target.errorToThrow = new StackOverflowError("not about redis");

        assertThrows(StackOverflowError.class, proxy::execute);
        verify(circuitBreaker).releasePermission();
        verify(circuitBreaker, never()).onSuccess(anyLong(), any());
        verify(circuitBreaker, never()).onError(anyLong(), any(), any());
    }

    // Regression test against a real breaker: in HALF_OPEN, business exceptions used to
    // leave their permits unsettled. After permittedNumberOfCallsInHalfOpenState of them,
    // the breaker had no permits left and rejected every later call, forever.
    @Test
    void halfOpen_businessExceptionsDoNotExhaustPermits() {
        CircuitBreaker realBreaker = CircuitBreaker.of("redis-test", CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(10)
                .failureRateThreshold(50)
                .permittedNumberOfCallsInHalfOpenState(3)
                .build());
        realBreaker.transitionToOpenState();
        realBreaker.transitionToHalfOpenState();

        TestTarget realTarget = new TestTarget();
        AspectJProxyFactory factory = new AspectJProxyFactory(realTarget);
        factory.addAspect(new RedisCircuitBreakerAspect(realBreaker));
        TestTarget realProxy = factory.getProxy();

        realTarget.exceptionToThrow = new IllegalStateException("sold out");
        for (int i = 0; i < 3; i++) {
            assertThrows(IllegalStateException.class, realProxy::execute);
        }

        realTarget.exceptionToThrow = null;
        assertEquals("executed", realProxy.execute());
        assertEquals(CircuitBreaker.State.CLOSED, realBreaker.getState());
    }

    // Minimal test target — annotated so the aspect can intercept it
    static class TestTarget {
        boolean invoked = false;
        RuntimeException exceptionToThrow;
        Error errorToThrow;

        @RedisCircuitBreaker
        public String execute() {
            invoked = true;
            if (errorToThrow != null) {
                throw errorToThrow;
            }
            if (exceptionToThrow != null) {
                throw exceptionToThrow;
            }
            return "executed";
        }
    }
}
