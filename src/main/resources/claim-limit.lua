local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local window = tonumber(ARGV[1])
local rejected = 0
for i, key in ipairs(KEYS) do
    local limit = tonumber(ARGV[i + 2])
    if limit > 0 then
        redis.call('ZREMRANGEBYSCORE', key, '-inf', now - window)
        if redis.call('ZCARD', key) >= limit and rejected == 0 then
            rejected = i
        end
    end
end
if rejected ~= 0 then
    return rejected
end
for i, key in ipairs(KEYS) do
    if tonumber(ARGV[i + 2]) > 0 then
        redis.call('ZADD', key, now, ARGV[2])
        redis.call('PEXPIRE', key, window)
    end
end
return 0
