-- Decides whether a buyer gets a unit of a flash sale, atomically (docs/shop-design.md §16.2).
-- KEYS[1] units left, KEYS[2] buyer -> order id, KEYS[3] order id -> buyer, KEYS[4] the queue of accepted orders
-- ARGV[1] buyer, ARGV[2] new order id, ARGV[3] sale id, ARGV[4] payment token
-- ARGV[5] consumer group, ARGV[6] maximum outstanding orders (0 disables the limit)

-- First, so that a buyer who retries after the sale sold out still learns their order.
local earlier = redis.call('HGET', KEYS[2], ARGV[1])
if earlier then
  return {'BOUGHT', earlier}
end
local left = redis.call('GET', KEYS[1])
if not left then
  return {'NO_SALE', ''}
end
if tonumber(left) <= 0 then
  return {'SOLD_OUT', ''}
end
-- Only new purchases consume capacity. Read the live group counters inside this script, never a sampled gauge.
local limit = tonumber(ARGV[6])
if limit > 0 then
  redis.setresp(3)
  local group
  for _, entry in ipairs(redis.call('XINFO', 'GROUPS', KEYS[4])) do
    if entry.map.name == ARGV[5] then group = entry.map end
  end
  if not group or not group.lag then return {'UNAVAILABLE', ''} end
  if group.lag + group.pending >= limit then return {'BUSY', ''} end
end
-- Redis 8.2+ ACKED protects both unread messages and slow consumers from trimming. Fail before charging
-- the buyer if the stream cannot be written (script errors do not roll back preceding writes).
redis.call('XADD', KEYS[4], 'ACKED', 'MAXLEN', '~', '10000', '*',
  'order_id', ARGV[2], 'sale_id', ARGV[3], 'user_id', ARGV[1], 'payment_token', ARGV[4])
redis.call('DECR', KEYS[1])
redis.call('HSET', KEYS[2], ARGV[1], ARGV[2])
redis.call('HSET', KEYS[3], ARGV[2], ARGV[1])
return {'ACCEPTED', ARGV[2]}
