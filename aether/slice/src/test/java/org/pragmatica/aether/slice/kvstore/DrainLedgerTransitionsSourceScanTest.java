// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;


/// #3413 P5b, R3-F7 (r3 Enforcer 3): `apply` reads only its arguments, so `DrainLedgerTransitions` and `DrainLedger` use no clock, no `KVStore`
/// and no `BootTokens` (E2a's values and E4's token arrive in the input). A pinned convention over the two sources, and no more: a read through
/// a name this pattern does not list is not seen. `DrainLedger` is nested in `AetherValue`, so its own text is cut out of that file.
///
/// The scan is positive-controlled in the same run: a scratch copy of the real source with a planted `import java.time.Clock` must be reported
/// for each forbidden name, so an empty result for the real sources is theirs and not a scan that finds nothing.
class DrainLedgerTransitionsSourceScanTest {
    private static final Path SOURCES = Path.of("src/main/java/org/pragmatica/aether/slice/kvstore");

    private static final Pattern FORBIDDEN = Pattern.compile("\\b(Clock|Instant|KVStore|BootTokens|TimeSource)\\b"
                                                            + "|java\\.time|System\\s*\\.\\s*(currentTimeMillis|nanoTime)");

    private static final String LEDGER_START = "record DrainLedger(";
    private static final String LEDGER_END = "\n    }\n";

    private static String read(String file) throws IOException {
        return Files.readString(SOURCES.resolve(file));
    }

    private static String ledgerBody(String aetherValueSource) {
        var start = aetherValueSource.indexOf(LEDGER_START);
        var end = aetherValueSource.indexOf(LEDGER_END, start);

        return start < 0 || end < 0
               ? ""
               : aetherValueSource.substring(start, end);
    }

    /// Doc and line comments are skipped: they may name what the code does not use.
    private static String code(String text) {
        return text.lines()
                   .filter(line -> !line.stripLeading()
                                        .startsWith("//"))
                   .collect(Collectors.joining("\n"));
    }

    private static List<String> offences(String text) {
        return FORBIDDEN.matcher(code(text))
                        .results()
                        .map(match -> match.group())
                        .toList();
    }

    @Test
    void theTransitionFunction_usesNoClockNoKvStoreNoBootTokens() throws IOException {
        assertThat(read("DrainLedgerTransitions.java")).isNotBlank();
        assertThat(offences(read("DrainLedgerTransitions.java"))).isEmpty();
    }

    @Test
    void theLedgerRecord_usesNoClockNoKvStoreNoBootTokens() throws IOException {
        var body = ledgerBody(read("AetherValue.java"));

        assertThat(body).as("the cut found the nested DrainLedger record").contains("requireAtMostOnce", "apply(");
        assertThat(offences(body)).isEmpty();
    }

    @Test
    void theScan_reportsEachPlantedName_inAScratchCopyOfTheRealSource(@TempDir Path scratch) throws IOException {
        var real = read("DrainLedgerTransitions.java");

        for (var planted : List.of("import java.time.Clock;",
                                   "import org.pragmatica.cluster.state.kvstore.KVStore;",
                                   "import x.BootTokens;")) {
            var copy = Files.writeString(scratch.resolve("Copy.java"), planted + "\n" + real);

            assertThat(offences(Files.readString(copy))).as(planted).isNotEmpty();
        }

        assertThat(offences(real)).as("the control's source, unplanted").isEmpty();
    }
}
