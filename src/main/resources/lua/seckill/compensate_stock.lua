-- Give back a unit taken by deduct_stock.lua when the order is known NOT to have been written.
-- KEYS[1] = seckill:stock:{activityId}
-- KEYS[2] = seckill:orders:{activityId}
-- KEYS[3] = seckill:pending:{activityId}
-- ARGV[1] = userId
-- ARGV[2] = quantity
--
-- Returns:
--   N  (>= 1) stock after compensation
--   -1 user removed from the buyer set, but the stock key is gone (activity expired): stock not recreated
--   -2 user not in the buyer set: nothing to compensate (already compensated, or never deducted)
--
-- SREM gates the INCRBY, so running the compensation more than once gives the unit back only once.

-- The entry is settled either way: no longer waiting for a DB order.
redis.call('ZREM', KEYS[3], ARGV[1] .. ':' .. ARGV[2])

local removed = redis.call('SREM', KEYS[2], ARGV[1])

if removed ~= 1 then
    return -2
end

-- INCRBY on a missing key would create it with no TTL, so never recreate an expired stock key.
if redis.call('EXISTS', KEYS[1]) ~= 1 then
    return -1
end

return redis.call('INCRBY', KEYS[1], tonumber(ARGV[2]))
