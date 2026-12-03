local stamp = redis.call('HGET', KEYS[2], 'asOf')
if not stamp then return {} end
local rows = redis.call('ZREVRANGE', KEYS[1], 0, 9, 'WITHSCORES')
if #rows ~= tonumber(redis.call('HGET', KEYS[2], 'count')) * 2 then return {} end
local result = {stamp}
for i = 1, #rows, 2 do
    local title = redis.call('HGET', KEYS[2], rows[i])
    if not title then return {} end
    table.insert(result, rows[i])
    table.insert(result, rows[i + 1])
    table.insert(result, title)
end
return result
