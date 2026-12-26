// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.topology;

import java.util.List;


public record SliceTopology(String sliceName,
                            String artifact,
                            List<Route> routes,
                            List<SliceDep> dependencies,
                            List<ResourceDep> resources,
                            List<TopicPub> publishes,
                            List<TopicSub> subscribes,
                            List<StreamUse> streams) {
    public SliceTopology {
        routes = List.copyOf(routes);
        dependencies = List.copyOf(dependencies);
        resources = List.copyOf(resources);
        publishes = List.copyOf(publishes);
        subscribes = List.copyOf(subscribes);
        streams = List.copyOf(streams);
    }

    /// A topology of a slice that uses no stream.
    public SliceTopology(String sliceName,
                         String artifact,
                         List<Route> routes,
                         List<SliceDep> dependencies,
                         List<ResourceDep> resources,
                         List<TopicPub> publishes,
                         List<TopicSub> subscribes) {
        this(sliceName, artifact, routes, dependencies, resources, publishes, subscribes, List.of());
    }

    /// `version` is the API version the route was declared under (`0`: unversioned). A versioned route's `path` is composed
    /// `{apiPrefix}/v{version}{template}`, the form it has when mounted in path mode.
    public record Route(String method, String path, String handler, int version) {
        public Route(String method, String path, String handler) {
            this(method, path, handler, 0);
        }
    }

    public record SliceDep(String interfaceName, String artifact) {}

    public record ResourceDep(String type, String config) {}

    /// A published topic.
    ///
    /// `config` is the raw declared topic string (kept verbatim for back-compat). `address` is the
    /// resolved canonical `namespace:topic:version` — a bare/legacy name has its namespace derived
    /// from the slice's blueprint Maven coordinates and its version defaulted to `1.0.0`; an
    /// already-namespaced declaration is kept as-is. Topology node identity and cross-slice pub/sub
    /// matching key on `address`, so a bare publisher and an explicitly-namespaced subscriber of the
    /// same logical topic connect.
    public record TopicPub(String config, String address, String messageType) {}

    /// A subscribed topic. See [TopicPub] for the `config` vs. `address` distinction.
    ///
    /// `contextual` is true when the handler takes the delivery context (`(T event, MessageContext context)`, the manifest's
    /// `context=message` marker). That shape needs the envelope only durable delivery carries, so it is what a deploy-time tier
    /// check keys on (#1337).
    public record TopicSub(String config, String address, String method, String messageType, boolean contextual) {
        public TopicSub(String config, String address, String method, String messageType) {
            this(config, address, method, messageType, false);
        }
    }

    /// A stream the slice publishes to, accesses or consumes; `config` is the declared section (`streams.orders`).
    public record StreamUse(String config) {
        /// The name a blueprint binds the stream's address under: the last segment of the section.
        public String alias() {
            return config.substring(config.lastIndexOf('.') + 1);
        }
    }
}
