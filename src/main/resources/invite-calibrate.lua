-- Only the current locked batch and app/user are touched. Never increments.
local stockType = redis.call('TYPE', KEYS[1]).ok
local slotType = redis.call('TYPE', KEYS[2]).ok
if (stockType ~= 'none' and stockType ~= 'string') or (slotType ~= 'none' and slotType ~= 'string') then
    return 0
end
-- Compare the observed post-script state. A late cleanup cannot erase a newer token.
if (redis.call('GET', KEYS[1]) or '') ~= ARGV[3] or (redis.call('GET', KEYS[2]) or '') ~= ARGV[4] then
    return 0
end
if
    not string.match(ARGV[1], '^%d+$')
    or tonumber(ARGV[1]) > 2147483647
    or (ARGV[2] ~= '' and string.len(ARGV[2]) ~= 36)
then
    return 0
end
redis.call('SET', KEYS[1], ARGV[1])
if ARGV[2] == '' then
    redis.call('DEL', KEYS[2])
else
    redis.call('SET', KEYS[2], ARGV[2])
end
return 1
