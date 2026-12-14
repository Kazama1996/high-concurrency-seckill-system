package com.kazama.redis_cache_demo.seckill.exception;

/**
 * The DB-side stock guard rejected the order: {@code remaining_stock} was below the requested
 * quantity even though Redis let the request through. Thrown inside the order transaction,
 * before COMMIT, so the transaction rolls back and nothing is written.
 */
public class SeckillDbStockExhaustedException extends RuntimeException {
    public SeckillDbStockExhaustedException(String message) {
        super(message);
    }
}
