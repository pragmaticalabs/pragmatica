// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.stream;

import java.util.List;

import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;


/// Stream registry — canonical catalog of registered stream addresses in a cluster.
///
/// The registry is the central piece of the namespacing scheme: every addressable stream has
/// exactly one registry entry, and the entry's lifecycle (creation, reference counting, deletion)
/// corresponds to the stream's own lifecycle per spec §8.
///
/// For RC1 this interface has a single in-memory implementation ([InMemoryStreamRegistry]).
/// The consensus-backed implementation — which replicates the entries through Rabia — is a
/// follow-up PR and must satisfy the same interface to preserve test/runtime substitutability.
public interface StreamRegistry {
    sealed interface StreamRegistryError extends Cause {
        enum General implements StreamRegistryError {
            ALREADY_REGISTERED("Stream already registered at this address"),
            NOT_FOUND("Stream not found"),
            NO_VERSIONS_REGISTERED("No versions registered for this (namespace, stream)");
            private final String message;
            General(String message) {
                this.message = message;
            }
            @Override
            public String message() {
                return message;
            }
        }

        /// Another registration of the same address, `entry`, was committed while this one was submitted (#4334). Nothing of this one is written.
        record RegisteredMeanwhile(StreamRegistryEntry entry) implements StreamRegistryError {
            @Override
            public String message() {
                return "Stream " + entry.address()
                                        .asString() + " was registered by another node meanwhile";
            }
        }

        @SuppressWarnings("unused")
        record unused() implements StreamRegistryError {
            @Override
            public String message() {
                return "";
            }
        }
    }

    /// Register a new entry. Returns [General.ALREADY_REGISTERED] if an entry already exists at
    /// the same address. Registration is idempotent only if the caller explicitly checks for
    /// existence first; the default contract treats duplicate registration as an error so callers
    /// notice unexpected collisions. [StreamRegistryError.RegisteredMeanwhile] is the same refusal when the other registration was committed
    /// while this one was submitted; it carries the entry that is registered.
    Result<StreamRegistryEntry> register(StreamRegistryEntry entry);
    /// Fetch the entry for an exact address. [Option.none] if not found.
    Option<StreamRegistryEntry> lookup(ResourceAddress address);
    /// Resolve a version spec to a concrete entry.
    ///
    ///  - [StreamVersionSpec.Exact] — exact lookup of `(namespace, stream, version)`.
    ///  - [StreamVersionSpec.Latest] — pick the highest registered version in
    ///    `(namespace, stream, *)` by semver ordering; fails with [General.NO_VERSIONS_REGISTERED]
    ///    if no version is registered.
    Result<StreamRegistryEntry> resolve(String namespace, String stream, StreamVersionSpec spec);
    /// Increment the reference count for the entry at the given address. Fails if no entry exists.
    ///
    /// Returns [Promise] because consensus-backed implementations must wait for the cluster to
    /// commit the refcount mutation before reporting success — the prior `Result` signature was a
    /// fire-and-forget prediction that could mislead callers when the apply call failed mid-round
    /// (TOCTOU race + silent consensus failure). For in-memory implementations the returned promise
    /// is already resolved.
    Promise<StreamRegistryEntry> acquireReference(ResourceAddress address);
    /// Decrement the reference count for the entry at the given address. When the count reaches
    /// zero the entry is removed. Fails if no entry exists or the count is already zero.
    ///
    /// Returns [Promise] for the same reason as [#acquireReference] — consensus-backed
    /// implementations must observe the apply outcome before reporting `removed`.
    Promise<ReleaseOutcome> releaseReference(ResourceAddress address);
    /// Snapshot of all registered entries in undefined order.
    List<StreamRegistryEntry> snapshot();

    record ReleaseOutcome(StreamRegistryEntry entry, boolean removed) {}
}
