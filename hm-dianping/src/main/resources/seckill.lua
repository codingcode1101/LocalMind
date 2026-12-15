local stockKey, buyersKey, ownersKey, eventKey, dueKey = unpack(KEYS)
local userId, orderId, voucherId, now = unpack(ARGV)

local function allowed(key, expected)
    local kind = redis.call('TYPE', key).ok
    return kind == 'none' or kind == expected
end

if not allowed(stockKey, 'string') or not allowed(buyersKey, 'set')
    or not allowed(ownersKey, 'hash') or not allowed(dueKey, 'zset')
    or redis.call('EXISTS', eventKey) ~= 0 then
    return 3
end
if redis.call('SISMEMBER', buyersKey, userId) == 1 then
    return 2
end
local stock = redis.call('GET', stockKey)
if not stock then
    return 1
end
if not string.match(stock, '^%d+$') then
    return 3
end
if tonumber(stock) <= 0 then
    return 1
end
redis.call('DECR', stockKey)
redis.call('SADD', buyersKey, userId)
redis.call('HSET', ownersKey, userId, orderId)
redis.call('HSET', eventKey, 'userId', userId, 'voucherId', voucherId,
    'state', 'PROCESSING', 'publishState', 'PENDING', 'attempts', '0')
redis.call('ZADD', dueKey, now, orderId)
return 0
