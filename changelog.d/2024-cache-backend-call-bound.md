### Fixed (2026-12-24 — #2024: a cache backend that never answered held the intercepted call)

- The cache interceptor now waits at most 5 seconds for each backend call. An unanswered `get` is a miss; an unanswered `put` or `remove` is given up and the call returns the method's result, with a `WARN` at most once per 30 seconds per interceptor.
- A given-up write is not cancelled. A `put` that the backend later reports finished is removed again; stale reads remain possible until then, and until the entry expires if the backend never reports or applies the write after reporting.
- A given-up `remove` succeeds, and the old value stays served until the backend applies it, or until expiry if it never does. This covers a `WRITE_AROUND` invalidation, the `remove` after a failed or given-up `put`, and `TIERED` mode (the local tier is cleared, the shared one is not, so the next read copies the old value back). The removal after a late `put` is one attempt: if it fails or is not answered, the stale value stays until expiry.
- Documentation: `ttl_seconds` applies to distributed cache entries too; the reference said they did not expire.
