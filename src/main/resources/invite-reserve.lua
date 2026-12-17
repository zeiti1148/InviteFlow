-- Caller holds the application shared fence, user mutex and batch row lock.
-- Return status, stock before, slot before, stock after, slot after.
local stockType = redis.call('TYPE', KEYS[1]).ok
local slotType = redis.call('TYPE', KEYS[2]).ok
if (stockType ~= 'none' and stockType ~= 'string') or (slotType ~= 'none' and slotType ~= 'string') then
    return { 'INVALID_TYPE', '', '', '', '' }
end
if not ARGV[1] or string.len(ARGV[1]) ~= 36 then
    return { 'INVALID_INPUT', '', '', '', '' }
end
local stock = redis.call('GET', KEYS[1]) or ''
local slot = redis.call('GET', KEYS[2]) or ''
if
    not string.match(stock, '^%d+$')
    or tonumber(stock) > 2147483647
    or tostring(tonumber(stock)) ~= stock
    or (slot ~= '' and string.len(slot) ~= 36)
then
    return { 'NEED_REPAIR', stock, slot, stock, slot }
end
if slot ~= '' then
    return { 'OCCUPIED', stock, slot, stock, slot }
end
if tonumber(stock) == 0 then
    return { 'SOLD_OUT', stock, slot, stock, slot }
end
local remaining = redis.call('DECR', KEYS[1])
redis.call('SET', KEYS[2], ARGV[1])
return { 'RESERVED', stock, slot, tostring(remaining), ARGV[1] }
