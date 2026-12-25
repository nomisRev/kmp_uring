-- DEPTH requests written at once per connection (HTTP/1.1 pipelining); 1 is plain keep-alive.
-- done() prints one JSON line the runner reads.
local depth = tonumber(os.getenv("DEPTH") or "1")
local req

init = function(args)
  local one = wrk.format(nil, wrk.path)
  req = string.rep(one, depth)
end

request = function() return req end

done = function(summary, latency, requests)
  local e = summary.errors
  io.write(string.format(
    'RESULT {"requests":%d,"duration_us":%d,"rps":%.1f,"p50_us":%d,"p90_us":%d,"p99_us":%d,"p999_us":%d,"max_us":%d,"errors":%d,"non2xx":%d}\n',
    summary.requests, summary.duration, summary.requests / (summary.duration / 1e6),
    latency:percentile(50), latency:percentile(90), latency:percentile(99), latency:percentile(99.9), latency.max,
    e.connect + e.read + e.write + e.timeout, e.status))
end
