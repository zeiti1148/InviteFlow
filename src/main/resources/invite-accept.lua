local types = { 'string', 'string', 'string', 'hash', 'hash', 'zset', 'string' }
for i, k in ipairs(KEYS) do
    local t = redis.call('TYPE', k).ok
    if t ~= 'none' and t ~= types[i] then
        return { 'RETRY' }
    end
end
-- All writes, including recovery evidence, are atomic. Pending evidence has no TTL.
if redis.call('GET', KEYS[1]) ~= ARGV[5] then
    return { 'RETRY' }
end
local old = redis.call('HGET', KEYS[4], ARGV[1])
if old then
    return { 'EXISTS', old }
end
local meta = cjson.decode(ARGV[5])
local now = redis.call('TIME')
local ms = tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000)
if meta.status ~= 'PUBLISHED' or ms < tonumber(meta.opens) or ms >= tonumber(meta.closes) then
    return { 'CLOSED' }
end
local raw = redis.call('GET', KEYS[2])
if not raw or not string.match(raw, '^%d+$') then
    return { 'RETRY' }
end
local revision = redis.call('GET', KEYS[7])
if revision and not string.match(revision, '^%d+$') then
    return { 'RETRY' }
end
local stock = tonumber(raw)
if not stock or stock ~= math.floor(stock) or stock < 0 then
    return { 'RETRY' }
end
if redis.call('EXISTS', KEYS[3]) == 1 then
    return { 'OCCUPIED' }
end
if stock == 0 then
    return { 'SOLD_OUT' }
end
redis.call('HSET', KEYS[5], ARGV[2], ARGV[4])
redis.call('ZADD', KEYS[6], ms, ARGV[2])
redis.call('HSET', KEYS[4], ARGV[1], ARGV[2])
redis.call('DECR', KEYS[2])
redis.call('SET', KEYS[3], ARGV[3])
redis.call('INCR', KEYS[7])
return { 'OK', ARGV[2] }
