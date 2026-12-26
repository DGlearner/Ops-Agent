-- One consistent sample. XPENDING alone misses an entire backlog when consumers stop reading.
if redis.call('EXISTS', KEYS[1]) == 0 then return {} end
redis.setresp(3)
for _, entry in ipairs(redis.call('XINFO', 'GROUPS', KEYS[1])) do
  local g = entry.map
  if g.name == ARGV[1] and g.lag then
    local oldest
    if g.pending > 0 then
      oldest = redis.call('XPENDING', KEYS[1], ARGV[1])[2]
    elseif g.lag > 0 then
      oldest = redis.call('XRANGE', KEYS[1], '(' .. g['last-delivered-id'], '+', 'COUNT', 1)[1][1]
    else
      return {0, 0, 0}
    end
    local now = redis.call('TIME')
    local elapsed = now[1] * 1000 + math.floor(now[2] / 1000) - tonumber(string.match(oldest, '^%d+'))
    return {g.lag, g.pending, math.max(0, elapsed)}
  end
end
return {}
