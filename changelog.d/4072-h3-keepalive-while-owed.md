### Fixed (2026-12-17 — #4072: an HTTP/3 request owed a response was left in silence past the QUIC idle timeout)
- **An HTTP/3 upload whose response took longer than the connection's 5 s QUIC idle timeout was never answered.** The
  server sent nothing while it worked (a streaming ingest into slow storage, a slow slice), so the transport idled the
  connection out well before the server's own 60 s bounds, and the client read `closed` instead of a status. A connection
  now counts the responses it owes (+1 at a request's HEADERS, -1 once when the response commits, the stream is reset, or
  it is cancelled or removed) and, while the count is above zero, sends an ACK-eliciting frame (a reserved HTTP/3 frame
  on its control stream, ignored by every peer) at a third of the negotiated idle timeout. The 60 s bound and its 503
  are unchanged; a connection that owes nothing closes at its idle timeout as before.
