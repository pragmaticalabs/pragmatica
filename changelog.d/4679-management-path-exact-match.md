### Fixed (2026-12-25 — #4679: a management request to a path that matches no route ran another route's handler)
- **A request to an address that does not exist could run an existing operation.** A path one or more segments longer than a
  route used to run that route, including its writes.
- A management handler now runs only for a path its route declares; `/repository` requests are served by the Maven handler as
  before. Any other path answers 404, or 405 when the path exists for another method; without a key it answers 401, and 403 for a
  key whose role may not ask. `[verified: aether/node/src/test/java/org/pragmatica/aether/api/ManagementRouteExactDispatchTest.java]`
- A trailing slash is accepted as before.
