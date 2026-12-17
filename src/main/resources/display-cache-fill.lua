-- The deadline belongs to the data read, not to this cache write.
if redis.call('GET', KEYS[2]) ~= ARGV[1] then
    return 0
end
local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local ttl = tonumber(ARGV[2]) - now
if ttl <= 0 then
    redis.call('DEL', KEYS[2])
    return 0
end
if ARGV[3] == '' then
    -- Existing but hidden. Remove a previous value without creating a negative entry.
    redis.call('DEL', KEYS[1])
else
    redis.call('SET', KEYS[1], ARGV[3], 'PX', ttl)
end
redis.call('DEL', KEYS[2])
return 1
