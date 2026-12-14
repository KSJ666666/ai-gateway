-- 按 Key 的令牌桶限流。读状态、补令牌、判断、扣减、写回都在这一次脚本调用里完成，
-- Redis 单线程执行脚本，所以不存在"先读后写"的竞态；多个网关实例共用同一个桶。
--
-- KEYS[1] 桶的键名
-- ARGV[1] 每秒补充的令牌数（QPS）
-- ARGV[2] 桶容量（允许的突发量）
-- ARGV[3] 键的过期毫秒数
-- 返回   1 = 放行；0 = 拒绝
--
-- 时间取 Redis 服务端的 TIME，而不是各网关实例自己的时钟：
-- 多台机器时钟不一致时，以 Redis 为唯一时间源，不会因此多放行。
-- Redis 7 之前的版本要求"先读非确定性命令再写"时显式开启按效果复制，这里做了兼容。
if redis.replicate_commands then
  redis.replicate_commands()
end

local key = KEYS[1]
local rate = tonumber(ARGV[1])
local capacity = tonumber(ARGV[2])
local ttl_ms = tonumber(ARGV[3])

local t = redis.call('TIME')
local now_us = t[1] * 1000000 + t[2]

local state = redis.call('HMGET', key, 'tokens', 'ts_us')
local tokens = tonumber(state[1])
local last_us = tonumber(state[2])
if tokens == nil or last_us == nil then
  tokens = capacity
  last_us = now_us
end

-- 按流逝时间补充令牌，最多补到桶容量
local elapsed_us = now_us - last_us
if elapsed_us > 0 then
  tokens = math.min(capacity, tokens + elapsed_us * rate / 1000000)
end

local allowed = 0
if tokens >= 1 then
  tokens = tokens - 1
  allowed = 1
end

redis.call('HMSET', key, 'tokens', tostring(tokens), 'ts_us', tostring(now_us))
redis.call('PEXPIRE', key, ttl_ms)
return allowed
