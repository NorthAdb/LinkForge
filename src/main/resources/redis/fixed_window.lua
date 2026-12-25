-- Fixed-window counter (P3-2): KEYS[1] = counter key; ARGV[1] = ttl seconds.
-- Atomically increments and ensures an expiry is always armed, including
-- self-healing any key that was somehow left without a TTL (TTL == -1).
local key = KEYS[1]
local ttl = tonumber(ARGV[1])
local count = redis.call('INCR', key)
if count == 1 then
  redis.call('EXPIRE', key, ttl)
elseif redis.call('TTL', key) == -1 then
  redis.call('EXPIRE', key, ttl)
end
return count
