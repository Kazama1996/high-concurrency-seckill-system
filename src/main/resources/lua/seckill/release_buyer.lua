-- Settle a request whose order the DB rejected for lack of stock (the stock-guard CTE matched no
-- row, so nothing was written), WITHOUT giving the unit back to the Redis stock.
-- Reaching the DB guard means Redis held more units than the DB: the unit this request took was
-- one Redis should never have had. Giving it back would keep Redis above zero forever after a
-- sell-out, sending every later request to the hot DB row. Dropping it lets Redis converge.
--
-- KEYS[1] = seckill:orders:{activityId}
-- KEYS[2] = seckill:pending:{activityId}
-- ARGV[1] = userId
-- ARGV[2] = quantity
--
-- Returns:
--   1 user removed from the buyer set
--   0 user was not in the buyer set (already released or compensated)

-- Leaving the pending entry would let reconciliation find no DB order and give the unit back.
redis.call('ZREM', KEYS[2], ARGV[1] .. ':' .. ARGV[2])

-- The user got no order: let them try again.
return redis.call('SREM', KEYS[1], ARGV[1])
