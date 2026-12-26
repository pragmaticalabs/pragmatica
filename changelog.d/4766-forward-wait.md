### Changed (2026-12-26 — #4766: a forwarded request got 503 after 5 s although the other node was healthy)
- **New defaults: `[timeouts.forwarding] app_timeout` is 60 s (was 5 s) and `request_budget` is 60 s (was 10 s)**, the same
  as the HTTP server's response timeout for an HTTP/1.1 client. How long an application request may take no longer depends on which node the
  client reached. Values set in the configuration are kept: remove them to get the new defaults.
  [verified: ConfigLoaderSecurityTest, AppHttpServerForwardDurationTest]
- **One application attempt may use the whole remaining budget**; it is no longer divided by the number of candidate
  nodes. [mechanism: an application hop waits the smaller of `app_timeout` and the remaining budget]
- **A slow node no longer causes a second send of an application request, whatever the method.** Another node is tried
  only when the first refused the request, its link was reported dead, it left the cluster, or the request was still
  unsent after 5 s; a GET, HEAD, PUT, DELETE, OPTIONS or TRACE also when the first answered with a failure (as before).
  [mechanism: an application hop's timeout is terminal]
- **With both defaults at 60 s an HTTP/1.1 client whose request is never answered normally gets a plain `504 Gateway Timeout`,
  and the connection closes**: the HTTP server's own 60 s starts slightly earlier. It is the same answer as for a request served
  where it arrived. Set `request_budget` below 60 s to get the 503 that says whether the request may have been applied.
  [mechanism: the server arms its response timer before the budget is minted; not covered by a test]
- **A forwarded application request waits at most 5 s unsent for its node's link.** It is then taken back and counts as
  not delivered, so any method goes to the next node. A GET, HEAD, PUT, DELETE, OPTIONS or TRACE whose link is reported
  dead goes on at once. A request that was taken back is never sent to the first node afterwards; if a link reported
  dead returns before that, a GET, HEAD, PUT, DELETE, OPTIONS or TRACE can reach both nodes. A frame that waits for a lane
  still opening counts as sent, and the request is not moved. So does a frame dropped later without being written: evicted
  from a full offline buffer or lane-opening queue, or refused by a congested connection when the buffer is sent. The
  client then waits out the budget; the request is not run twice.
  [mechanism: the forwarder moves on as "not delivered" only after removing the frame from the offline buffer]
- **A forwarded request, application or management, that ends while its frame is still in the offline buffer is not sent
  when the node returns**, whether it was answered, timed out, moved on or its caller stopped waiting. A frame already
  handed to a connection, or waiting for a lane to open, is not covered. [mechanism: the end of each attempt withdraws
  its frame, also from a flush that has not reached it yet]
- **Management requests are otherwise unchanged**: `management_timeout` (5 s), `management_request_budget` (10 s), one share of
  the budget per attempt and the retry rules. [mechanism: every other new branch applies to application forwards only]
- **One slow node can fill the 10,000 places for waiting forwards.** From one node it takes about 167 forwarded
  requests/s to that receiver (10,000 / 60 s; with the earlier 5 s wait about 2,000/s). While the places are full,
  further forwards are refused at once. They free as the waits end, or when the receiver leaves the cluster; a shorter
  `app_timeout` raises the rate it takes. [mechanism: arithmetic on the limit and the default wait, not measured]
- Calls a slice makes to entities and streams on other nodes while it serves a request may now also wait for up to the
  60 s budget. [mechanism: they are capped by what remains of `request_budget`]
