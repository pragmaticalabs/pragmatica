### Fixed (2026-12-18 — #4188: DHT holder drop is journal-first; D9b-1 holder journal and replay)
- **A DHT holder's drop forced its record only after unlinking the block file** (D9a), so a crash between the two left
  an entry whose file was gone. A DROP or DELETE record is now appended and forced first, and the unlink is best-effort:
  a failed or late unlink leaves an orphan file with no entry, which nothing reads, never a failed region.
- **Every holder state field is now durable in one ordered journal per partition** (D9b-1): DELETE, INC_CLOSE, COLLECT,
  VIEW (the full ring view) and PEER records join PUT/BUMP/DROP, in length-prefixed frames with a CRC over length and
  body. Boot and every `restart()` re-derive the holder state from the journal through the same state transitions the
  regions use; a journal entry whose block file is missing is reported (`BlockFileMissing`) and the holder stays down.
  The D9a 53-byte frames have no reader (never in production).
