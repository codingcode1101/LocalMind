local eventKey, dueKey, stockKey, buyersKey, ownersKey = unpack(KEYS)
local orderId, userId, voucherId, outcome, ttl = unpack(ARGV)
local event = redis.call('HMGET', eventKey, 'userId', 'voucherId', 'state')
if not event[3] then
    redis.call('ZREM', dueKey, orderId)
    return 0
end
if event[1] ~= userId or event[2] ~= voucherId then
    return -1
end
if event[3] == outcome then
    return 2
end
if event[3] ~= 'PROCESSING' then
    return -1
end

if outcome == 'FAILED' then
    local stock = redis.call('GET', stockKey)
    if redis.call('HGET', ownersKey, userId) ~= orderId
        or redis.call('SISMEMBER', buyersKey, userId) ~= 1
        or not stock or not string.match(stock, '^%d+$') then
        return -1
    end
    redis.call('INCR', stockKey)
    redis.call('SREM', buyersKey, userId)
end
if redis.call('HGET', ownersKey, userId) == orderId then
    redis.call('HDEL', ownersKey, userId)
end
redis.call('HSET', eventKey, 'state', outcome)
redis.call('HDEL', eventKey, 'lease')
redis.call('EXPIRE', eventKey, ttl)
redis.call('ZREM', dueKey, orderId)
return 1
