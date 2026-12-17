package com.kazama.redis_cache_demo.order.repository;

import com.kazama.redis_cache_demo.infra.outbox.enums.OutboxStatus;
import com.kazama.redis_cache_demo.order.entity.OrderCreatedOutbox;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

@Repository
public interface OrderCreatedOutboxRepository extends JpaRepository<OrderCreatedOutbox , Long> {

    // Recovers records stuck in SENDING (claimed, but the send callback never ran, e.g. the app
    // crashed). The "is it still stuck?" check and the update are ONE statement, like
    // claimPendingBatch: a separate SELECT of the ids followed by an UPDATE by id let two pollers
    // both recover the same row (retry_count counted twice), or update a row that had meanwhile
    // been recovered and re-claimed into a fresh SENDING (marked FAILED mid-send, sent twice).
    // Postgres re-checks the WHERE after waiting on a concurrent update of the same row, so each
    // stuck row is recovered by exactly one caller.
    @Transactional
    @Modifying(clearAutomatically = true)
    @Query(value = """
    UPDATE order_created_outbox
        SET retry_count = retry_count + 1,
            status = CASE WHEN retry_count + 1 >= :maxRetry THEN 'DEAD_LETTER' ELSE 'FAILED' END,
            updated_at = now()
        WHERE status = 'SENDING' AND updated_at < :cutoff
    """, nativeQuery = true)
    int recoverStuckSending(@Param("cutoff") Instant cutoff, @Param("maxRetry") int maxRetry);

    // Deliberately not @Modifying: @Modifying routes execution through executeUpdate(), which
    // discards any RETURNING result set. Leaving this as a plain query lets Spring Data call
    // getResultList() instead, which the Postgres driver executes as a query and maps
    // `RETURNING o.*` back onto OrderCreatedOutbox. FOR UPDATE SKIP LOCKED inside the CTE makes
    // concurrent callers (e.g. multiple Quartz instances) claim disjoint row sets, and folding
    // the SELECT + UPDATE into one statement removes the gap where two callers could both read
    // the same batch before either one marks it SENDING.
    @Transactional
    @Query(value = """
        WITH claimed AS (
            SELECT id FROM order_created_outbox
            WHERE status IN ('PENDING', 'FAILED')
            ORDER BY created_at ASC
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
        )
        UPDATE order_created_outbox o
        SET status = 'SENDING', updated_at = now()
        FROM claimed c
        WHERE o.id = c.id
        RETURNING o.*
        """, nativeQuery = true)
    List<OrderCreatedOutbox> claimPendingBatch(@Param("limit") int limit);


    @Modifying(clearAutomatically = true)
    @Query("UPDATE OrderCreatedOutbox o SET o.status = :status WHERE o.id IN :ids")
    void bulkUpdateStatus(@Param("ids") List<Long> ids, @Param("status") OutboxStatus status);


    @Modifying(clearAutomatically = true)
    @Query(value = """
    UPDATE order_created_outbox
        SET retry_count = retry_count+1,
            status = CASE WHEN retry_count +1 >= :maxRetry THEN 'DEAD_LETTER' ELSE 'FAILED' END
        WHERE id IN :ids AND status <> 'DEAD_LETTER'
    """,nativeQuery = true)
    void bulkMarkFailed(@Param("ids") List<Long> ids , @Param("maxRetry") int maxRetry);



}
