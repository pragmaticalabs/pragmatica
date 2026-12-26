// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice;

import org.pragmatica.lang.Option;


/// One setting of an existing stream that an incoming config changes although it is fixed for as long as the stream exists: the `key`, its
/// `committed` value and the `requested` one.
///
/// [#refusedChange] is THE rule on what a committed config may be replaced by (#3564, #1728): the replication and confirmation factors (higher
/// or lower), the partition count, `max_event_size`, `encryption_key_id` and `[truncation]` stay; every other setting may change. It is a pure
/// function of the two configs, so the KV applier, which asks it for every write of a stream config, answers alike on every replica. It says
/// nothing about the incarnation: a new life of a name is committed only after the removal of the old one, so it replaces nothing.
///
/// Not covered: whether the incoming config can be held at all (the ring capacity rule). That depends on the incoming config alone, and the
/// stream manager checks it before the one production `Put`.
public record StreamConfigChange(String key, String committed, String requested) {
    /// The first fixed setting `incoming` changes against `committed`, none when `incoming` may replace it.
    public static Option<StreamConfigChange> refusedChange(StreamConfig committed, StreamConfig incoming) {
        return change("replication_factor",
                      committed.replicationFactor(),
                      incoming.replicationFactor()).orElse(() -> change("confirmation_factor",
                                                                        committed.confirmationFactor(),
                                                                        incoming.confirmationFactor()))
                     .orElse(() -> change("partitions",
                                          committed.partitions(),
                                          incoming.partitions()))
                     .orElse(() -> immutableKeyChange(committed, incoming));
    }

    /// The part of [#refusedChange] that holds within a life even before its config is committed: the rings and WALs of the life are built under
    /// these keys. The factors shape neither, so a life not committed yet may still be proposed with others.
    public static Option<StreamConfigChange> immutableKeyChange(StreamConfig committed, StreamConfig incoming) {
        return immutableKeyChange(committed.maxEventSizeBytes(),
                                  incoming.maxEventSizeBytes(),
                                  committed.encryptionKeyId(),
                                  incoming.encryptionKeyId(),
                                  committed.declaration(),
                                  incoming.declaration());
    }

    /// The same rule over the settings themselves, for a committed record that holds them without a whole [StreamConfig].
    public static Option<StreamConfigChange> immutableKeyChange(long committedMaxEventSize,
                                                                long requestedMaxEventSize,
                                                                Option<String> committedKeyId,
                                                                Option<String> requestedKeyId,
                                                                Option<StreamDeclaration> committedDeclaration,
                                                                Option<StreamDeclaration> requestedDeclaration) {
        return change("max_event_size", committedMaxEventSize, requestedMaxEventSize).orElse(() -> change("encryption_key_id",
                                                                                                          committedKeyId,
                                                                                                          requestedKeyId))
                     .orElse(() -> change("[truncation]",
                                          truncationOf(committedDeclaration),
                                          truncationOf(requestedDeclaration)));
    }

    private static <T> Option<StreamConfigChange> change(String key, T committed, T requested) {
        return committed.equals(requested)
               ? Option.none()
               : Option.some(new StreamConfigChange(key, String.valueOf(committed), String.valueOf(requested)));
    }

    private static Option<TruncationDeclaration> truncationOf(Option<StreamDeclaration> declaration) {
        return declaration.flatMap(StreamDeclaration::truncation);
    }
}
