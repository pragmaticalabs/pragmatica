### Fixed (2026-12-26 — #4771: a node that did not host a route matched it with the fixed word at the wrong place)
- `/users/{id}/edit` also matched `/users/edit/42` at a node that did not host the route. It is now no match there too, as at the
  hosting node.
- Two routes that differ only in where the fixed word stands (`/users/{id}/edit` and `/users/edit/{id}`) are now kept apart, each
  with its own security policy, nodes and limits; before, they were one entry under the stricter policy. `[verified:
  aether/aether-invoke/src/test/java/org/pragmatica/aether/http/HttpRouteRegistryGatewaySpacerPositionTest.java]`
- A path that both such routes could serve (`/users/edit/edit`) is bounded at a node that does not host it by the strictest of their
  declared body and upload limits; the security policy and nodes stay those of the one picked.
