package com.kazama.redis_cache_demo.seckill.repository;

import com.kazama.redis_cache_demo.seckill.dto.StockSnapshot;
import com.kazama.redis_cache_demo.seckill.entity.SeckillActivity;
import io.lettuce.core.dynamic.annotation.Param;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.time.ZonedDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Repository
public interface SeckillActivityRepository extends JpaRepository<SeckillActivity , Long> , SeckillRepositoryCustom{


    @Query("SELECT p.id FROM Product p")
    List<Long> findAllIds();

    /** Ids of activities on sale at {@code now} (started, not ended, not cancelled). */
    @Query("""
      SELECT s.id FROM SeckillActivity s
      WHERE s.status <> 'CANCELLED'
      AND s.startTime <= :now
      AND s.endTime > :now
    """)
    List<Long> findIdsOnSaleAt(@org.springframework.data.repository.query.Param("now") ZonedDateTime now);

    /**
     * Ids of activities to warm at {@code now}: not cancelled, not ended, and starting no later
     * than {@code warmupHorizon} (now + the warm-up lead time). Includes activities already on
     * sale, so a warm-up missed before the start (restart, Redis lost its data) is caught up.
     */
    @Query("""
      SELECT s.id FROM SeckillActivity s
      WHERE s.status <> 'CANCELLED'
      AND s.startTime <= :warmupHorizon
      AND s.endTime > :now
    """)
    List<Long> findIdsToWarmUpAt(@org.springframework.data.repository.query.Param("now") ZonedDateTime now,
                                 @org.springframework.data.repository.query.Param("warmupHorizon") ZonedDateTime warmupHorizon);

    /** One row per order of the activity (userId null if none); see {@link #findStockSnapshot}. */
    interface StockRow {
        Integer getRemainingStock();
        Long getUserId();
    }

    @Query(value = """
      SELECT a.remaining_stock AS "remainingStock", o.user_id AS "userId"
      FROM seckill_activities a
      LEFT JOIN orders o ON o.seckill_activity_id = a.id
      WHERE a.id = :activityId
    """, nativeQuery = true)
    List<StockRow> findStockRows(@org.springframework.data.repository.query.Param("activityId") Long activityId);

    /**
     * The activity's {@code remaining_stock} and the users who have an order, read in ONE
     * statement so both come from the same snapshot. Two separate queries could straddle an order
     * commit: stock read before it and buyers after (harmless, one unit too many in Redis, which
     * the DB guard rejects), or the reverse, which leaves a buyer out of the Redis buyer set.
     *
     * @return empty if the activity does not exist
     */
    default Optional<StockSnapshot> findStockSnapshot(Long activityId) {
        List<StockRow> rows = findStockRows(activityId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        List<Long> buyerIds = rows.stream().map(StockRow::getUserId).filter(Objects::nonNull).toList();
        return Optional.of(new StockSnapshot(rows.get(0).getRemainingStock(), buyerIds));
    }

    @Query("""
      SELECT s FROM SeckillActivity s
      WHERE s.productId IN (:productIds)
      AND s.status NOT IN ('CANCELLED', 'ENDED')
      AND s.startTime <= :maxEndTime
      AND s.endTime >= :minStartTime
    """)
    List<SeckillActivity> findOverlappingActivities(
            @Param("productIds") List<Long> productIds ,
            @Param("minStartTime") ZonedDateTime minStartTime ,
            @Param("maxEndTime") ZonedDateTime maxEndTime);
}
