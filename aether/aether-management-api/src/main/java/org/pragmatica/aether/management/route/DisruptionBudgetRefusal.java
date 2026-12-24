// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.management.route;

/// The refusal the management API answers (HTTP 409) when a drain or a shutdown would breach the disruption budget. A client
/// recognises it by the problem body's `type`, never by its wording (#1032). The server derives that type from the cause's class
/// (`ProblemType.of`: sealed root and leaf simple names), so renaming either changes it: the node's golden table of problem types
/// and this constant are pinned to each other by a test.
public interface DisruptionBudgetRefusal {
    String PROBLEM_TYPE = "urn:pragmatica:problem:refusal.budget-not-held";

    record unused() implements DisruptionBudgetRefusal {}
}
