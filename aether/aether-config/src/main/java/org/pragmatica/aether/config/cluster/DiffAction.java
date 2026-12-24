// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config.cluster;

import org.pragmatica.aether.environment.SourceName;


public sealed interface DiffAction {
    String symbol();
    String description();

    record AddSource(SourceName sourceName) implements DiffAction {
        @Override
        public String symbol() {
            return "+";
        }

        @Override
        public String description() {
            return sourceName + "  source";
        }
    }

    record RemoveSource(SourceName sourceName) implements DiffAction {
        @Override
        public String symbol() {
            return "-";
        }

        @Override
        public String description() {
            return sourceName + "  source (will be drained and destroyed)";
        }
    }

    record AddRole(SourceName sourceName, NodeRole role, int count) implements DiffAction {
        @Override
        public String symbol() {
            return "+";
        }

        @Override
        public String description() {
            return sourceName + "." + role.value() + "  count=" + count;
        }
    }

    record RemoveRole(SourceName sourceName, NodeRole role, int count) implements DiffAction {
        @Override
        public String symbol() {
            return "-";
        }

        @Override
        public String description() {
            return sourceName + "." + role.value() + "  (" + count + " nodes will be drained)";
        }
    }

    record ScaleUp(SourceName sourceName, NodeRole role, int from, int to) implements DiffAction {
        @Override
        public String symbol() {
            return "~";
        }

        @Override
        public String description() {
            return sourceName + "." + role.value() + "  count: " + from + " -> " + to;
        }
    }

    record ScaleDown(SourceName sourceName, NodeRole role, int from, int to) implements DiffAction {
        @Override
        public String symbol() {
            return "~";
        }

        @Override
        public String description() {
            return sourceName + "." + role.value() + "  count: " + from + " -> " + to;
        }
    }

    record RuntimeChange(SourceName sourceName, NodeRole role, String fromRuntime, String toRuntime) implements DiffAction {
        @Override
        public String symbol() {
            return "~";
        }

        @Override
        public String description() {
            return sourceName + "." + role.value() + "  runtime: " + fromRuntime + " -> " + toRuntime;
        }
    }

    /// #1966: the content of a runtime profile (`[runtime.<name>]`: type, image, jvm_args, jar_url,
    /// jar_sha256) differs between the
    /// committed and the desired config. `fields` names the changed keys, comma-separated.
    record RuntimeProfileChange(String profileName, String fields) implements DiffAction {
        @Override
        public String symbol() {
            return "~";
        }

        @Override
        public String description() {
            return "runtime." + profileName + "  " + fields + " changed";
        }
    }

    record SourceFieldChange(SourceName sourceName, String field) implements DiffAction {
        @Override
        public String symbol() {
            return "~";
        }

        @Override
        public String description() {
            return sourceName + "  " + field + " changed";
        }
    }

    /// A changed `node_config` of a source. It changes no pool, so apply only stores it: running nodes keep their configuration.
    record NodeConfigChange(SourceName sourceName) implements DiffAction {
        @Override
        public String symbol() {
            return "~";
        }

        @Override
        public String description() {
            return sourceName + "  node_config changed";
        }
    }

    record ClusterLevelChange(String field, String from, String to) implements DiffAction {
        @Override
        public String symbol() {
            return "~";
        }

        @Override
        public String description() {
            return "cluster." + field + ": " + from + " -> " + to;
        }
    }

    record CommunityPlacementChange() implements DiffAction {
        @Override
        public String symbol() {
            return "~";
        }

        @Override
        public String description() {
            return "community placement policy changed";
        }
    }

    record ImmutableFieldChange(String field) implements DiffAction {
        @Override
        public String symbol() {
            return "!";
        }

        @Override
        public String description() {
            return field + " is immutable and cannot be changed";
        }
    }
}
