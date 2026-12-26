// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.config.cluster;

import java.util.function.Supplier;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;


/// The one reading of the cluster configuration text the cluster stores (#4398). It has three answers, and [#fold] makes a caller say what
/// it does for each: no text is stored (the bootstrap seed), the text is readable, or a text is stored and cannot be read. The last one is
/// never the first: an operator configuration exists, and nobody knows what it says, so a caller must not act on defaults.
///
/// Enforced by visibility: [ClusterBootstrapConfigParser#parseStored] is package-private, so server code in another module reaches the
/// stored text only through this type. `StoredConfigParseCallTest` catches the other two public parse methods.
public sealed interface StoredClusterConfig {
    enum Absent implements StoredClusterConfig {
        ABSENT
    }

    record Valid(ClusterBootstrapConfig config) implements StoredClusterConfig {
        static Valid valid(ClusterBootstrapConfig config) {
            return new Valid(config);
        }
    }

    record Broken(Cause cause) implements StoredClusterConfig {
        static Broken broken(Cause cause) {
            return new Broken(cause);
        }
    }

    static StoredClusterConfig storedClusterConfig(Option<String> text) {
        return text.fold(() -> Absent.ABSENT, StoredClusterConfig::parsed);
    }

    private static StoredClusterConfig parsed(String text) {
        return ClusterBootstrapConfigParser.parseStored(text).fold(Broken::broken, Valid::valid);
    }

    default <T> T fold(Supplier<T> absent, Fn1<T, ClusterBootstrapConfig> valid, Fn1<T, Cause> broken) {
        return switch (this) {
            case Absent.ABSENT -> absent.get();
            case Valid(var config) -> valid.apply(config);
            case Broken(var cause) -> broken.apply(cause);
        };
    }

    /// The same three answers for a caller that refuses on a broken text: the parse failure, or the configuration when one is stored.
    default Result<Option<ClusterBootstrapConfig>> readable() {
        return fold(() -> Result.success(Option.none()),
                    config -> Result.success(Option.some(config)),
                    Cause::result);
    }
}
