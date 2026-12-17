// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
/// Rabia consensus engine.
///
/// The embedded TLA+ models `RabiaSlot`, `RabiaEpoch` and `RabiaAdopt` (#3164) are retired (Rabia Wave 1 RA); `RabiaCore`
/// restores their coverage (Wave 1 RE).
///
/// Deviations from the Rabia paper that the retired models pinned:
/// - D1 The coin is deterministic and common (a function of slot, epoch and round); the paper's is random.
/// - D2 A decision is accepted from any trusted peer when its epoch equals the voter epoch at the slot.
/// - D3 Ballots are not persisted; a restart under the same node id is refused by every peer (boot-token fence).
/// - D4 State adoption after a pause or restart needs n/2 responders when the node vouches for its own durable history
///   or a marker proves it never voted, and n/2+1 otherwise.
/// - D5 A newer epoch is adopted from a single live responder when all live responders claim one configuration.
/// - D6 A reconfiguration is decided in a slot and governs from the next; a ballot counts only from a member of the
///   installed roster at the exact epoch, and ballots for a newer epoch are deferred.
/// - D8 A proposal is the lowest pending batch id; a voter with nothing pending proposes an empty batch.
/// - D9 Decided slots are garbage-collected; a ballot for a past slot is answered by repair and never counted again.
/// - D10 Quorum-loss pause, resync and the decision-gap timeout. Safety-relevant (#3211, #3213; know 0632a2d1bc).
///   Modelled in the retired RabiaAdopt: Pause/Resume (quorum loss and return) and Resync (`triggerResync`, reached from a far-future
///   Propose or Decision and from an expired decision-gap timer). A Paused or Active engine re-enters Syncing keeping every
///   ballot it cast, its applied log and its durable state, and leaves it only through Adopt. Abstracted: the far-future
///   distance (`MAX_PHASE_AHEAD`) and the timer delay; Resync is enabled when some live peer holds a longer log (one slot
///   ahead, or two when the gap timer is the cause, since the timer needs a buffered Decision past a missing slot). The
///   timer path does not fire while Paused; the far-future path does (ruling a20d1dbca5).
/// - D11 A node activates only after its participation marker is durably recorded; the receiver counts only installed
///   roster members.
/// - D12 The cluster leader is a value committed through Rabia; the models treat it as at most two competing
///   reconfiguration requests.
package org.pragmatica.consensus.rabia;
