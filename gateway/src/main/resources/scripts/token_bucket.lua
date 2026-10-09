--
-- Redis 令牌桶限流脚本（Spring Cloud Gateway 自带脚本的 Redis 3.x 兼容版）
--
-- 与上游 META-INF/scripts/request_rate_limiter.lua 的唯一差别：去掉首行 redis.replicate_commands()。
-- 该函数从 Redis 3.2 才提供，在 Redis 3.0.x（含 Windows 版 3.0.504）上执行会直接抛
-- "attempt to call field 'replicate_commands' (a nil value)"，而 Spring Cloud Gateway 4.2 的
-- RedisRateLimiter 对该异常是 onErrorResume 静默放行（返回 allowed=1 / remaining=-1），
-- 结果是限流"配好了却永不生效"，且没有任何 WARN 日志 —— 这是 ISSUE-005 挂载限流后压测
-- 拿不到 429 的真正原因。
--
-- 移除 replicate_commands() 只会让桶的写入以普通命令方式传播到从节点（而非脚本效果复制），
-- 对限流这种"近似计数"语义没有影响，Redis 3.0 / 7.x 均可正常执行，见 docs/BUGFIX.md 1.38.5。
--
-- 入参：KEYS[1]=tokens key, KEYS[2]=timestamp key
--      ARGV[1]=replenishRate ARGV[2]=burstCapacity ARGV[3]=now(秒) ARGV[4]=requestedTokens
-- 返回：{ allowed(0|1), remainingTokens }
--

local tokens_key = KEYS[1]
local timestamp_key = KEYS[2]

local rate = tonumber(ARGV[1])
local capacity = tonumber(ARGV[2])
local now = tonumber(ARGV[3])
local requested = tonumber(ARGV[4])

local fill_time = capacity / rate
local ttl = math.floor(fill_time * 2)

-- 不回退到 redis.call('TIME')：Redis 3.0 禁止脚本调用非确定性命令
-- （"Write commands not allowed after non deterministic commands"），
-- 时间戳由调用方（RedisTokenBucketRateLimiter）作为参数传入。

local last_tokens = tonumber(redis.call("get", tokens_key))
if last_tokens == nil then
  last_tokens = capacity
end

local last_refreshed = tonumber(redis.call("get", timestamp_key))
if last_refreshed == nil then
  last_refreshed = 0
end

local delta = math.max(0, now - last_refreshed)
local filled_tokens = math.min(capacity, last_tokens + (delta * rate))
local allowed = filled_tokens >= requested
local new_tokens = filled_tokens
local allowed_num = 0
if allowed then
  new_tokens = filled_tokens - requested
  allowed_num = 1
end

if ttl > 0 then
  redis.call("setex", tokens_key, ttl, new_tokens)
  redis.call("setex", timestamp_key, ttl, now)
end

return { allowed_num, new_tokens }
