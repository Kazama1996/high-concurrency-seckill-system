-- Write an activity's stock and buyer set from the DB, only if the stock key does not exist.
-- Used by cache warming and by the rewarming path, including after Redis lost its data mid-sale.
--
-- KEYS[1] = seckill:stock:{activityId}
-- KEYS[2] = seckill:orders:{activityId}
-- ARGV[1] = stock (seckill_activities.remaining_stock)
-- ARGV[2] = ttl in seconds
-- ARGV[3..] = userIds that already have an order (orders.user_id), read in the same DB snapshot
--
-- Returns:
--   1 stock and buyers written
--   0 stock key already holds a live counter: nothing written
--
-- An existing stock key is the live counter (it already reflects every Redis deduction, including
-- ones whose DB order is still in flight), so it and its buyer set are never touched.

-- "NULL" is the not-found sentinel rewarming writes when the Bloom filter or the DB says the activity
-- does not exist (120s TTL). It is not a live counter: overwrite it, or an activity wrongly
-- rejected once (e.g. created on another instance) could not be warmed while requests keep
-- rewriting the sentinel.
local current = redis.call('GET', KEYS[1])
if current and current ~= 'NULL' then
    return 0
end

redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[2])

-- Without the buyers, a user who already bought would pass deduct_stock.lua again, take a unit,
-- and then hit uq_orders_user_activity in the DB: that unit is never given back (undersold).
-- Added to any existing members rather than replacing them: a member without a DB order yet may
-- be a buyer whose order is still in flight.
-- Batched: unpack() of too many arguments overflows the Lua C stack (about 8000).
local batch = 1000
for i = 3, #ARGV, batch do
    redis.call('SADD', KEYS[2], unpack(ARGV, i, math.min(i + batch - 1, #ARGV)))
end

if redis.call('EXISTS', KEYS[2]) == 1 then
    redis.call('EXPIRE', KEYS[2], ARGV[2])
end

return 1
