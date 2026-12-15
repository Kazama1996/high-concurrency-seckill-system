package com.kazama.redis_cache_demo.seckill.dto;

import java.util.List;

/**
 * An activity's DB stock state, read in ONE statement so both fields are from the same snapshot:
 * the order CTE decrements {@code remaining_stock} and inserts the order in one commit, so every
 * unit missing from {@code remainingStock} belongs to exactly one of {@code buyerIds}.
 */
public record StockSnapshot(int remainingStock, List<Long> buyerIds) {
}
