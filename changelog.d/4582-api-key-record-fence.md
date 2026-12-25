### Fixed (2026-12-25 — #4582: conflicting writes of an API key can no longer give the key back)

- The store refuses a write that would make a revoked or expired API key active again, or move the end of its validity later.
- Creating a key with an id that already exists answers 409 and changes nothing, except a repeated create of the same active key (same hash and role): it answers success and writes nothing, so a caller that lost the first answer, such as cluster bootstrap, can send it again.
- A revocation that loses to another write answers the state that holds.
