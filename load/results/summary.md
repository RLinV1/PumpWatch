# Load test summary

- Target: local compose stack on Docker Desktop, load generator on the same machine (http://127.0.0.1:8088)
- Date: 2026-11-06T03:11:56.965Z
- Virtual users: 100
- API rate limit per client: 100000000
- Requests: 39504 (438.8 req/s)
- Latency (successful responses): p50 174.1 ms, p95 397.3 ms, p99 unavailable (this run predates the p(99) fix and its raw results were not kept, so the 1024.3 ms it printed may have been the maximum)
- Error rate: 0.00%
- Rate limited (429): 3
- Live stream: 1000/1000 clients receiving data after 20s, 0 dropped, 0 refused
- Flag delivery: 1000 clients, p50 663 ms, p95 879 ms
