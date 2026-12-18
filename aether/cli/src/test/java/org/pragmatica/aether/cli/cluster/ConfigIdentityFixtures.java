// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

/// TimeSpan PR0 (#4059): the one place the TS PR0 twins take a ledger's config identity from.
final class ConfigIdentityFixtures {
    private ConfigIdentityFixtures() {}

    /// The identity a ledger records for the config text `rawToml` (R-ONE).
    static String ledgerIdentityOf(String rawToml) {
        return ConfigDigest.configDigest(rawToml);
    }
}
