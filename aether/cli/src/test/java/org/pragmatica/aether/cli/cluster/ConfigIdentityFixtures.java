// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

/// TimeSpan PR0 (#4059): the one place the `@Disabled("TS PR0 lane B")` twins take a ledger's config identity from, so the
/// twins compile at the base and lane B repoints a single line.
final class ConfigIdentityFixtures {
    private ConfigIdentityFixtures() {}

    /// The identity a ledger records for the config text `rawToml`. TS PR0 lane B: repoint to
    /// `ConfigDigest.configDigest(rawToml)` (R-ONE). Today it is the parsed-object hash, which is why the twins are red at
    /// the base.
    static String ledgerIdentityOf(String rawToml) {
        return ClusterBootstrapOrchestrator.computeConfigHash(ClusterApplyCommand.parseResolved(rawToml)
                                                                                 .unwrap());
    }
}
