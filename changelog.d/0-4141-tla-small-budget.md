### Fixed (2026-12-18 — #4141: CommittedMembership small rows timed out on hosted runners)
- **TLA+ small profile runs fewer CommittedMembership rows** (#4141). `code_quorum_echo` and `code_replace` move to the heavy profile after measured hosted-runner times (985 s to timeout, and 415-774 s); `small-times.tsv` now holds hosted-runner maxima. The TLC constants are unchanged.
