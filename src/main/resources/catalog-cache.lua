-- Both keys share a Redis cluster hash tag. Version is the catalog revision.
local incoming = tonumber(ARGV[1])
local floor = tonumber(redis.call('GET',KEYS[1]) or '0')
if incoming < floor then return 0 end
redis.call('SET',KEYS[1],ARGV[1])
if ARGV[2] == 'invalidate' then
    redis.call('DEL',KEYS[2])
    redis.call('PUBLISH','sonora:catalog:changed',ARGV[3])
else
    redis.call('SET',KEYS[2],ARGV[3],'EX',ARGV[4])
end
return 1
