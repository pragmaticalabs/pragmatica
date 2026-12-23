// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.storage.AnchorName;

import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.PARTITION_BELOW_ZERO;


/// The names a partition's sealed blocks and anchor are stored under (streams spec 4.2, rulings C-STR-P1-1 and
/// C-STR-P1-2). The uid is rendered by ONE function, [#uidText], so the anchor and every block ref of a partition carry
/// the same uid segment.
///
/// The block ref name is a plain `String`: the storage module's `seal`, `putRef` and `deleteRef` take one with no
/// validator (StorageInstance `seal`/`putRef`/`deleteRef`) and the snapshot percent-encodes ref names
/// (`SnapshotNameCodec`), so no grammar constrains it. The anchor name is bound by the [AnchorName] grammar, at most 3
/// segments of `[a-z0-9._-]{1,128}`, and is built only through [AnchorName#anchorName].
public final class StreamNames {
    private StreamNames() {}

    /// The uid text of a stream: the canonical 8-4-4-4-12 lowercase hex form of its 128 bits, 36 characters, rendered by [StreamUid#text] (one formatter for the anchor, the refs and the KV keys).
    static String uidText(StreamUid streamUid) {
        return streamUid.text();
    }

    /// `streams/<streamUid>/p<partition>`: the name a partition's append log is opened under. It fits the one `openLog`
    /// name grammar (`StorageInstance` LOG_NAME, segments of `[A-Za-z0-9_-][A-Za-z0-9._@:-]*` joined by `/`; the uid text is
    /// lowercase hex and `-`) and its first segment, `streams`, is not one of the storage's reserved ones (`RESERVED_LOG_SEGMENTS`:
    /// `storage_id`, `claim`, `lock`, `aside`); `StreamNamesTest` opens a real log under it.
    public static Result<String> logName(StreamUid streamUid, int partition) {
        return Verify.ensure(partition, Verify.Is::nonNegative, PARTITION_BELOW_ZERO).map(checked -> "streams/" + uidText(streamUid)
                                                                                                    + "/p" + checked);
    }

    /// `stream/<streamUid>/p<partition>/b<baseOffset>-<endOffset>`
    public static String blockRefName(StreamUid streamUid, int partition, long baseOffset, long endOffset) {
        return "stream/" + uidText(streamUid) + "/p" + partition + "/b" + baseOffset + "-" + endOffset;
    }

    /// `stream/<streamUid>/p<partition>.index`: three segments, the most [AnchorName] allows.
    public static Result<AnchorName> anchorName(StreamUid streamUid, int partition) {
        return Verify.ensure(partition, Verify.Is::nonNegative, PARTITION_BELOW_ZERO).flatMap(checked -> AnchorName.anchorName("stream/" + uidText(streamUid)
                                                                                                                              + "/p" + checked
                                                                                                                              + ".index"));
    }
}
