// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.serialization;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.pragmatica.serialization.MessageFormat.FormatMismatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;


class MessageFormatTest {
    private static final String STRING = "java.lang.String";
    private static final String PAIRS = "java.util.Map<java.lang.String,x.Item>";

    @Test
    void fingerprint_staysTheSame_whenComponentIsRenamed() {
        assertEquals(order("from:" + STRING, "pairs:" + PAIRS).fingerprint(),
                     order("source:" + STRING, "all:" + PAIRS).fingerprint());
    }

    @Test
    void fingerprint_changes_whenComponentsAreReordered() {
        assertNotEquals(order("a:" + STRING, "b:int").fingerprint(), order("b:int", "a:" + STRING).fingerprint());
    }

    @Test
    void fingerprint_changes_whenTypeArgumentChanges() {
        assertNotEquals(order("a:" + PAIRS).fingerprint(),
                        order("a:java.util.Map<java.lang.String,x.Other>").fingerprint());
    }

    @Test
    void fingerprint_changes_withRootTagConstantsVariantsAndSupertype() {
        var formats = List.of(format(MessageFormat.rootLine("x.A")),
                              format(MessageFormat.rootLine("java.util.List<x.A>")),
                              format(MessageFormat.tagLine("x.A", 1)),
                              format(MessageFormat.tagLine("x.A", 2)),
                              format(MessageFormat.enumLine("x.E", List.of("ONE"))),
                              format(MessageFormat.enumLine("x.E", List.of("ONE", "TWO"))),
                              format(MessageFormat.enumLine("x.E", List.of("TWO", "ONE"))),
                              format(MessageFormat.variantsLine("x.S", List.of("x.A"))),
                              format(MessageFormat.variantsLine("x.S", List.of("x.A", "x.B"))),
                              format(MessageFormat.writtenAsLine("x.L", "java.util.List<x.A>")),
                              format(MessageFormat.writtenAsLine("x.L", "java.util.List<x.B>")));

        assertEquals(formats.size(), formats.stream().map(MessageFormat::fingerprint).distinct().count());
    }

    @Test
    void fingerprint_ignoresOrderOfLinesAndVariants() {
        assertEquals(MessageFormat.messageFormat(List.of("TAG x.A 1", "TAG x.B 2")),
                     MessageFormat.messageFormat(List.of("TAG x.B 2", "TAG x.A 1", "TAG x.A 1")));
        assertEquals(MessageFormat.variantsLine("x.S", List.of("x.A", "x.B")),
                     MessageFormat.variantsLine("x.S", List.of("x.B", "x.A")));
    }

    @Test
    void compatibleWith_accepts_renamedComponent() {
        order("source:" + STRING, "to:" + STRING).compatibleWith(List.of(order("from:" + STRING, "to:" + STRING)))
                                                 .onFailure(cause -> fail(cause.message()));
    }

    @Test
    void compatibleWith_accepts_whenNothingIsRecorded() {
        order("a:int").compatibleWith(List.of()).onFailure(cause -> fail(cause.message()));
    }

    @Test
    void compatibleWith_refuses_swappedComponentsOfOneType() {
        order("to:" + STRING, "from:" + STRING).compatibleWith(List.of(order("from:" + STRING, "to:" + STRING)))
                                               .onSuccess(_ -> fail("a swap must be refused"))
                                               .onFailure(cause -> assertEquals(new FormatMismatch.ComponentMoved("x.Order",
                                                                                                                  "to",
                                                                                                                  1,
                                                                                                                  0),
                                                                                cause));
    }

    @Test
    void compatibleWith_refuses_swapAfterRename() {
        var recorded = List.of(order("a:int", "b:int"), order("x:int", "y:int"));

        order("y:int", "x:int").compatibleWith(recorded)
                               .onSuccess(_ -> fail("a swap after a rename must be refused"))
                               .onFailure(cause -> assertInstanceOf(FormatMismatch.ComponentMoved.class, cause));
    }

    @Test
    void compatibleWith_refuses_changedFormatAndNamesTheType() {
        order("a:long").compatibleWith(List.of(order("a:int")))
                       .onSuccess(_ -> fail("a changed type must be refused"))
                       .onFailure(cause -> assertEquals(new FormatMismatch.Changed(List.of("SHAPE x.Order (int)"),
                                                                                   List.of("SHAPE x.Order (long)")),
                                                        cause));
    }

    @Test
    void storedFormat_readsBackWhatTextWrote() {
        var format = order("a:int", "pairs:" + PAIRS);

        assertEquals(format, MessageFormat.storedFormat(format.fingerprint(), format.text()).or(order()));
        assertTrue(MessageFormat.storedFormat(null, format.text()).isEmpty());
        assertTrue(MessageFormat.storedFormat(format.fingerprint(), "").isEmpty());
    }

    private static MessageFormat order(String... components) {
        return MessageFormat.messageFormat(List.of(MessageFormat.rootLine("x.Order"),
                                                   MessageFormat.tagLine("x.Order", 7),
                                                   MessageFormat.shapeLine("x.Order", List.of(components))));
    }

    private static MessageFormat format(String line) {
        return MessageFormat.messageFormat(List.of(line));
    }
}
