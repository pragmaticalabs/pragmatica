// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.parse.Number;


/// The port a discovered machine advertises in its tag (#4548). A tag that cannot be read leaves the peer on the default port and is
/// reported once per machine and value: discovery polls, so a report per read would repeat every interval.
public final class PeerPortTag {
    private static final int DEFAULT_PORT = 9100;

    private final String tag;
    private final Consumer<String> warn;
    private final Set<String> reported = ConcurrentHashMap.newKeySet();

    private PeerPortTag(String tag, Consumer<String> warn) {
        this.tag = tag;
        this.warn = warn;
    }

    public static PeerPortTag peerPortTag(String tag, Consumer<String> warn) {
        return new PeerPortTag(tag, warn);
    }

    /// FER: an unreadable tag degrades to the default port, so one mistyped tag does not hide the other machines from discovery.
    public int portOf(String machine, Option<String> value) {
        return value.flatMap(text -> read(machine, text))
                    .or(DEFAULT_PORT);
    }

    private Option<Integer> read(String machine, String text) {
        return Number.parseInt(text)
                     .onFailure(_ -> reportOnce(machine, text))
                     .option();
    }

    @Contract
    private void reportOnce(String machine, String text) {
        if (reported.add(machine + "=" + text)) {
            warn.accept("Machine '" + machine
                       + "' carries " + tag
                       + "='" + text
                       + "', which is not a port number; using port " + DEFAULT_PORT);
        }
    }
}
