// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import org.pragmatica.lang.io.TimeSpan;


/// Membership v2 / E2 — the outcome of a [`ClusterTopologyManager#provisionReplacement`] call,
/// distinguishing a real boot from a no-boot deferral so the `LeaderReconciler` can decide whether
/// its in-flight placeholder still represents an arriving VM.
///
/// The auto-heal loop stamps an in-flight placeholder BEFORE calling `provisionReplacement` and
/// counts it toward `effectiveCapacity` (so a deficit is not double-dispatched while a replacement
/// boots). That accounting is only correct when a VM is genuinely coming. Three outcomes exist:
///
/// - [`#dispatched`] — a real boot was initiated; a VM is coming, so the reconciler KEEPS the
///   in-flight placeholder until membership presence clears it — or the provider reports the instance
///   failed or deleted, or its per-source ceiling passes (#1049). It carries that ceiling (#2811): the one of the source the
///   replacement was dispatched to, read from the same source resolution that dispatched it, so the reconciler never asks for it
///   a second time.
/// - [`Deferred`] — NO boot happened (the provisioning circuit is open, or no healthy peers were
///   visible to seed PEERS). Nothing is coming, so the reconciler must REMOVE the placeholder to
///   keep the raw deficit visible — otherwise a phantom placeholder masks the deficit and wedges
///   auto-heal until an operator intervenes. A circuit-open or no-peers deferral is NOT a failure:
///   the breaker is already open (or will re-arm on its own), so no new provisioning failure is
///   recorded. A refused source admission ([DeferralReason#CAPACITY_ADMISSION]) is also a deferral
///   to the reconciler, refused by the capacity authority; it is kept as the last failure for diagnostics and paced by its
///   own refusal window, but never counted toward the provisioning circuit. The exception is the wait for a complete inventory
///   (`AdmissionFailure.INVENTORY_UNAVAILABLE`), which shares the disposition but is no refusal: it is counted and held as the
///   current wait, is not the last failure, sets no refusal window and raises no operator warning. An unresolved source of the
///   departed node ([DeferralReason#SOURCE_UNRESOLVED]) is also a deferral.
///
/// A genuine boot FAILURE is NOT modeled here — it stays in the `Promise` failure channel so the
/// existing `onFailure(recordProvisioningFailure)` (breaker trip after 3) and the reconciler's
/// `onFailure` placeholder-removal both keep working unchanged.
public sealed interface ProvisionDisposition {
    /// A real provision boot was initiated — a VM is genuinely on its way. `ceiling` is the `replacement_ceiling` of the source it
    /// was dispatched to (#2811), the bound the reconciler keeps the in-flight entry under.
    record Dispatched(TimeSpan ceiling) implements ProvisionDisposition {}

    /// A no-boot deferral: nothing was provisioned and nothing is coming on this pass.
    record Deferred(DeferralReason reason) implements ProvisionDisposition {}

    /// Why a provision was deferred without booting anything. Observability-only — both reasons
    /// drive the SAME reconciler action (remove the placeholder, do not record a failure).
    enum DeferralReason {
        /// No provider effect: capacity or source admission will be reconsidered on the next pass.
        CAPACITY_ADMISSION,
        /// The #148 runaway-provisioning circuit is open; provisioning is suspended for the backoff
        /// window. Re-armed on the next tick once the window clears or a node joins.
        CIRCUIT_OPEN,
        /// No healthy peers were visible to seed the replacement's PEERS list, so a boot would be
        /// DOA. Retried on the next reconcile tick once peers reappear.
        NO_HEALTHY_PEERS,
        /// The source of the departed node could not be resolved (#2115): nothing was provisioned because any pick
        /// would be a guess at which provider to bill. Not counted toward the provisioning circuit (it is no provider
        /// failure): paced by its own refusal window and told to the operator once per run, like a refused admission.
        SOURCE_UNRESOLVED,
        /// A cluster configuration is stored and cannot be read (#4398): nothing is provisioned from defaults. It is no provider failure, so no
        /// breaker counts it; the operator is told once per unreadable text by `stored-cluster-config-unreadable`.
        STORED_CONFIG_UNREADABLE
    }

    static ProvisionDisposition dispatched(TimeSpan ceiling) {
        return new Dispatched(ceiling);
    }

    static ProvisionDisposition deferred(DeferralReason reason) {
        return new Deferred(reason);
    }
}
