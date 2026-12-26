// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.utility.ULID;


/// What the applier remembers to refuse a late submission (#4334): per present key the highest stamp of an admitted write; per key without a
/// value a marker with that stamp; and the floor, the highest stamp among the evicted markers, which judges a key with neither. A stamp is
/// the submission id of the batch, so every replica derives the same one.
///
/// Not thread-safe: [KVStore] uses it under its monitor. Nothing here reads a clock, and markers are evicted in apply order, so replicas that
/// applied the same batches hold the same state.
final class SubmissionStamps<K extends StructuredKey> {
    /// How many markers are kept. The next one evicts the oldest and raises the floor to its stamp.
    static final int MARKER_LIMIT = 65_536;
    private static final Pattern STAMPED_BATCH_ID = Pattern.compile("batch-xref-([0-9a-z]{26})-[0-9a-f]{16}");

    private static final Cause NOT_A_STAMP_IMAGE = Causes.cause("The snapshot does not carry the submission stamps in the expected form");

    private static final int IMAGE_PARTS = 3;
    private static final int MARKER_PARTS = 2;

    private final Map<K, ULID> keyStamps = new HashMap<>();
    /// In eviction order, the oldest first.
    private final Map<K, ULID> markers = new LinkedHashMap<>();
    private Option<ULID> absentFloor = Option.none();

    private SubmissionStamps() {}

    static <K extends StructuredKey> SubmissionStamps<K> submissionStamps() {
        return new SubmissionStamps<>();
    }

    /// The stamp of a submission, read from its batch id.
    static Result<ULID> stampOf(String batchId) {
        var matcher = STAMPED_BATCH_ID.matcher(batchId);

        return matcher.matches()
               ? ULID.parse(matcher.group(1))
               : UnstampedSubmission.unstampedSubmission(batchId).result();
    }

    /// The recorded stamp that refuses a write of `key` stamped `own`: the one strictly above it. An equal stamp is admitted, because one
    /// submission may touch a key twice. The floor judges only a key with neither value nor marker.
    Option<ULID> refusing(K key, boolean present, ULID own) {
        return recorded(key).orElse(() -> unrecordedStamp(present))
                       .filter(stamp -> stamp.compareTo(own) > 0);
    }

    private Option<ULID> unrecordedStamp(boolean present) {
        return present
               ? Option.none()
               : absentFloor;
    }

    /// An admitted write left a value under `key`. The stamp never goes down: a merge or a repeated write-once value may be admitted below it.
    Unit written(K key, ULID own) {
        keyStamps.put(key, highest(recorded(key), own));
        markers.remove(key);

        return Unit.unit();
    }

    /// An admitted write left `key` without a value, or found it without one. The marker goes to the tail also when the key had one: a key
    /// removed periodically would otherwise be evicted with a recent stamp and lift the floor to about now.
    Unit removed(K key, ULID own) {
        var stamp = highest(recorded(key), own);

        keyStamps.remove(key);
        markers.remove(key);
        markers.put(key, stamp);

        return evictPastLimit();
    }

    private Unit evictPastLimit() {
        if (markers.size() > MARKER_LIMIT) {
            var oldest = markers.entrySet().iterator().next();

            absentFloor = Option.some(highest(absentFloor, oldest.getValue()));
            markers.remove(oldest.getKey());
        }

        return Unit.unit();
    }

    /// The highest stamp that can refuse a write here; [ULID#NIL] when nothing is recorded.
    ULID highest() {
        return Stream.of(keyStamps.values().stream(),
                         markers.values().stream(),
                         absentFloor.stream())
                     .flatMap(Function.identity())
                     .max(Comparator.naturalOrder())
                     .orElse(ULID.NIL);
    }

    private Option<ULID> recorded(K key) {
        return Option.option(keyStamps.get(key)).orElse(() -> Option.option(markers.get(key)));
    }

    private static ULID highest(Option<ULID> recorded, ULID own) {
        return recorded.filter(stamp -> stamp.compareTo(own) > 0)
                       .or(own);
    }

    /// The state as framework types, for the core-to-core snapshot. Markers are a list of `[key, stamp]` rows because the canonical encoding
    /// sorts maps, and the eviction order must survive. Read back by [#fromImage].
    List<Object> image() {
        var stamps = new HashMap<K, String>();

        keyStamps.forEach((key, stamp) -> stamps.put(key, stamp.encoded()));

        return List.of(stamps,
                       markers.entrySet()
                              .stream()
                              .map(marker -> List.of(marker.getKey(),
                                                     marker.getValue().encoded()))
                              .toList(),
                       absentFloor.map(ULID::encoded));
    }

    /// The state [#image] wrote. Anything else is refused as a whole.
    static <K extends StructuredKey> Result<SubmissionStamps<K>> fromImage(List<?> image) {
        return image.size() == IMAGE_PARTS && image.get(0) instanceof Map<?, ?> stamps && image.get(1) instanceof List<?> markers && image.get(2) instanceof Option<?> floor
               ? fromParts(stamps, markers, floor)
               : NOT_A_STAMP_IMAGE.result();
    }

    private static <K extends StructuredKey> Result<SubmissionStamps<K>> fromParts(Map<?, ?> stamps,
                                                                                   List<?> markers,
                                                                                   Option<?> floor) {
        return Result.all(Result.allOf(stamps.entrySet()
                                             .stream()
                                             .map(entry -> SubmissionStamps.<K> stampRow(entry.getKey(),
                                                                                         entry.getValue()))
                                             .toList()),
                          Result.allOf(markers.stream().map(SubmissionStamps::<K> markerRow).toList()),
                          floor.fold(() -> Result.success(Option.<ULID> none()),
                                     SubmissionStamps::floorStamp))
                     .map(SubmissionStamps::restored);
    }

    private static <K extends StructuredKey> SubmissionStamps<K> restored(List<Row<K>> stamps,
                                                                          List<Row<K>> markers,
                                                                          Option<ULID> floor) {
        var restored = SubmissionStamps.<K> submissionStamps();

        stamps.forEach(row -> restored.keyStamps.put(row.key(), row.stamp()));
        markers.forEach(row -> restored.markers.put(row.key(), row.stamp()));
        restored.absentFloor = floor;

        return restored;
    }

    private record Row<K>(K key, ULID stamp) {
        static <K> Row<K> row(K key, ULID stamp) {
            return new Row<>(key, stamp);
        }
    }

    private static <K extends StructuredKey> Result<Row<K>> markerRow(Object row) {
        return row instanceof List<?> parts && parts.size() == MARKER_PARTS
               ? stampRow(parts.get(0), parts.get(1))
               : NOT_A_STAMP_IMAGE.result();
    }

    @SuppressWarnings("unchecked")
    private static <K extends StructuredKey> Result<Row<K>> stampRow(Object key, Object stamp) {
        return key instanceof StructuredKey
               ? stamp(stamp).map(parsed -> Row.row((K) key, parsed))
               : NOT_A_STAMP_IMAGE.result();
    }

    private static Result<Option<ULID>> floorStamp(Object encoded) {
        return stamp(encoded).map(Option::some);
    }

    private static Result<ULID> stamp(Object encoded) {
        return encoded instanceof String text
               ? ULID.parse(text)
               : NOT_A_STAMP_IMAGE.result();
    }
}
