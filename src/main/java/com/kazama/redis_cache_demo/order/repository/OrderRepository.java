package com.kazama.redis_cache_demo.order.repository;

import com.kazama.redis_cache_demo.order.entity.Orders;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

@Repository
public interface OrderRepository extends JpaRepository<Orders,Long> {



    @Query("SELECT COUNT(o.id) FROM Orders o WHERE o.seckillActivityId = :activityId")
    public Integer findCountByActivityId(@Param("activityId") Long activityId);


    void deleteBySeckillActivityId(Long activityId);

    /** Of {@code userIds}, those who have an order for this activity. */
    @Query("SELECT o.userId FROM Orders o WHERE o.seckillActivityId = :activityId AND o.userId IN :userIds")
    List<Long> findUserIdsWithOrder(@Param("activityId") Long activityId,
                                    @Param("userIds") Collection<Long> userIds);
}
