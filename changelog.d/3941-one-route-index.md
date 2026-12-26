### Fixed (2026-12-26 — #3941, #1674: which slice served a request depended on the node that received it)
- With `/api/` on one node and `/api/admin/` on another, the node hosting `/api/` answered `/api/admin/x` itself, under the policy of
  `/api/`. Every node now picks the route with the longest matching prefix served anywhere in the cluster, takes the security policy
  and the limits from that same route, and forwards the request when another node serves it. `[verified:
  aether/node/src/test/java/org/pragmatica/aether/http/AppHttpServerClusterWideRouteTest.java,
  aether/node/src/test/java/org/pragmatica/aether/http/HttpRouteIndexTest.java]`
- The longer route keeps the request when none of its nodes can be reached: the request fails, and is not answered by the shorter route.
- With `/a/` and `/a/b/` published, a node that hosts neither found no route for `/a/c`. It now finds `/a/`. `[verified:
  aether/node/src/test/java/org/pragmatica/aether/http/HttpRouteRegistryTest.java]`
- A retried forward stays with the route it was authorized for: when the last node of that route has left, the retry no longer goes to
  the nodes of a broader route. A deployment strategy no longer forwards a request to another route either: with no node to send it to
  under the same route, the receiving node serves it.
