### Added (2026-12-22 — O-1219-ENC-B: attest encrypted-namespace marker coverage after a remote backup push)
- **A backup push now records, in Core KV, that a remote backup holds an encryption marker.** After a push to a
  remote (the leader's, or a non-leader's graceful-stop flush) lands a capture holding `EncryptionMarkerKey(ns) = true` and no `EncryptionMarkerCoveredKey(ns)`, the backup
  worker submits a plain `Put(EncryptionMarkerCoveredKey(ns), EncryptionMarkerCoveredValue())`.
  [mechanism: `KvBackupService.pushed(captured)`, the push-success arm of `pushIfRemote`]
- "Covered" means a remote push holding the marker capture completed. It does NOT mean that backup can be restored.
  A local-only commit, an unreachable or refusing remote, a capture without the marker, and a marker of `false` never
  attest. [mechanism: the submit sits only in the push-success arm; unit-tested in `KvBackupServiceTest.MarkerCoverageAttestation`,
  not yet on a live multi-node path] A failed attestation write is retried on the backup service's existing tick until
  it commits or a newer landed push supersedes it (C-ENCB-REATTEST); `KvBackupService.attestationRetries()` counts the
  retries. No operator action is needed while the
  leader runs: it keeps retrying on its tick and the gate stays closed until the write commits. A node that stops or
  loses leadership stops retrying, and the next leader's flush on leadership gain attests from its own push.
- New wire tags inside the dht-w1 reservation: `EncryptionMarkerCoveredValue` 3254, `EncryptionMarkerCoveredKey`
  3264; WIRE_GENERATION unchanged. Nothing reads the attestation yet: the gate that does lands separately.
