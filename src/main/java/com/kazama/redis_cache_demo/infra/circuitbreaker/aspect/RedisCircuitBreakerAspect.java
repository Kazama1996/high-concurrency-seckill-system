package com.kazama.redis_cache_demo.infra.circuitbreaker.aspect;

import com.kazama.redis_cache_demo.infra.circuitbreaker.annotation.RedisCircuitBreaker;
import com.kazama.redis_cache_demo.infra.exception.RedisUnavailableException;
import com.kazama.redis_cache_demo.infra.exception.ServiceUnavailableException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.redisson.client.RedisException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Aspect
@Component
@Slf4j
@RequiredArgsConstructor
@Order(1)
public class RedisCircuitBreakerAspect {



    @Qualifier("redisCircuitBreaker")
    private final CircuitBreaker redisCircuitBreaker;



    @Around("@annotation(circuitBreaker)")
    public Object around(ProceedingJoinPoint joinPoint , RedisCircuitBreaker circuitBreaker) throws Throwable {


        if(!redisCircuitBreaker.tryAcquirePermission()){
            log.warn("Redis Circuit breaker OPEN, redis is unavailable");
            throw new RedisUnavailableException("Redis circuit breaker is open");
        }

        long start = System.currentTimeMillis();

        try{
            Object result = joinPoint.proceed();
            long duration = System.currentTimeMillis() - start;
            redisCircuitBreaker.onSuccess(duration, TimeUnit.MILLISECONDS);
            return result;
        }catch(Throwable e){
            long duration = System.currentTimeMillis() - start;

            // Every acquired permission must be settled exactly once. In HALF_OPEN only
            // permittedNumberOfCallsInHalfOpenState permits exist; one that is never
            // settled stays taken, and once all are taken the breaker rejects every call
            // and never leaves HALF_OPEN.
            if (e instanceof RedisException || e instanceof TimeoutException || e instanceof DataAccessException) {
                redisCircuitBreaker.onError(duration, TimeUnit.MILLISECONDS, e);
            } else if (e instanceof Exception) {
                // Business outcomes (sold out, duplicate order, rate limited, ...) are only
                // reached after Redis has answered, so Redis did its job: record a success.
                // Releasing the permit instead would never let the breaker close during a
                // sold-out flood, since those calls would produce no result at all.
                redisCircuitBreaker.onSuccess(duration, TimeUnit.MILLISECONDS);
            } else {
                // An Error says nothing about Redis's health: hand the permit back unrecorded.
                redisCircuitBreaker.releasePermission();
            }
            throw e;
        }



    }
}
