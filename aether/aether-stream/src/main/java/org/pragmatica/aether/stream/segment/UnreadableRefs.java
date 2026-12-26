// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.segment;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// Names each stream ref the index left out as unreadable once. A name that cannot be read never becomes readable, so nothing leaves the set;
/// it holds at most [#MAX_NAMED] names, and one last line says that further refs are left out unnamed.
final class UnreadableRefs {
    static final int MAX_NAMED = 100;
    private static final Logger log = LoggerFactory.getLogger(UnreadableRefs.class);
    private static final String FURTHER = "(further refs)";

    private final Set<String> named = ConcurrentHashMap.newKeySet();

    private UnreadableRefs() {}

    static UnreadableRefs unreadableRefs() {
        return new UnreadableRefs();
    }

    @Contract
    void report(String refName, Cause cause) {
        if (named.contains(refName)) {
            return;
        }

        if (named.size() < MAX_NAMED) {
            name(refName, cause);
        } else {
            reportFurther();
        }
    }

    private void name(String refName, Cause cause) {
        if (named.add(refName)) {
            log.warn("Stream ref '{}' cannot be read and is left out of the segment index: {}. The sealed range or reclaim floor it names is"
                    + " missing on this node (logged once)",
                     refName,
                     cause.message());
        }
    }

    private void reportFurther() {
        if (named.add(FURTHER)) {
            log.warn("More than {} stream refs cannot be read on this node; further ones are left out of the segment index without being named",
                     MAX_NAMED);
        }
    }
}
