// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db;

import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes.CompositeCause;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Result.success;


/// Typed failure raised when a row value cannot be decoded into its target value object.
///
/// Value-object columns are decoded with the value object's fallible `lift` (parse-don't-validate
/// at the database boundary), so a corrupt or unexpected column value fails the surrounding row
/// decode instead of throwing or silently producing an invalid value object. The failure names
/// the offending `column` and carries the underlying [Cause], so it surfaces on the [Result] /
/// `Promise` the caller is already on. Generated factories wrap each value-object column decode
/// with [#guard(String, Result)].
///
/// A composite value object is read from one column per part and only ever built by its `lift`, from all its parts.
/// A strict composite is wrapped with [#guard(String, Result)] under the name of its field; an `Option` composite is
/// read with [#optionalComposite(String, List, Supplier)], where a partly NULL composite is a [PartialComposite].
///
/// A row which cannot be decoded is the server's fault: a client is always answered with a fixed text. The underlying
/// cause may quote the stored value, so `message()` names it by type only. It stays available as [RowDecode#cause()].
public sealed interface RowDecodeError extends Cause {
    @Override
    default String clientMessage() {
        return "Database query failed";
    }

    /// A row value in `column` failed to decode; `cause` is the underlying validation or
    /// row-access failure.
    record RowDecode(String column, Cause cause) implements RowDecodeError {
        @Override
        public String message() {
            return "Failed to decode column '" + column + "': " + withoutText(cause);
        }

        /// The generated record form would print `cause`, text and all.
        @Override
        public String toString() {
            return message();
        }
    }

    /// A row which the row mapper or the record's factory rejected. `cause` is that rejection; it may quote the row,
    /// so it is named by type only. A caller wanting a business answer maps it after the query.
    record RowRejected(Cause cause) implements RowDecodeError {
        @Override
        public String message() {
            return "Failed to decode row: " + withoutText(cause);
        }

        @Override
        public String toString() {
            return message();
        }
    }

    /// The optional composite `field` is neither wholly NULL nor complete: some column holds a value while the
    /// required `columns` hold none.
    record PartialComposite(String field, List<String> columns) implements RowDecodeError {
        public static PartialComposite partialComposite(String field, List<String> columns) {
            return new PartialComposite(field, List.copyOf(columns));
        }

        @Override
        public String message() {
            return "Composite '" + field + "' is partly NULL: no value in column(s) " + String.join(", ", columns);
        }
    }

    /// Whether one column of an `Option` composite holds a value. A `required` column belongs to a part which is not
    /// itself an `Option`.
    record ColumnPresence(String column, boolean required, boolean present) {
        public static ColumnPresence columnPresence(String column, boolean required, boolean present) {
            return new ColumnPresence(column, required, present);
        }

        private boolean missing() {
            return required && !present;
        }
    }

    /// Names a decode cause by type, never by its text. A decode failure inside it keeps its column name.
    private static String withoutText(Cause cause) {
        return switch (cause) {
            case RowDecodeError decode -> decode.message();
            case CompositeCause composite -> composite.stream().map(RowDecodeError::withoutText).collect(Collectors.joining("; "));
            default -> cause.getClass().getSimpleName();
        };
    }

    /// The failure of a row mapper as a caller sees it: a failed column read or decode stays as it is, any other
    /// cause is a [RowRejected]. The JDBC and PostgreSQL async connectors apply it to every row mapper they run.
    static Cause rejected(Cause cause) {
        return namesNoRowValue(cause)
               ? cause
               : new RowRejected(cause);
    }

    private static boolean namesNoRowValue(Cause cause) {
        return switch (cause) {
            case RowDecodeError _, DatabaseConnectorError _ -> true;
            case CompositeCause composite -> composite.stream().allMatch(RowDecodeError::namesNoRowValue);
            default -> false;
        };
    }

    /// Wraps a decode so any failure carries the name of the column, or of the composite field, as a typed cause.
    /// Used by generated row mappers around a value object's `lift`.
    static <T> Result<T> guard(String column, Result<T> decoded) {
        return decoded.mapError(cause -> new RowDecode(column, cause));
    }

    /// Decodes a nullable column read: an empty `raw` (SQL NULL) stays empty and is never decoded; a present
    /// value goes through `lift`, whose failure fails the decode. Used by generated row mappers for an
    /// `Option<T>` component that needs a `lift` (a value object or a `@Jsonb` document).
    static <P, T> Result<Option<T>> liftOptional(Option<P> raw, Fn1<Result<T>, P> lift) {
        return raw.map(lift)
                  .fold(() -> success(none()),
                        RowDecodeError::present);
    }

    private static <T> Result<Option<T>> present(Result<T> decoded) {
        return decoded.map(Option::some);
    }

    /// The presence of a column which a part of an `Option` composite needs, from its `getOptional` read.
    static <V> Result<ColumnPresence> required(String column, Result<Option<V>> read) {
        return read.map(value -> ColumnPresence.columnPresence(column, true, value.isPresent()));
    }

    /// The presence of the column of an `Option` part, from its `getOptional` read.
    static <V> Result<ColumnPresence> optional(String column, Result<Option<V>> read) {
        return read.map(value -> ColumnPresence.columnPresence(column, false, value.isPresent()));
    }

    /// Decodes an `Option` composite: empty when none of its columns holds a value, a [PartialComposite] when a
    /// required column holds none while another column holds one, otherwise the value `decode` builds.
    static <T> Result<Option<T>> optionalComposite(String field,
                                                   List<Result<ColumnPresence>> columns,
                                                   Supplier<Result<T>> decode) {
        return guard(field, Result.allOf(columns)).flatMap(presences -> composite(field, presences, decode));
    }

    private static <T> Result<Option<T>> composite(String field,
                                                   List<ColumnPresence> columns,
                                                   Supplier<Result<T>> decode) {
        return columns.stream()
                      .anyMatch(ColumnPresence::present)
               ? complete(field, columns, decode)
               : success(none());
    }

    private static <T> Result<Option<T>> complete(String field,
                                                  List<ColumnPresence> columns,
                                                  Supplier<Result<T>> decode) {
        var missing = columns.stream().filter(ColumnPresence::missing).map(ColumnPresence::column).toList();

        return missing.isEmpty()
               ? present(decode.get())
               : PartialComposite.partialComposite(field, missing).result();
    }
}
