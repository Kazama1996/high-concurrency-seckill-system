package com.kazama.redis_cache_demo.seckill.dto;

/**
 * A buyer whose Redis deduction is not yet confirmed by a DB order, parsed from a
 * {@code seckill:pending:{activityId}} member ("userId:quantity").
 */
public record PendingBuyer(Long userId, Integer quantity) {

    public static PendingBuyer parse(String member) {
        int sep = member.indexOf(':');
        return new PendingBuyer(
                Long.parseLong(member.substring(0, sep)),
                Integer.parseInt(member.substring(sep + 1)));
    }
}
