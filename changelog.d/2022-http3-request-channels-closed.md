### Fixed (2026-12-17 — #2022 follow-up of #4043: the HTTP/3 client leaked a UDP socket and a QUIC connection per request)
- **A finished HTTP/3 request closed only its request stream.** The per-request bound `NioDatagramChannel` and the
  `QuicChannel` were never closed, on success, on a failed connect or stream open, or on idle expiry (which closed the
  connection but not the socket): one UDP socket per request stayed open until the event loop group shut down.
- Every channel a request opens (HTTP/3: datagram channel, QUIC connection, request stream; HTTP/1: the connection
  channel) is now registered with one per-request release point, which the request's promise runs on every completion.
  A channel registered after the request already completed is closed at once.
