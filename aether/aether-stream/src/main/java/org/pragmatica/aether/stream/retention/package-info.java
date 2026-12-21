// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
/// Stream retention: the reclaim floor of a partition ([RetentionController]), model-checked as `StreamCursorRetention`.
///
/// The TLA+ model `StreamCursorRetention` (streams spec 10.1, accepted at Round 005) lives in doc-comment fragments: this skeleton
/// carries the state, the floor helpers (`UnbackedGroups`, `BackupIntervalFloor`, `CommittedMin`, `PolicyFloor`,
/// `EffectiveReclaimFloor`, which are not actions), `Init`, `Next`, `Spec` and the properties; the action `RunRetentionReclaim`
/// sits on [RetentionController#computeReclaimFloor]. `tools/tla/check.sh StreamCursorRetention <variant> aether/aether-stream/src/main/java`
/// extracts and checks one config; `tools/tla/run.sh` runs every config with its expected verdict (`tools/tla/models.tsv`). Results are
/// bounds, not proofs: a passing config says no violation exists within its constants.
///
/// Markers on the actions without code here:
/// - `PENDING-CODE Wave 3`: an action the stream data path and consumers realise in a later wave.
/// - `NO-CODE`: an action realised by an existing arm of the KV store, or the environment.
///
///
/// ```tla StreamCursorRetention:head
/// EXTENDS Naturals, Sequences, FiniteSets, TLC
///
/// CONSTANTS Groups,         \* e.g. {1, 2}
///           MaxOffset,      \* Bound on appended offsets, e.g. 3 or 4
///           MaxRewind,      \* Bound on rewindGen, e.g. 2
///           MaxAssignGen,   \* Bound on group assignment gen, e.g. 2
///           BackupEnabled,  \* BOOLEAN
///           RetKind,        \* "time" | "until_consumed" | "count" | "size"
///           CountLimit,     \* For RetKind = "count" / "size", e.g. 1
///           IsEntityStream, \* BOOLEAN: whether EntityCheckpointKey floor applies
///           Mut             \* Mutant selector
///
/// ASSUME RetKind \in {"time", "until_consumed", "count", "size"}
/// ASSUME Mut \in {"none", "until_consumed_no_backup", "no_rewind_fence",
///                 "count_yields_to_backup", "stalled_pins", "silent_skip",
///                 "no_entity_floor"}
///
/// VARIABLES
///   head,           \* Highest appended offset in AHSE (0..MaxOffset)
///   sealed,         \* Highest offset sealed into AHSE immutable blocks (0..head)
///   lowOffset,      \* Lowest surviving offset in AHSE (0..sealed)
///   assignGen,      \* g \in Groups -> ConsumerGroupKey.generation
///   cursor,         \* g \in Groups -> [off, rewindGen] in ClusterStateKey CursorKey
///   backedUp,       \* g \in Groups -> [off, rewindGen] in last completed KvBackupService snapshot
///   backupOutage,   \* BOOLEAN: backup push currently failing
///   entityCkpt,     \* EntityCheckpointKey.throughOffset (0..sealed) when IsEntityStream
///   inflight,       \* Pending cursor commit RPCs (bounded < 2): [g, aGen, rGen, off, fetchedAtLow]
///   expiredRep,     \* g \in Groups -> BOOLEAN: CursorExpired explicitly reported
///   restarted,      \* BOOLEAN: cold restart occurred
///   countBlocked,   \* Ghost: count failed to reclaim above CountLimit
///   stalledPinned,  \* Ghost: time retention failed to reclaim past a stalled group
///   staleAccepted,  \* Ghost: stale rewindGen or assignGen commit accepted
///   backupLoss      \* Ghost: reclaim deleted inside [backedUp[g].off, cursor[g].off)
///
/// vars == <<head, sealed, lowOffset, assignGen, cursor, backedUp, backupOutage,
///           entityCkpt, inflight, expiredRep, restarted,
///           countBlocked, stalledPinned, staleAccepted, backupLoss>>
///
/// -----------------------------------------------------------------------------
/// MinSet(S) == CHOOSE x \in S : \A y \in S : x <= y
/// Min2(a, b) == IF a <= b THEN a ELSE b
///
/// UnbackedGroups ==
///   IF Mut = "stalled_pins" THEN Groups
///   ELSE { g \in Groups : backedUp[g].off < cursor[g].off }
///
/// BackupIntervalFloor ==
///   IF UnbackedGroups = {} THEN sealed
///   ELSE MinSet({ backedUp[g].off : g \in UnbackedGroups })
///
/// CommittedMin == MinSet({ cursor[g].off : g \in Groups })
///
/// PolicyFloor ==
///   IF RetKind = "time" THEN
///     IF BackupEnabled THEN Min2(sealed, BackupIntervalFloor) ELSE sealed
///   ELSE IF RetKind = "until_consumed" THEN
///     IF Mut = "until_consumed_no_backup" THEN CommittedMin
///     ELSE IF BackupEnabled THEN Min2(CommittedMin, BackupIntervalFloor)
///     ELSE CommittedMin
///   ELSE IF RetKind = "count" THEN
///     LET raw == IF sealed > CountLimit THEN sealed - CountLimit ELSE 0
///     IN IF Mut = "count_yields_to_backup" /\ BackupEnabled
///        THEN Min2(raw, BackupIntervalFloor)
///        ELSE raw
///   ELSE
///     IF sealed > CountLimit THEN sealed - CountLimit ELSE 0
///
/// EffectiveReclaimFloor ==
///   LET f0 == Min2(PolicyFloor, sealed)
///       f1 == IF IsEntityStream /\ Mut # "no_entity_floor" THEN Min2(f0, entityCkpt) ELSE f0
///   IN IF f1 > lowOffset THEN f1 ELSE lowOffset
///
///
/// Init ==
///   /\ head = 0
///   /\ sealed = 0
///   /\ lowOffset = 0
///   /\ assignGen = [g \in Groups |-> 1]
///   /\ cursor = [g \in Groups |-> [off |-> 0, rewindGen |-> 1]]
///   /\ backedUp = [g \in Groups |-> [off |-> 0, rewindGen |-> 1]]
///   /\ backupOutage = FALSE
///   /\ entityCkpt = 0
///   /\ inflight = {}
///   /\ expiredRep = [g \in Groups |-> FALSE]
///   /\ restarted = FALSE
///   /\ countBlocked = FALSE
///   /\ stalledPinned = FALSE
///   /\ staleAccepted = FALSE
///   /\ backupLoss = FALSE
///
///
/// -----------------------------------------------------------------------------
/// (* Pure State Invariants & Action Properties — ZERO references to mutant flags *)
///
/// TypeOK ==
///   /\ head \in 0..MaxOffset
///   /\ sealed \in 0..head
///   /\ lowOffset \in 0..sealed
///   /\ entityCkpt \in 0..sealed
///
/// NoStaleAssignmentOrRewindCommit == ~staleAccepted
///
/// BackupIntervalProtected == ~backupLoss
///
/// TimeReclaimsPastStalled == ~stalledPinned
///
/// CountSizeNotBlockedByOutage == ~countBlocked
///
/// EntityCheckpointProtected == IsEntityStream => lowOffset <= entityCkpt
///
/// ColdRestartNoSilentSkip ==
///   (restarted /\ RetKind = "until_consumed") =>
///     \A g \in Groups : cursor[g].off >= lowOffset
///
/// \* N-11 / P-6 / R-2: Pure action property over real state (zero state-space cost).
/// \* Any transition moving cursor[g].off from < lowOffset to >= lowOffset MUST be:
/// \*   (1) ResetCursor (bumps rewindGen), (2) ColdRestart, (3) ReportCursorExpired (expiredRep'[g]),
/// \*   or (4) ApplyCursorCommit of a record fetched before reclaim (fetchedAtLow <= cursor[g].off).
/// CursorExpiredReported ==
///   [][\A g \in Groups :
///        (cursor[g].off < lowOffset /\ cursor'[g].off >= lowOffset) =>
///          \/ cursor'[g].rewindGen > cursor[g].rewindGen
///          \/ (~restarted /\ restarted')
///          \/ expiredRep'[g]
///          \/ (\E req \in inflight \ inflight' : req.g = g /\ req.fetchedAtLow <= cursor[g].off)]_vars
/// ```
///
/// AppendRecord: PENDING-CODE Wave 3: the append path (stream append lane).
///
/// ```tla StreamCursorRetention:AppendRecord
/// AppendRecord ==
///   /\ head < MaxOffset
///   /\ head' = head + 1
///   /\ UNCHANGED <<sealed, lowOffset, assignGen, cursor, backedUp, backupOutage,
///                  entityCkpt, inflight, expiredRep, restarted,
///                  countBlocked, stalledPinned, staleAccepted, backupLoss>>
/// ```
///
/// SealBlock: PENDING-CODE Wave 3: the block seal of the partition storage.
///
/// ```tla StreamCursorRetention:SealBlock
/// SealBlock ==
///   /\ sealed < head
///   /\ sealed' = head
///   /\ UNCHANGED <<head, lowOffset, assignGen, cursor, backedUp, backupOutage,
///                  entityCkpt, inflight, expiredRep, restarted,
///                  countBlocked, stalledPinned, staleAccepted, backupLoss>>
/// ```
///
/// AdvanceEntityCheckpoint: PENDING-CODE Wave 3: the entity checkpoint advance.
///
/// ```tla StreamCursorRetention:AdvanceEntityCheckpoint
/// AdvanceEntityCheckpoint ==
///   /\ IsEntityStream
///   /\ entityCkpt < sealed
///   /\ entityCkpt' = sealed
///   /\ UNCHANGED <<head, sealed, lowOffset, assignGen, cursor, backedUp,
///                  backupOutage, inflight, expiredRep, restarted,
///                  countBlocked, stalledPinned, staleAccepted, backupLoss>>
/// ```
///
/// ReassignGroup: PENDING-CODE Wave 3: consumer group reassignment.
///
/// ```tla StreamCursorRetention:ReassignGroup
/// ReassignGroup(g) ==
///   /\ assignGen[g] < MaxAssignGen
///   /\ assignGen' = [assignGen EXCEPT ![g] = @ + 1]
///   /\ UNCHANGED <<head, sealed, lowOffset, cursor, backedUp, backupOutage,
///                  entityCkpt, inflight, expiredRep, restarted,
///                  countBlocked, stalledPinned, staleAccepted, backupLoss>>
/// ```
///
/// ConsumeNext: PENDING-CODE Wave 3: the consumer delivery path.
///
/// ```tla StreamCursorRetention:ConsumeNext
/// \* N-11 / P-6 / R-2: Consumer attempts delivery; if cursor < lowOffset, must report CursorExpired first.
/// ConsumeNext(g) ==
///   IF cursor[g].off < lowOffset THEN
///     IF Mut = "silent_skip" THEN
///       /\ cursor' = [cursor EXCEPT ![g] = [off |-> lowOffset, rewindGen |-> @.rewindGen]]
///       /\ UNCHANGED <<head, sealed, lowOffset, assignGen, backedUp, backupOutage,
///                      entityCkpt, inflight, expiredRep, restarted, countBlocked,
///                      stalledPinned, staleAccepted, backupLoss>>
///     ELSE
///       /\ UNCHANGED vars
///   ELSE
///     /\ cursor[g].off < head
///     /\ Cardinality(inflight) < 2 \* R-2: bound in-flight commit queue
///     /\ LET req == [g |-> g, aGen |-> assignGen[g],
///                    rGen |-> cursor[g].rewindGen,
///                    off |-> cursor[g].off + 1,
///                    fetchedAtLow |-> lowOffset]
///        IN
///        /\ req \notin inflight
///        /\ inflight' = inflight \cup {req}
///     /\ UNCHANGED <<head, sealed, lowOffset, assignGen, cursor, backedUp,
///                    backupOutage, entityCkpt, expiredRep, restarted,
///                    countBlocked, stalledPinned, staleAccepted, backupLoss>>
/// ```
///
/// ApplyCursorCommit: NO-CODE: realised by the `ScopedMonotonic` arm on `AetherValue.Streams.CursorValue` and the `AssignmentGuarded` arm on the stream cursor key (lane K), which refuse a stale rewind generation or assignment generation commit.
///
/// ```tla StreamCursorRetention:ApplyCursorCommit
/// ApplyCursorCommit(req) ==
///   /\ req \in inflight
///   /\ LET g == req.g
///          cur == cursor[g]
///          aOk == (req.aGen = assignGen[g])
///          rOk == IF Mut = "no_rewind_fence" THEN TRUE
///                 ELSE (req.rGen > cur.rewindGen \/ (req.rGen = cur.rewindGen /\ req.off >= cur.off))
///          isStale == (~aOk \/ req.rGen < cur.rewindGen)
///      IN IF aOk /\ rOk THEN
///           /\ cursor' = [cursor EXCEPT ![g] = [off |-> req.off, rewindGen |-> req.rGen]]
///           /\ inflight' = inflight \ {req}
///           /\ staleAccepted' = (staleAccepted \/ isStale)
///         ELSE
///           /\ cursor' = cursor
///           /\ inflight' = inflight \ {req}
///           /\ staleAccepted' = staleAccepted
///   /\ UNCHANGED <<head, sealed, lowOffset, assignGen, backedUp, backupOutage,
///                  entityCkpt, expiredRep, restarted, countBlocked,
///                  stalledPinned, backupLoss>>
/// ```
///
/// ResetCursor: PENDING-CODE Wave 3: the cursor reset.
///
/// ```tla StreamCursorRetention:ResetCursor
/// ResetCursor(g, newOff) ==
///   /\ cursor[g].rewindGen < MaxRewind
///   /\ newOff \in lowOffset..head
///   /\ (~BackupEnabled \/ ~backupOutage) \* S-6 Option (b) + P-7 (a): no unbacked-reset override
///   /\ LET nextCur == [off |-> newOff, rewindGen |-> cursor[g].rewindGen + 1]
///      IN /\ cursor' = [cursor EXCEPT ![g] = nextCur]
///         /\ backedUp' = IF BackupEnabled THEN [backedUp EXCEPT ![g] = nextCur] ELSE backedUp
///         /\ expiredRep' = [expiredRep EXCEPT ![g] = FALSE]
///   /\ UNCHANGED <<head, sealed, lowOffset, assignGen, backupOutage, entityCkpt,
///                  inflight, restarted, countBlocked, stalledPinned,
///                  staleAccepted, backupLoss>>
/// ```
///
/// ReportCursorExpired: PENDING-CODE Wave 3: the expired-cursor report.
///
/// ```tla StreamCursorRetention:ReportCursorExpired
/// ReportCursorExpired(g) ==
///   /\ cursor[g].off < lowOffset
///   /\ expiredRep' = [expiredRep EXCEPT ![g] = TRUE]
///   /\ cursor' = [cursor EXCEPT ![g] = [off |-> lowOffset, rewindGen |-> @.rewindGen]]
///   /\ UNCHANGED <<head, sealed, lowOffset, assignGen, backedUp, backupOutage,
///                  entityCkpt, inflight, restarted, countBlocked,
///                  stalledPinned, staleAccepted, backupLoss>>
/// ```
///
/// ToggleBackupOutage: NO-CODE: environment (the backup push failing or recovering).
///
/// ```tla StreamCursorRetention:ToggleBackupOutage
/// ToggleBackupOutage ==
///   /\ BackupEnabled
///   /\ backupOutage' = ~backupOutage
///   /\ UNCHANGED <<head, sealed, lowOffset, assignGen, cursor, backedUp,
///                  entityCkpt, inflight, expiredRep, restarted,
///                  countBlocked, stalledPinned, staleAccepted, backupLoss>>
/// ```
///
/// CompleteBackupSnapshot: PENDING-CODE Wave 3: the completed backup snapshot of the cursors.
///
/// ```tla StreamCursorRetention:CompleteBackupSnapshot
/// CompleteBackupSnapshot ==
///   /\ BackupEnabled
///   /\ ~backupOutage
///   /\ backedUp' = cursor
///   /\ UNCHANGED <<head, sealed, lowOffset, assignGen, cursor, backupOutage,
///                  entityCkpt, inflight, expiredRep, restarted,
///                  countBlocked, stalledPinned, staleAccepted, backupLoss>>
/// ```
///
/// ColdRestart: PENDING-CODE Wave 3: the cold restart from the backed-up cursors.
///
/// ```tla StreamCursorRetention:ColdRestart
/// ColdRestart ==
///   /\ BackupEnabled
///   /\ ~restarted
///   /\ restarted' = TRUE
///   /\ cursor' = backedUp
///   /\ inflight' = {}
///   /\ UNCHANGED <<head, sealed, lowOffset, assignGen, backedUp, backupOutage,
///                  entityCkpt, expiredRep, countBlocked,
///                  stalledPinned, staleAccepted, backupLoss>>
/// ```
///
/// ```tla StreamCursorRetention:tail
/// Next ==
///   \/ AppendRecord
///   \/ SealBlock
///   \/ AdvanceEntityCheckpoint
///   \/ \E g \in Groups : ReassignGroup(g)
///   \/ \E g \in Groups : ConsumeNext(g)
///   \/ \E req \in inflight : ApplyCursorCommit(req)
///   \/ \E g \in Groups, o \in 0..MaxOffset : ResetCursor(g, o)
///   \/ \E g \in Groups : ReportCursorExpired(g)
///   \/ ToggleBackupOutage
///   \/ CompleteBackupSnapshot
///   \/ RunRetentionReclaim
///   \/ ColdRestart
///
/// Spec == Init /\ [][Next]_vars
/// ```
///
/// ```tlacfg StreamCursorRetention:bad_count_yields
/// \* Known-bad mutant (R3): count retention yields to backup outage; paired 1:1 with code_count (S-9) -> MUST FAIL CountSizeNotBlockedByOutage
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Groups = {1}
///   MaxOffset = 4
///   MaxRewind = 1
///   MaxAssignGen = 1
///   BackupEnabled = TRUE
///   RetKind = "count"
///   CountLimit = 1
///   IsEntityStream = FALSE
///   Mut = "count_yields_to_backup"
///
/// INVARIANTS
///   TypeOK
///   CountSizeNotBlockedByOutage
/// ```
///
/// ```tlacfg StreamCursorRetention:bad_no_entity_floor
/// \* Known-bad mutant (S-10) paired 1:1 with code (Mut="no_entity_floor": reclaim floor ignores entityCkpt); lists only EntityCheckpointProtected -> MUST FAIL EntityCheckpointProtected
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Groups = {1, 2}
///   MaxOffset = 3
///   MaxRewind = 2
///   MaxAssignGen = 2
///   BackupEnabled = TRUE
///   RetKind = "until_consumed"
///   CountLimit = 1
///   IsEntityStream = TRUE
///   Mut = "no_entity_floor"
///
/// INVARIANTS
///   TypeOK
///
///   EntityCheckpointProtected
/// ```
///
/// ```tlacfg StreamCursorRetention:bad_no_rewind_fence
/// \* Known-bad mutant: stale old-rewindGen commit overwrites ResetCursor; paired 1:1 with code_time (S-9) -> MUST FAIL NoStaleAssignmentOrRewindCommit
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Groups = {1, 2}
///   MaxOffset = 3
///   MaxRewind = 2
///   MaxAssignGen = 2
///   BackupEnabled = TRUE
///   RetKind = "time"
///   CountLimit = 1
///   IsEntityStream = FALSE
///   Mut = "no_rewind_fence"
///
/// INVARIANTS
///   TypeOK
///   NoStaleAssignmentOrRewindCommit
/// ```
///
/// ```tlacfg StreamCursorRetention:bad_silent_skip
/// \* Known-bad mutant (N-11 / P-6): consumer silently jumps past lowOffset without CursorExpired; paired 1:1 with code_time (S-9) -> MUST FAIL CursorExpiredReported
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Groups = {1, 2}
///   MaxOffset = 3
///   MaxRewind = 2
///   MaxAssignGen = 2
///   BackupEnabled = TRUE
///   RetKind = "time"
///   CountLimit = 1
///   IsEntityStream = FALSE
///   Mut = "silent_skip"
///
/// INVARIANTS
///   TypeOK
///
/// PROPERTIES
///   CursorExpiredReported
/// ```
///
/// ```tlacfg StreamCursorRetention:bad_stalled_pins
/// \* Known-bad mutant (R2 / M-5): stalled group pins time retention; paired 1:1 with code_time (S-9) -> MUST FAIL TimeReclaimsPastStalled
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Groups = {1, 2}
///   MaxOffset = 3
///   MaxRewind = 2
///   MaxAssignGen = 2
///   BackupEnabled = TRUE
///   RetKind = "time"
///   CountLimit = 1
///   IsEntityStream = FALSE
///   Mut = "stalled_pins"
///
/// INVARIANTS
///   TypeOK
///   TimeReclaimsPastStalled
/// ```
///
/// ```tlacfg StreamCursorRetention:bad_until_consumed
/// \* Known-bad mutant (R4): until_consumed ignores backup interval; paired 1:1 with code (S-9) -> MUST FAIL BackupIntervalProtected (ColdRestartNoSilentSkip has its own cfg, bad_until_consumed_cold, S-10)
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Groups = {1, 2}
///   MaxOffset = 3
///   MaxRewind = 2
///   MaxAssignGen = 2
///   BackupEnabled = TRUE
///   RetKind = "until_consumed"
///   CountLimit = 1
///   IsEntityStream = TRUE
///   Mut = "until_consumed_no_backup"
///
/// INVARIANTS
///   TypeOK
///   BackupIntervalProtected
/// ```
///
/// ```tlacfg StreamCursorRetention:bad_until_consumed_cold
/// \* Known-bad mutant (S-10, R4) paired 1:1 with code (Mut="until_consumed_no_backup"); lists only ColdRestartNoSilentSkip -> MUST FAIL ColdRestartNoSilentSkip
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Groups = {1, 2}
///   MaxOffset = 3
///   MaxRewind = 2
///   MaxAssignGen = 2
///   BackupEnabled = TRUE
///   RetKind = "until_consumed"
///   CountLimit = 1
///   IsEntityStream = TRUE
///   Mut = "until_consumed_no_backup"
///
/// INVARIANTS
///   TypeOK
///
///   ColdRestartNoSilentSkip
/// ```
///
/// ```tlacfg StreamCursorRetention:code
/// \* Bounded until_consumed + entity checkpoint + backup + cold restart (R-2: MaxOffset=3, |inflight|<2)
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Groups = {1, 2}
///   MaxOffset = 3
///   MaxRewind = 2
///   MaxAssignGen = 2
///   BackupEnabled = TRUE
///   RetKind = "until_consumed"
///   CountLimit = 1
///   IsEntityStream = TRUE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   NoStaleAssignmentOrRewindCommit
///   BackupIntervalProtected
///   EntityCheckpointProtected
///   ColdRestartNoSilentSkip
/// ```
///
/// ```tlacfg StreamCursorRetention:code_count
/// \* Passing count retention config (M-5 / R3: count does not yield to backup outages)
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Groups = {1}
///   MaxOffset = 4
///   MaxRewind = 1
///   MaxAssignGen = 1
///   BackupEnabled = TRUE
///   RetKind = "count"
///   CountLimit = 1
///   IsEntityStream = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   NoStaleAssignmentOrRewindCommit
///   CountSizeNotBlockedByOutage
/// ```
///
/// ```tlacfg StreamCursorRetention:code_time
/// \* Passing time retention config (M-5 / N-11 / R-1 / R-2: MaxOffset=3, |inflight|<2)
/// SPECIFICATION Spec
///
/// CONSTANTS
///   Groups = {1, 2}
///   MaxOffset = 3
///   MaxRewind = 2
///   MaxAssignGen = 2
///   BackupEnabled = TRUE
///   RetKind = "time"
///   CountLimit = 1
///   IsEntityStream = FALSE
///   Mut = "none"
///
/// INVARIANTS
///   TypeOK
///   NoStaleAssignmentOrRewindCommit
///   BackupIntervalProtected
///   TimeReclaimsPastStalled
///
/// PROPERTIES
///   CursorExpiredReported
/// ```
package org.pragmatica.aether.stream.retention;
