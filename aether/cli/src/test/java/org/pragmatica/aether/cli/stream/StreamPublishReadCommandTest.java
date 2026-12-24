// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.stream;

import org.junit.jupiter.api.Test;

import picocli.CommandLine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/// Picocli binding for `aether stream publish` and `aether stream read`, the two commands that moved
/// from the removed plural `aether streams` tree (streams Wave 0, item 0f) with the arguments, options
/// and request shapes they had there. `address` must be a full `namespace:stream:version` address; a bare
/// name is refused at resolution (#1044, see `StreamCommand#resolveStreamAddress`), so these tests pin
/// the raw picocli binding, not the resolution. Commands are reached through the singular `stream`
/// tree, never constructed directly, so they pin the registration as well as the binding.
class StreamPublishReadCommandTest {

    private static Object parse(String... args) {
        return new CommandLine(new StreamCommand()).parseArgs(args)
                                                   .subcommand()
                                                   .commandSpec()
                                                   .userObject();
    }

    @Test
    void publishCommand_positionalArgs_areBound() throws Exception {
        var cmd = parse("publish", "orders:order-events:1.0.0", "hello");

        assertEquals("orders:order-events:1.0.0", readField(cmd, "address"));
        assertEquals("hello", readField(cmd, "message"));
        assertNull(readField(cmd, "partition"));
    }

    @Test
    void publishCommand_partitionOption_isBound() throws Exception {
        var cmd = parse("publish", "orders:order-events:1.0.0", "hello", "--partition", "2");

        assertEquals(2, readField(cmd, "partition"));
    }

    @Test
    void readCommand_requiredPositionalArgs_areBound() throws Exception {
        var cmd = parse("read", "orders", "3");

        assertEquals("orders", readField(cmd, "address"));
        assertEquals("3", readField(cmd, "partition"));
        assertNull(readField(cmd, "since"));
        assertNull(readField(cmd, "limit"));
    }

    @Test
    void readCommand_sinceOption_isBound() throws Exception {
        var cmd = parse("read", "orders", "3", "--since", "42");

        assertEquals(42L, readField(cmd, "since"));
    }

    @Test
    void readCommand_limitOption_isBound() throws Exception {
        var cmd = parse("read", "orders", "3", "--limit", "25");

        assertEquals(25, readField(cmd, "limit"));
    }

    @Test
    void readCommand_bothOptions_buildCombinedQuery() throws Exception {
        var cmd = parse("read", "orders", "3", "--since", "100", "--limit", "50");

        assertEquals("from=100&max=50", invokeBuildReadQuery(cmd));
    }

    @Test
    void readCommand_noOptions_buildEmptyQuery() throws Exception {
        var cmd = parse("read", "orders", "3");

        assertEquals("", invokeBuildReadQuery(cmd));
    }

    @Test
    void readCommand_onlySince_buildQueryWithoutMax() throws Exception {
        var cmd = parse("read", "orders", "3", "--since", "7");

        assertEquals("from=7", invokeBuildReadQuery(cmd));
    }

    @Test
    void readCommand_onlyLimit_buildQueryWithoutFrom() throws Exception {
        var cmd = parse("read", "orders", "3", "--limit", "10");

        assertEquals("max=10", invokeBuildReadQuery(cmd));
    }

    @SuppressWarnings("JBCT-EX-01")
    private static Object readField(Object target, String fieldName) throws Exception {
        var field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        return field.get(target);
    }

    @SuppressWarnings("JBCT-EX-01")
    private static String invokeBuildReadQuery(Object target) throws Exception {
        var method = target.getClass().getDeclaredMethod("buildReadQuery");
        method.setAccessible(true);
        return (String) method.invoke(target);
    }
}
