package com.kazama.redis_cache_demo.seckill.exception;

/**
 * The DB-side stock guard rejected the order: {@code remaining_stock} was below the requested
 * quantity even though Redis let the request through. Thrown when the stock-guard CTE in
 * {@code OrderService.createOrder} returns no row, so nothing was written.
 */
public class SeckillDbStockExhaustedException extends RuntimeException {
    public SeckillDbStockExhaustedException(String message) {
        super(message);
    }
}
