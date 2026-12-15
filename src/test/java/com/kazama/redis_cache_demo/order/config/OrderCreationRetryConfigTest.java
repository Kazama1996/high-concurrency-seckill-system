package com.kazama.redis_cache_demo.order.config;

import com.kazama.redis_cache_demo.seckill.exception.SeckillDbStockExhaustedException;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Checks the real {@code resilience4j.retry.instances.orderCreation} settings from
 * application.yml: which order-creation failures are retried. Loads only the config and the
 * Resilience4j retry auto-configuration, no containers.
 */
@Tag("unit")
class OrderCreationRetryConfigTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(RetryAutoConfiguration.class))
            .withUserConfiguration(RetryConfig.class);

    private void assertRetried(Throwable failure, boolean expected) {
        contextRunner.run(context -> {
            Retry retry = context.getBean("orderCreationRetry", Retry.class);
            Predicate<Throwable> retryOn = retry.getRetryConfig().getExceptionPredicate();
            assertThat(retryOn.test(failure)).isEqualTo(expected);
        });
    }

    @Test
    void dbStockExhausted_isNotRetried() {
        // DB stock only goes down: the same order would just be rejected again.
        assertRetried(new SeckillDbStockExhaustedException("db sold out"), false);
    }

    @Test
    void uniqueConstraintViolation_isNotRetried() {
        assertRetried(new DataIntegrityViolationException("uq_orders_user_activity"), false);
    }

    @Test
    void transientFailures_areRetried() {
        assertRetried(new CannotGetJdbcConnectionException("pool exhausted"), true);
        assertRetried(new QueryTimeoutException("timeout"), true);
    }
}
