package com.kazama.redis_cache_demo.seckill.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kazama.redis_cache_demo.infra.cache.CacheResult;
import com.kazama.redis_cache_demo.infra.cache.Status;
import com.kazama.redis_cache_demo.product.dto.ProductDTO;
import com.kazama.redis_cache_demo.seckill.dto.PendingBuyer;
import com.kazama.redis_cache_demo.seckill.dto.SeckillActivityDTO;
import com.kazama.redis_cache_demo.seckill.dto.SeckillRequest;
import com.kazama.redis_cache_demo.seckill.dto.StockSnapshot;
import com.kazama.redis_cache_demo.seckill.entity.SeckillActivity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.apache.bcel.util.ClassPath;
import org.redisson.api.RScript;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

@Service
@RequiredArgsConstructor
@Slf4j
public class SeckillActivityCacheService {

    private  final StringRedisTemplate redisTemplate;
    private  final ObjectMapper objectMapper;

    private static final String STOCK_KEY_PREFIX = "seckill:stock:";
    private static final String ACTIVITY_KEY_PREFIX = "seckill:activity:";
    private static final String ORDERS_KEY_PREFIX = "seckill:orders:";
    private static final String PENDING_KEY_PREFIX = "seckill:pending:";
    private static final String NULL_CACHE_VALUE =  "NULL";
    private static final long NULL_CACHE_TTL = 120;

    private static final RedisScript<Long> DEDUCT_STOCK_SCRIPT = RedisScript.of(
            new ClassPathResource("lua/seckill/deduct_stock.lua"),
            Long.class
    );

    private static final RedisScript<Long> COMPENSATE_STOCK_SCRIPT = RedisScript.of(
            new ClassPathResource("lua/seckill/compensate_stock.lua"),
            Long.class
    );

    private static final RedisScript<Long> RESTORE_STOCK_SCRIPT = RedisScript.of(
            new ClassPathResource("lua/seckill/restore_stock.lua"),
            Long.class
    );

    private static final RedisScript<Long> RELEASE_BUYER_SCRIPT = RedisScript.of(
            new ClassPathResource("lua/seckill/release_buyer.lua"),
            Long.class
    );

    private String buildStockKey(Long activityId){
        return STOCK_KEY_PREFIX+activityId;
    }
    private String buildOrderKey(Long activityId){
        return ORDERS_KEY_PREFIX+activityId;
    }
    private String buildPendingKey(Long activityId){
        return PENDING_KEY_PREFIX+activityId;
    }

    /** Pending member format, shared with deduct_stock.lua / compensate_stock.lua: "userId:quantity". */
    private static String buildPendingMember(Long userId, Integer quantity){
        return userId + ":" + quantity;
    }
    private String buildActivityKey(Long activityId){
        return ACTIVITY_KEY_PREFIX+activityId;
    }


    public void setActivity(Long activityId , SeckillActivityDTO activity, long ttl){
        String key = buildActivityKey(activityId);
        try{
            String json = objectMapper.writeValueAsString(activity);
            redisTemplate.opsForValue().set(key,json , Duration.ofSeconds(ttl));
        }catch (JsonProcessingException e){
            log.error("Serialize failed:{}" , key, e);
        }
    }

    /**
     * Writes the stock and the buyer set from a DB {@link StockSnapshot}, only if the stock key
     * does not exist yet (NX semantics, see restore_stock.lua).
     * <p>
     * Used by cache warming and by the rewarming path. Once the activity is selling, the stock
     * key holds the live counter: a late or repeated warming run, or a rewarm triggered because
     * only the activity JSON was evicted, must not overwrite it. When Redis lost its data
     * mid-sale, the snapshot restores what was sold: {@code remaining_stock} as the stock, and the
     * users with an order as buyers, so they cannot buy again. The TTL is set in the same script,
     * so the keys are never left without an expiry. Use {@link #reset} to overwrite on purpose.
     *
     * @return true if written, false if a stock key already existed
     */
    public boolean restoreStockIfAbsent(Long activityId, StockSnapshot snapshot, long ttl){
        List<String> args = new ArrayList<>(snapshot.buyerIds().size() + 2);
        args.add(String.valueOf(snapshot.remainingStock()));
        args.add(String.valueOf(ttl));
        snapshot.buyerIds().forEach(userId -> args.add(String.valueOf(userId)));

        Long result = redisTemplate.execute(RESTORE_STOCK_SCRIPT,
                Arrays.asList(buildStockKey(activityId), buildOrderKey(activityId)),
                args.toArray());

        boolean written = Long.valueOf(1L).equals(result);
        if(written){
            log.info("Restored stock for activityId: {}, stock: {}, buyers: {}",
                    activityId, snapshot.remainingStock(), snapshot.buyerIds().size());
        }else{
            log.info("Stock key for activityId {} already exists, keep the live value", activityId);
        }
        return written;
    }

    /**
     * True if both the stock counter and the activity JSON are in Redis, so the warm-up sweep can
     * skip the activity without reading the DB snapshot. A NULL sentinel in either key does not
     * count as warm: deduct_stock.lua rejects every request while the stock key holds one.
     */
    public boolean isWarm(Long activityId){
        return getStock(activityId).status() == Status.HIT
                && getActivity(activityId).status() == Status.HIT;
    }

    public CacheResult<SeckillActivityDTO> getActivity(Long activityId){
        String key = buildActivityKey(activityId);
        String json = redisTemplate.opsForValue().get(key);


        if(json==null){
            log.debug("cache is miss :{}" , key);
            return CacheResult.miss();
        }

        if(NULL_CACHE_VALUE.equals(json)){
            log.debug("cache hits NULL value {}" , key);
            return CacheResult.nullHit();
        }

        try{
            SeckillActivityDTO dto = objectMapper.readValue(json,SeckillActivityDTO.class);
            log.debug("cache hit: {}" , key);
            return CacheResult.hit(dto);
        }catch (JsonProcessingException e){
            log.error("Deserialize failed : {}" , key , e);
            redisTemplate.delete(key);
            return CacheResult.miss();
        }
    }

    public CacheResult<Long> getStock(Long activityId){
        String key = buildStockKey(activityId);
        String json = redisTemplate.opsForValue().get(key);


        if(json==null){
            log.debug("cache is miss :{}" , key);
            return CacheResult.miss();
        }

        if(NULL_CACHE_VALUE.equals(json)){
            log.debug("cache hits NULL value {}" , key);
            return CacheResult.nullHit();
        }
        Long stock = Long.parseLong(json);
        log.debug("cache hit: {}" , key);
        return CacheResult.hit(stock);

    }


    // The NULL sentinels are written only if the key is absent (NX). The caller decided "not
    // found" from a Bloom filter or DB read that may be stale by now, e.g. another instance's
    // warm-up sweep wrote the real value in between: a plain SET would replace the live stock
    // counter with "NULL", and every request would be rejected until the sentinel expired.

    public void setNullActivity(Long activityId){
        setNullIfAbsent(buildActivityKey(activityId));
    }

    public void setNullStock(Long activityId){
        setNullIfAbsent(buildStockKey(activityId));
    }

    private void setNullIfAbsent(String key){
        boolean written = Boolean.TRUE.equals(redisTemplate.opsForValue()
                .setIfAbsent(key, NULL_CACHE_VALUE, Duration.ofSeconds(NULL_CACHE_TTL)));
        log.debug("WRITE NULL VALUE: {} , TTL:{}, written: {}" , key , NULL_CACHE_TTL, written);
    }

    public void deleteActivity(Long activityId) {
        redisTemplate.delete(buildActivityKey(activityId));
    }

    public void deleteStock(Long activityId) {
        redisTemplate.delete(buildStockKey(activityId));
    }



    public long deductStock(SeckillRequest request){
        String stockKey = buildStockKey(request.activityId());
        String ordersKey = buildOrderKey(request.activityId());
        String pendingKey = buildPendingKey(request.activityId());

        Long result = redisTemplate.execute(DEDUCT_STOCK_SCRIPT,
                Arrays.asList(stockKey, ordersKey, pendingKey),
                String.valueOf(request.userId()) ,
                String.valueOf(request.quantity()),
                String.valueOf(System.currentTimeMillis()));


        if(result ==null){
            log.warn("Redis execute returned null for activityId: {}", request.activityId());
            return -1L;
        }

        log.debug("Deduct stock for activityId: {}, result: {}", request.activityId(), result);


        return result;
    }

    /**
     * Undoes a {@link #deductStock} for a request whose order is known NOT to have been written.
     * Idempotent: the unit is given back only if the user was still in the buyer set.
     *
     * @return stock after compensation (>= 1); -1 if the stock key is gone (user removed, stock
     *         not recreated); -2 if the user was not in the buyer set (nothing done)
     */
    public long compensateStock(SeckillRequest request){
        String stockKey = buildStockKey(request.activityId());
        String ordersKey = buildOrderKey(request.activityId());
        String pendingKey = buildPendingKey(request.activityId());

        Long result = redisTemplate.execute(COMPENSATE_STOCK_SCRIPT,
                Arrays.asList(stockKey, ordersKey, pendingKey),
                String.valueOf(request.userId()),
                String.valueOf(request.quantity()));

        if(result == null){
            log.warn("Redis execute returned null when compensating activityId: {}, userId: {}",
                    request.activityId(), request.userId());
            return -2L;
        }

        log.debug("Compensate stock for activityId: {}, userId: {}, result: {}",
                request.activityId(), request.userId(), result);
        return result;
    }

    /**
     * Settles a request whose order the DB stock guard rejected: removes the user from the buyer
     * set and the pending set, but does NOT give the unit back to the Redis stock (see
     * release_buyer.lua for why).
     *
     * @return 1 if the user was removed from the buyer set; 0 if they were not in it
     */
    public long releaseBuyer(SeckillRequest request){
        Long result = redisTemplate.execute(RELEASE_BUYER_SCRIPT,
                Arrays.asList(buildOrderKey(request.activityId()), buildPendingKey(request.activityId())),
                String.valueOf(request.userId()),
                String.valueOf(request.quantity()));

        if(result == null){
            log.warn("Redis execute returned null when releasing buyer activityId: {}, userId: {}",
                    request.activityId(), request.userId());
            return 0L;
        }
        return result;
    }

    /**
     * Marks the request's DB order as confirmed: it no longer needs reconciliation.
     */
    public void removePending(Long activityId, Long userId, Integer quantity){
        redisTemplate.opsForZSet().remove(buildPendingKey(activityId), buildPendingMember(userId, quantity));
    }

    /**
     * Buyers registered by deduct_stock.lua before {@code cutoffMillis} whose DB order is still
     * unconfirmed, oldest first, at most {@code limit}.
     */
    public List<PendingBuyer> findPendingBuyersBefore(Long activityId, long cutoffMillis, int limit){
        Set<String> members = redisTemplate.opsForZSet()
                .rangeByScore(buildPendingKey(activityId), Double.NEGATIVE_INFINITY, cutoffMillis, 0, limit);
        if(members == null || members.isEmpty()){
            return List.of();
        }
        return members.stream().map(PendingBuyer::parse).toList();
    }

    public void reset(Long activityId , long totalStock , long ttl){
        String stockKey = buildStockKey(activityId);
        redisTemplate.opsForValue().set(stockKey, String.valueOf(totalStock), Duration.ofSeconds(ttl));

        String ordersKey = buildOrderKey(activityId);
        redisTemplate.delete(ordersKey);
        redisTemplate.delete(buildPendingKey(activityId));

        log.info("Reset activity {} stock to {}", activityId, totalStock);



    }


}
