-- KEYS[1] = seckill:stock:{activityId}
-- KEYS[2] = seckill:orders:{activityId}    buyer set (idempotency)
-- KEYS[3] = seckill:pending:{activityId}   buyers whose DB order is not confirmed yet
-- ARGV[1] = userId
-- ARGV[2] = quantity
-- ARGV[3] = now (epoch millis), score of the pending entry
--
-- Returns: -1 stock key missing / -2 duplicate order / -3 stock exhausted / N remaining stock

local stock = tonumber(redis.call('GET',KEYS[1]))

if stock == nil then
    return -1
end

local quantity = tonumber(ARGV[2])

if stock <  quantity then
    return -3
end

local successOrder = redis.call('SADD' , KEYS[2] , ARGV[1])

if successOrder ~=1 then
    return -2
end

local remaining = redis.call('DECRBY', KEYS[1] , quantity)

-- Registered in the same atomic script as the deduction, so a deducted unit is always
-- tracked, even if the app crashes or loses the reply right after this script runs.
-- Member is "userId:quantity": the reconciliation job needs the quantity to give back.
redis.call('ZADD', KEYS[3], ARGV[3], ARGV[1] .. ':' .. ARGV[2])

-- Expire together with the stock key, so the pending set never outlives the activity.
local ttl = redis.call('PTTL', KEYS[1])
if ttl > 0 then
    redis.call('PEXPIRE', KEYS[3], ttl)
end

return tonumber(remaining)
