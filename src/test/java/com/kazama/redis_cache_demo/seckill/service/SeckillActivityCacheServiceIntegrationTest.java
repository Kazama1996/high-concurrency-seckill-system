package com.kazama.redis_cache_demo.seckill.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kazama.redis_cache_demo.AbstractRedisIntegrationTest;
import com.kazama.redis_cache_demo.seckill.dto.PendingBuyer;
import com.kazama.redis_cache_demo.seckill.dto.SeckillActivityDTO;
import com.kazama.redis_cache_demo.seckill.dto.SeckillRequest;
import com.kazama.redis_cache_demo.seckill.dto.StockSnapshot;
import com.kazama.redis_cache_demo.seckill.enums.Status;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.math.BigDecimal;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;

class SeckillActivityCacheServiceIntegrationTest extends AbstractRedisIntegrationTest {

    private static final String STOCK_KEY_PREFIX = "seckill:stock:";
    private static final String ORDERS_KEY_PREFIX = "seckill:orders:";
    private static final String PENDING_KEY_PREFIX = "seckill:pending:";

    private static final AtomicLong ACTIVITY_ID_SEQ = new AtomicLong(9_000_000);

    private static StringRedisTemplate redisTemplate;
    private static SeckillActivityCacheService cacheService;

    private Long activityId;

    @BeforeAll
    static void setUpRedisClient() {
        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration(redisHost(), redisPort());
        config.setPassword(REDIS_TEST_PASSWORD);

        LettuceConnectionFactory connectionFactory = new LettuceConnectionFactory(config);
        connectionFactory.afterPropertiesSet();

        redisTemplate = new StringRedisTemplate(connectionFactory);
        redisTemplate.afterPropertiesSet();

        // findAndRegisterModules: like Spring's mapper, so SeckillActivityDTO's ZonedDateTime round-trips
        cacheService = new SeckillActivityCacheService(redisTemplate, new ObjectMapper().findAndRegisterModules());
    }

    @BeforeEach
    void setUp() {
        activityId = ACTIVITY_ID_SEQ.getAndIncrement();
    }

    private String stockKey() {
        return STOCK_KEY_PREFIX + activityId;
    }

    private String ordersKey() {
        return ORDERS_KEY_PREFIX + activityId;
    }

    private String pendingKey() {
        return PENDING_KEY_PREFIX + activityId;
    }

    private SeckillRequest request(long userId, int quantity) {
        return new SeckillRequest(activityId, userId, quantity);
    }

    @Test
    void missingStockKey_returnsActivityNotFoundCode() {
        long result = cacheService.deductStock(request(1L, 1));

        assertThat(result).isEqualTo(-1L);
    }

    @Test
    void zeroStock_returnsStockExhaustedCode() {
        cacheService.reset(activityId, 0, 60);

        long result = cacheService.deductStock(request(1L, 1));

        assertThat(result).isEqualTo(-3L);
    }

    @Test
    void quantityExceedsStock_returnsStockExhaustedCode() {
        cacheService.reset(activityId, 5, 60);

        long result = cacheService.deductStock(request(1L, 10));

        assertThat(result).isEqualTo(-3L);
        assertThat(redisTemplate.opsForValue().get(stockKey())).isEqualTo("5");
    }

    @Test
    void orderingOfChecks_userAlreadyOrdered_butStockNowInsufficient_returnsStockExhaustedNotDuplicate() {
        cacheService.reset(activityId, 5, 60);
        assertThat(cacheService.deductStock(request(1L, 5))).isEqualTo(0L);

        // user 1 is already in the orders set, but the script must fail on the stock check first
        long result = cacheService.deductStock(request(1L, 1));

        assertThat(result).isEqualTo(-3L);
    }

    @Test
    void duplicateOrder_secondCallSameUser_returnsDuplicateCodeAndLeavesStateUnchanged() {
        cacheService.reset(activityId, 10, 60);

        assertThat(cacheService.deductStock(request(1L, 3))).isEqualTo(7L);

        long second = cacheService.deductStock(request(1L, 3));

        assertThat(second).isEqualTo(-2L);
        assertThat(redisTemplate.opsForValue().get(stockKey())).isEqualTo("7");
        assertThat(redisTemplate.opsForSet().members(ordersKey())).containsExactly("1");
    }

    @Test
    void sequentialCalls_decrementRemainderAcrossUsers() {
        cacheService.reset(activityId, 10, 60);

        assertThat(cacheService.deductStock(request(1L, 3))).isEqualTo(7L);
        assertThat(cacheService.deductStock(request(2L, 3))).isEqualTo(4L);
        assertThat(cacheService.deductStock(request(3L, 3))).isEqualTo(1L);
        assertThat(cacheService.deductStock(request(4L, 3))).isEqualTo(-3L);
    }

    @Test
    void exactZeroBoundary_stockEqualsQuantity_returnsZero() {
        cacheService.reset(activityId, 5, 60);

        long result = cacheService.deductStock(request(1L, 5));

        assertThat(result).isEqualTo(0L);
        assertThat(redisTemplate.opsForValue().get(stockKey())).isEqualTo("0");
    }

    // ------------------------------------------------------------ compensate_stock.lua

    @Test
    void compensate_restoresStockAndRemovesUser_soUserCanBuyAgain() {
        cacheService.reset(activityId, 10, 60);
        assertThat(cacheService.deductStock(request(1L, 2))).isEqualTo(8L);

        long result = cacheService.compensateStock(request(1L, 2));

        assertThat(result).isEqualTo(10L);
        assertThat(redisTemplate.opsForValue().get(stockKey())).isEqualTo("10");
        assertThat(redisTemplate.opsForSet().isMember(ordersKey(), "1")).isFalse();
        // Not rejected as a duplicate (-2) any more
        assertThat(cacheService.deductStock(request(1L, 2))).isEqualTo(8L);
    }

    @Test
    void compensate_calledTwice_restoresStockOnlyOnce() {
        cacheService.reset(activityId, 10, 60);
        cacheService.deductStock(request(1L, 2));

        cacheService.compensateStock(request(1L, 2));
        long second = cacheService.compensateStock(request(1L, 2));

        assertThat(second).isEqualTo(-2L);
        assertThat(redisTemplate.opsForValue().get(stockKey())).isEqualTo("10");
    }

    @Test
    void compensate_userNotInBuyerSet_doesNothing() {
        cacheService.reset(activityId, 10, 60);
        cacheService.deductStock(request(1L, 2));

        long result = cacheService.compensateStock(request(2L, 2));

        assertThat(result).isEqualTo(-2L);
        assertThat(redisTemplate.opsForValue().get(stockKey())).isEqualTo("8");
        assertThat(redisTemplate.opsForSet().isMember(ordersKey(), "1")).isTrue();
    }

    @Test
    void compensate_stockKeyGone_doesNotRecreateItWithoutTtl() {
        cacheService.reset(activityId, 10, 60);
        cacheService.deductStock(request(1L, 2));
        redisTemplate.delete(stockKey());

        long result = cacheService.compensateStock(request(1L, 2));

        assertThat(result).isEqualTo(-1L);
        assertThat(redisTemplate.hasKey(stockKey())).isFalse();
        assertThat(redisTemplate.opsForSet().isMember(ordersKey(), "1")).isFalse();
    }

    // ------------------------------------------------------------ release_buyer.lua

    @Test
    void releaseBuyer_removesUserAndPendingEntry_butKeepsStockDeducted() {
        cacheService.reset(activityId, 10, 60);
        cacheService.deductStock(request(1L, 2));

        long result = cacheService.releaseBuyer(request(1L, 2));

        assertThat(result).isEqualTo(1L);
        assertThat(redisTemplate.opsForValue().get(stockKey())).isEqualTo("8");
        assertThat(redisTemplate.opsForSet().isMember(ordersKey(), "1")).isFalse();
        assertThat(redisTemplate.opsForZSet().score(pendingKey(), "1:2")).isNull();
        // Not rejected as a duplicate (-2) any more
        assertThat(cacheService.deductStock(request(1L, 2))).isEqualTo(6L);
    }

    @Test
    void releaseBuyer_lastUnitPhantom_redisReachesZeroAndRejectsInRedis() {
        // Redis had one unit the DB did not: after release it stays consumed, so the next
        // request is rejected in Redis (-3) instead of reaching the DB.
        cacheService.reset(activityId, 1, 60);
        cacheService.deductStock(request(1L, 1));

        cacheService.releaseBuyer(request(1L, 1));

        assertThat(redisTemplate.opsForValue().get(stockKey())).isEqualTo("0");
        assertThat(cacheService.deductStock(request(2L, 1))).isEqualTo(-3L);
    }

    @Test
    void releaseBuyer_userNotInBuyerSet_returnsZeroAndLeavesOthers() {
        cacheService.reset(activityId, 10, 60);
        cacheService.deductStock(request(1L, 2));

        long result = cacheService.releaseBuyer(request(2L, 2));

        assertThat(result).isZero();
        assertThat(redisTemplate.opsForSet().isMember(ordersKey(), "1")).isTrue();
        assertThat(redisTemplate.opsForZSet().score(pendingKey(), "1:2")).isNotNull();
    }

    // ------------------------------------------------------------ pending (reconciliation)

    @Test
    void deduct_success_registersPendingEntryExpiringWithStockKey() {
        cacheService.reset(activityId, 10, 60);
        long before = System.currentTimeMillis();

        cacheService.deductStock(request(1L, 2));

        Double score = redisTemplate.opsForZSet().score(pendingKey(), "1:2");
        assertThat(score).isNotNull();
        assertThat(score.longValue()).isBetween(before, System.currentTimeMillis());
        assertThat(redisTemplate.getExpire(pendingKey())).isPositive().isLessThanOrEqualTo(60L);
    }

    @Test
    void deduct_soldOutOrDuplicate_doesNotRegisterPendingEntry() {
        cacheService.reset(activityId, 2, 60);
        cacheService.deductStock(request(1L, 2));

        cacheService.deductStock(request(1L, 1));   // duplicate
        cacheService.deductStock(request(2L, 1));   // sold out

        assertThat(redisTemplate.opsForZSet().range(pendingKey(), 0, -1)).containsExactly("1:2");
    }

    @Test
    void compensate_removesPendingEntry() {
        cacheService.reset(activityId, 10, 60);
        cacheService.deductStock(request(1L, 2));

        cacheService.compensateStock(request(1L, 2));

        assertThat(redisTemplate.opsForZSet().score(pendingKey(), "1:2")).isNull();
    }

    @Test
    void removePending_removesOnlyThatBuyer() {
        cacheService.reset(activityId, 10, 60);
        cacheService.deductStock(request(1L, 2));
        cacheService.deductStock(request(2L, 1));

        cacheService.removePending(activityId, 1L, 2);

        assertThat(redisTemplate.opsForZSet().range(pendingKey(), 0, -1)).containsExactly("2:1");
        // The buyer set is untouched: the user really bought
        assertThat(redisTemplate.opsForSet().isMember(ordersKey(), "1")).isTrue();
    }

    @Test
    void findPendingBuyersBefore_returnsOnlyOlderThanCutoff_oldestFirst_upToLimit() {
        redisTemplate.opsForZSet().add(pendingKey(), "1:2", 1000);
        redisTemplate.opsForZSet().add(pendingKey(), "2:1", 2000);
        redisTemplate.opsForZSet().add(pendingKey(), "3:1", 3000);
        redisTemplate.opsForZSet().add(pendingKey(), "4:1", 9000);   // newer than cutoff

        assertThat(cacheService.findPendingBuyersBefore(activityId, 5000, 10))
                .containsExactly(new PendingBuyer(1L, 2), new PendingBuyer(2L, 1), new PendingBuyer(3L, 1));
        assertThat(cacheService.findPendingBuyersBefore(activityId, 5000, 2))
                .containsExactly(new PendingBuyer(1L, 2), new PendingBuyer(2L, 1));
    }

    @Test
    void findPendingBuyersBefore_noPendingKey_returnsEmpty() {
        assertThat(cacheService.findPendingBuyersBefore(activityId, Long.MAX_VALUE, 10)).isEmpty();
    }

    @Test
    void reset_clearsPendingEntries() {
        cacheService.reset(activityId, 10, 60);
        cacheService.deductStock(request(1L, 2));

        cacheService.reset(activityId, 10, 60);

        assertThat(redisTemplate.hasKey(pendingKey())).isFalse();
    }

    // ------------------------------------------------------------ restore_stock.lua (warming / rewarming)

    private static StockSnapshot snapshot(int remainingStock, Long... buyerIds) {
        return new StockSnapshot(remainingStock, List.of(buyerIds));
    }

    @Test
    void restoreStockIfAbsent_noStockKey_writesStockWithTtl() {
        boolean written = cacheService.restoreStockIfAbsent(activityId, snapshot(100), 60);

        assertThat(written).isTrue();
        assertThat(redisTemplate.opsForValue().get(stockKey())).isEqualTo("100");
        assertThat(redisTemplate.getExpire(stockKey())).isPositive().isLessThanOrEqualTo(60L);
        assertThat(redisTemplate.hasKey(ordersKey())).isFalse();
    }

    @Test
    void restoreStockIfAbsent_overNullSentinel_writesStockAndBuyers() {
        // Rewarming wrote the not-found sentinel (e.g. this instance's Bloom filter did not know the
        // activity yet); requests keep rewriting it, so warming must not treat it as a live counter.
        cacheService.setNullStock(activityId);

        boolean written = cacheService.restoreStockIfAbsent(activityId, snapshot(40, 1L, 2L), 600);

        assertThat(written).isTrue();
        assertThat(redisTemplate.opsForValue().get(stockKey())).isEqualTo("40");
        assertThat(redisTemplate.getExpire(stockKey())).isGreaterThan(120L).isLessThanOrEqualTo(600L);
        assertThat(redisTemplate.opsForSet().members(ordersKey())).containsExactlyInAnyOrder("1", "2");
        assertThat(cacheService.deductStock(request(3L, 1))).isEqualTo(39L);
    }

    @Test
    void restoreStockIfAbsent_whileSelling_keepsLiveStockAndBuyers() {
        cacheService.restoreStockIfAbsent(activityId, snapshot(100), 60);
        for (long userId = 1; userId <= 60; userId++) {
            cacheService.deductStock(request(userId, 1));
        }

        // A late or repeated warming run, or a rewarm after only the activity JSON was evicted
        boolean written = cacheService.restoreStockIfAbsent(activityId, snapshot(100, 999L), 600);

        assertThat(written).isFalse();
        assertThat(redisTemplate.opsForValue().get(stockKey())).isEqualTo("40");
        assertThat(redisTemplate.getExpire(stockKey())).isLessThanOrEqualTo(60L);
        assertThat(redisTemplate.opsForSet().size(ordersKey())).isEqualTo(60L);
        assertThat(redisTemplate.opsForSet().isMember(ordersKey(), "999")).isFalse();
    }

    @Test
    void restoreStockIfAbsent_afterRedisLostItsData_restoresStockAndBuyers_soBuyersCannotBuyAgain() {
        // Sold 3 of 10 to users 1-3, then Redis lost everything: the DB snapshot says 7 left.
        boolean written = cacheService.restoreStockIfAbsent(activityId, snapshot(7, 1L, 2L, 3L), 60);

        assertThat(written).isTrue();
        assertThat(redisTemplate.opsForValue().get(stockKey())).isEqualTo("7");
        assertThat(redisTemplate.opsForSet().members(ordersKey())).containsExactlyInAnyOrder("1", "2", "3");
        assertThat(redisTemplate.getExpire(ordersKey())).isPositive().isLessThanOrEqualTo(60L);

        assertThat(cacheService.deductStock(request(2L, 1))).isEqualTo(-2L);   // already bought
        assertThat(cacheService.deductStock(request(4L, 1))).isEqualTo(6L);
    }

    @Test
    void restoreStockIfAbsent_buyerSetSurvivedWithoutStockKey_keepsExistingMembers() {
        // e.g. only the stock key was evicted: user 9 may be a buyer whose DB order is in flight
        redisTemplate.opsForSet().add(ordersKey(), "9");

        cacheService.restoreStockIfAbsent(activityId, snapshot(7, 1L), 60);

        assertThat(redisTemplate.opsForSet().members(ordersKey())).containsExactlyInAnyOrder("1", "9");
        assertThat(redisTemplate.getExpire(ordersKey())).isPositive().isLessThanOrEqualTo(60L);
    }

    @Test
    void restoreStockIfAbsent_moreBuyersThanLuaCanUnpackAtOnce_restoresAll() {
        Long[] buyers = LongStream.rangeClosed(1, 10_000).boxed().toArray(Long[]::new);

        cacheService.restoreStockIfAbsent(activityId, snapshot(0, buyers), 60);

        assertThat(redisTemplate.opsForSet().size(ordersKey())).isEqualTo(10_000L);
    }

    @Test
    void reset_stillOverwritesExistingStock() {
        cacheService.restoreStockIfAbsent(activityId, snapshot(100), 60);
        cacheService.deductStock(request(1L, 5));

        cacheService.reset(activityId, 100, 60);

        assertThat(redisTemplate.opsForValue().get(stockKey())).isEqualTo("100");
    }

    @Test
    void compensate_keepsStockKeyTtl() {
        cacheService.reset(activityId, 10, 60);
        cacheService.deductStock(request(1L, 2));

        cacheService.compensateStock(request(1L, 2));

        assertThat(redisTemplate.getExpire(stockKey())).isPositive();
    }

    // ------------------------------------------------------------ isWarm (warm-up sweep)

    private SeckillActivityDTO activity() {
        ZonedDateTime now = ZonedDateTime.now();
        return new SeckillActivityDTO(activityId, 1L, BigDecimal.valueOf(100), BigDecimal.valueOf(50),
                100, 100, 1, now.plusMinutes(5), now.plusHours(1), Status.PENDING);
    }

    @Test
    void isWarm_stockAndActivityPresent_true() {
        cacheService.restoreStockIfAbsent(activityId, snapshot(100), 60);
        cacheService.setActivity(activityId, activity(), 60);

        assertThat(cacheService.isWarm(activityId)).isTrue();
    }

    @Test
    void isWarm_onlyActivityPresent_false() {
        // The case deduct_stock.lua answers "activity expired": the sweep must restore the stock
        cacheService.setActivity(activityId, activity(), 60);

        assertThat(cacheService.isWarm(activityId)).isFalse();
    }

    @Test
    void isWarm_onlyStockPresent_false() {
        cacheService.restoreStockIfAbsent(activityId, snapshot(100), 60);

        assertThat(cacheService.isWarm(activityId)).isFalse();
    }

    @Test
    void isWarm_stockNullSentinel_false() {
        // deduct_stock.lua rejects every request while the stock key holds "NULL": the sweep must
        // not skip the activity as warm
        cacheService.setNullStock(activityId);
        cacheService.setActivity(activityId, activity(), 60);

        assertThat(cacheService.isWarm(activityId)).isFalse();
    }

    @Test
    void isWarm_activityNullSentinel_false() {
        cacheService.restoreStockIfAbsent(activityId, snapshot(100), 60);
        cacheService.setNullActivity(activityId);

        assertThat(cacheService.isWarm(activityId)).isFalse();
    }

    // ------------------------------------------------------------ NULL sentinels

    @Test
    void setNullStock_liveCounterPresent_keepsIt() {
        // An instance whose Bloom filter does not know the activity yet decided "not found", but
        // another instance's sweep wrote the real stock in the meantime
        cacheService.restoreStockIfAbsent(activityId, snapshot(100), 600);
        cacheService.deductStock(request(1L, 1));

        cacheService.setNullStock(activityId);

        assertThat(redisTemplate.opsForValue().get(stockKey())).isEqualTo("99");
        assertThat(redisTemplate.getExpire(stockKey())).isGreaterThan(120L);
        assertThat(cacheService.deductStock(request(2L, 1))).isEqualTo(98L);
    }

    @Test
    void setNullStock_absent_writesSentinelWithShortTtl() {
        cacheService.setNullStock(activityId);

        assertThat(cacheService.getStock(activityId).status())
                .isEqualTo(com.kazama.redis_cache_demo.infra.cache.Status.NULL_HIT);
        assertThat(redisTemplate.getExpire(stockKey())).isPositive().isLessThanOrEqualTo(120L);
    }

    @Test
    void setNullActivity_activityPresent_keepsIt() {
        cacheService.setActivity(activityId, activity(), 600);

        cacheService.setNullActivity(activityId);

        assertThat(cacheService.getActivity(activityId).status())
                .isEqualTo(com.kazama.redis_cache_demo.infra.cache.Status.HIT);
    }
}
