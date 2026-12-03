-- Build the next top ten before replacing either public key.
local last = redis.call('HGET', KEYS[2], 'asOf')
if last and tonumber(last) >= tonumber(ARGV[1]) then return 0 end
redis.call('DEL', KEYS[3], KEYS[4])
redis.call('HSET', KEYS[4], 'asOf', ARGV[1], 'count', (#ARGV - 1) / 3)
for i = 2, #ARGV, 3 do
    redis.call('ZADD', KEYS[3], ARGV[i + 1], ARGV[i])
    redis.call('HSET', KEYS[4], ARGV[i], ARGV[i + 2])
end
if #ARGV > 1 then
    redis.call('RENAME', KEYS[3], KEYS[1])
else
    redis.call('DEL', KEYS[1])
end
redis.call('RENAME', KEYS[4], KEYS[2])
return 1
