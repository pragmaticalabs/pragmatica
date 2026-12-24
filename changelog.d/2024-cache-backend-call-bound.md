### Fixed (2026-12-24 — #2024: a cache backend that never answered held the intercepted call)

- The cache interceptor now waits at most 5 seconds for each backend call. An unanswered `get` is a miss; an unanswered `put` or `remove` is given up and the call returns the method's result, with a `WARN` at most once per 30 seconds per interceptor.
- A given-up write is not cancelled. A `put` that the backend later reports finished is removed again; stale reads remain possible until then, and until the entry expires if the backend never reports or applies the write after reporting.
- Documentation: `ttl_seconds` applies to distributed cache entries too; the reference said they did not expire.
