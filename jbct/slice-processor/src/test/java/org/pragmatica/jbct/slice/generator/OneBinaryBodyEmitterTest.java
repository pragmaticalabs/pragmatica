// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Red-first gates for the slice-processor debt of the 2026-12-07 architecture review (#3920, #3931).
///
/// **#3920 invariant: one binary body emitter.** The codec processor's `CodecClassGenerator` is the only
/// code that writes the statements which put a type's fields on the binary wire. The slice processor's
/// `FactoryClassGenerator` registers the emitter's product and carries no body code of its own, the way
/// the JSON bodies are already shared (`serialization-json-codegen`). Enforcer: `FactoryClassGenerator`
/// (the slice-side copy at `generateTypeCodecEntry` / `generateRecordTypeCodec`) and the module
/// dependency that lets it reach the emitter.
///
/// **#3931 invariant: the factory source is built from a typed model.** No statement of
/// `FactoryClassGenerator` assembles Java source by concatenating strings into a `PrintWriter`.
/// Sequenced after #3920 (the owner's order), so this gate stays red until the typed model lands.
///
/// Both gates read the generator's own source, because the defect is its presence there: a test over
/// generated output cannot tell an emitter that moved from one that was copied.
class OneBinaryBodyEmitterTest {
    private static final String GENERATOR = "FactoryClassGenerator.java";

    /// The statements a binary codec body is made of; each appears in `FactoryClassGenerator` only inside
    /// the slice-side body emission of `generateTypeCodecEntry` / `generateRecordTypeCodec`.
    private static final List<String> BODY_EMISSION_MARKERS = List.of("(codec, buf, val) ->",
                                                                      "codec.write(buf, val",
                                                                      ") codec.read(buf)",
                                                                      "SliceCodec.writeCompact(buf, val.ordinal())",
                                                                      "SliceCodec.readEnum");

    @Test
    void sliceProcessor_carriesNoBinaryBodyEmissionOfItsOwn_3920() throws IOException {
        var hits = linesOf(generatorSource()).stream()
                                              .filter(OneBinaryBodyEmitterTest::isBodyEmission)
                                              .toList();

        assertThat(hits).as("binary codec body emission left in " + GENERATOR + " (#3920): delete it and call the "
                            + "codec processor's emitter")
                        .isEmpty();
    }

    @Test
    void factoryClassGenerator_assemblesNoSourceByPrintWriterConcatenation_3931() throws IOException {
        var hits = linesOf(generatorSource()).stream()
                                              .filter(line -> line.contains("out.println(") || line.contains("out.print("))
                                              .toList();

        assertThat(hits).as("PrintWriter statements left in " + GENERATOR + " (#3931): build the typed model")
                        .isEmpty();
    }

    private static boolean isBodyEmission(String numberedLine) {
        return BODY_EMISSION_MARKERS.stream().anyMatch(numberedLine::contains);
    }

    /// Each line prefixed with its 1-based number, so a red names the sites it found.
    private static List<String> linesOf(String source) {
        var lines = source.lines().toList();

        return IntStream.range(0, lines.size()).mapToObj(i -> (i + 1) + ": " + lines.get(i).strip()).toList();
    }

    private static String generatorSource() throws IOException {
        var relative = Paths.get("src", "main", "java", "org", "pragmatica", "jbct", "slice", "generator", GENERATOR);
        var moduleDir = Paths.get(System.getProperty("user.dir"));
        var direct = moduleDir.resolve(relative);

        return Files.readString(Files.exists(direct) ? direct : fromRepoRoot(moduleDir, relative));
    }

    private static Path fromRepoRoot(Path moduleDir, Path relative) {
        return moduleDir.resolve(Paths.get("jbct", "slice-processor")).resolve(relative);
    }
}
