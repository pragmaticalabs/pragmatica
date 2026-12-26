### Changed (2026-12-26 — #4766: a forwarded request got 503 after 5 s although the other node was healthy)
- **New defaults: `[timeouts.forwarding] app_timeout` is 60 s (was 5 s) and `request_budget` is 60 s (was 10 s)**, the same
  as the HTTP server's response timeout. How long an application request may take no longer depends on which node the
  client reached. Values set in the configuration are kept: remove them to get the new defaults.
  [verified: ConfigLoaderSecurityTest, AppHttpServerForwardDurationTest]
- **One attempt may use the whole remaining budget**; it is no longer divided by the number of candidate nodes.
  [verified: HttpForwarderRetrySafetyTest]
- **A slow node no longer causes a second send, for any method.** Another node is tried only when the first refused the
  request, its link ended or it left the cluster, and then at once. This also holds for management forwards, whose
  `management_timeout` (5 s) and `management_request_budget` (10 s) keep their defaults.
  [verified: HttpForwarderRetrySafetyTest, HttpForwarderIdempotencyTest]
- Calls a slice makes to entities and streams on other nodes while it serves a request may now also wait for up to the
  60 s budget. [mechanism: they are capped by what remains of `request_budget`]
