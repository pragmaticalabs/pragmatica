// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator.source;

import java.io.PrintWriter;
import java.util.function.BiConsumer;

import org.pragmatica.lang.Contract;


/// The one writer of generated source (#3931): it owns the [ImportTracker] every [TypeRef] is rendered through and
/// the indentation, four spaces per level, so an emitter states what a line says and never how deep it sits.
///
/// Lines are written with [#line(String, Object...)] (template and typed arguments, see [Code]) or
/// [#line(Code)]; a fragment spanning several lines keeps the absolute indentation of its continuation lines, as the
/// text of a [Code] is copied verbatim and only its first line is indented.
///
/// TRANSITIONAL (#3931): the writer wraps the [PrintWriter] and [ImportTracker] the not yet converted emitters still
/// share, so converted and unconverted emitters compose in one file ([#sourceWriter]). A later lane drops the wrapping
/// and the raw [#importTracker()] accessor once every emitter writes through this class.
public final class SourceWriter {
    private static final String LEVEL = "    ";

    private final PrintWriter out;
    private final ImportTracker tracker;
    private int depth;

    private SourceWriter(PrintWriter out, ImportTracker tracker, int depth) {
        this.out = out;
        this.tracker = tracker;
        this.depth = depth;
    }

    /// TRANSITIONAL adapter: a writer over an existing `out` and its `tracker`, positioned `depth` levels in.
    public static SourceWriter sourceWriter(PrintWriter out, ImportTracker tracker, int depth) {
        return new SourceWriter(out, tracker, depth);
    }

    /// TRANSITIONAL: the shared tracker, for unconverted emitters that still register qualified-name strings.
    public ImportTracker importTracker() {
        return tracker;
    }

    /// Write one line: `template` filled with `args` (see [Code]), indented to the current depth.
    @Contract
    public void line(String template, Object... args) {
        line(Code.of(template, args));
    }

    /// Write one line: `code` rendered through the tracker, indented to the current depth.
    @Contract
    public void line(Code code) {
        out.println(LEVEL.repeat(depth) + code.render(tracker));
    }

    /// Write an empty line.
    @Contract
    public void blank() {
        out.println();
    }

    /// Go one level deeper.
    @Contract
    public void indent() {
        depth++;
    }

    /// Come back one level.
    @Contract
    public void outdent() {
        depth--;
    }

    /// Register `type` with the tracker without writing it: for an import the generated file has always carried
    /// although the expression that named the type was not written (a branch that discards its alternative).
    @Contract
    public void register(TypeRef type) {
        type.render(tracker);
    }

    /// TRANSITIONAL: `code` as text, for consumers that still take expression strings (the batched config
    /// renderer, `AllEntry`); the type names in it are rendered through the tracker like any written line.
    public String render(Code code) {
        return code.render(tracker);
    }

    /// The sanctioned escape for `BinaryBodyEmitter` (ruling C-3931-1(4)).
    ///
    /// `BinaryBodyEmitter` keeps its [PrintWriter] and a plain indent string because the `@Codec` processor shares
    /// it and has no [SourceWriter]. `body` receives the writer's own [PrintWriter] and the indentation of the
    /// current depth plus `extraLevels`, so what it writes lands in order with the surrounding lines. It writes no
    /// type names through a [TypeRef]; it must not be used for anything else.
    ///
    /// TRANSITIONAL (#3931): `FactoryClassGenerator` also uses it for `BatchedAll`, which writes expression text at
    /// absolute indentation and keeps its [PrintWriter] until a later lane converts it.
    @Contract
    public void withPrintWriter(int extraLevels, BiConsumer<PrintWriter, String> body) {
        body.accept(out, LEVEL.repeat(depth + extraLevels));
    }
}
