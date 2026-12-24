// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml;

import java.util.Arrays;
import java.util.stream.IntStream;


/// How far apart two names are, for the suggestion of a near name.
public sealed interface EditDistance {
    record unused() implements EditDistance {}

    /// The last two rows of the distance table; a swap reaches back two.
    record Rows(int[] before, int[] last) {
        static Rows rows(int[] before, int[] last) {
            return new Rows(before, last);
        }
    }

    /// Insertions, deletions, substitutions and swaps of two neighbouring characters, each counted as one edit
    /// (optimal string alignment).
    static int between(String from, String to) {
        var start = Rows.rows(new int[0],
                              IntStream.rangeClosed(0, to.length()).toArray());

        return IntStream.rangeClosed(1,
                                     from.length())
                        .boxed()
                        .reduce(start,
                                (rows, row) -> Rows.rows(rows.last(),
                                                         nextRow(rows, from, to, row)),
                                (_, later) -> later)
                        .last() [to.length()];
    }

    private static int[] nextRow(Rows rows, String from, String to, int row) {
        return IntStream.rangeClosed(1,
                                     to.length())
                        .boxed()
                        .reduce(new int[]{row},
                                (current, column) -> append(current,
                                                            cell(rows, current, from, to, row, column)),
                                (_, later) -> later);
    }

    private static int cell(Rows rows, int[] current, String from, String to, int row, int column) {
        var previous = rows.last();
        var substitution = previous[column - 1] + (from.charAt(row - 1) == to.charAt(column - 1)
                                                   ? 0
                                                   : 1);
        var gap = Math.min(previous[column], current[current.length - 1]) + 1;
        var unswapped = Math.min(substitution, gap);

        return isSwap(from, to, row, column)
               ? Math.min(unswapped, rows.before() [column - 2] + 1)
               : unswapped;
    }

    private static boolean isSwap(String from, String to, int row, int column) {
        return row > 1
               && column > 1
               && from.charAt(row - 1) == to.charAt(column - 2)
               && from.charAt(row - 2) == to.charAt(column - 1);
    }

    private static int[] append(int[] row, int value) {
        var extended = Arrays.copyOf(row, row.length + 1);

        extended[row.length] = value;

        return extended;
    }
}
